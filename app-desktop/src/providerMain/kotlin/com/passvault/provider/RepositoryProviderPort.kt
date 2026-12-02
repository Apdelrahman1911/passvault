package com.passvault.provider

import com.passvault.core.database.dao.CredentialDao
import com.passvault.core.domain.model.Credential
import com.passvault.core.domain.model.CredentialId
import com.passvault.core.domain.model.CredentialType
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.domain.model.VaultSessionState
import com.passvault.core.domain.repository.CredentialRepository
import com.passvault.core.domain.repository.CredentialTotpRepository
import com.passvault.core.domain.repository.VaultRepository
import com.passvault.core.otp.TotpService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.time.Clock

internal class RepositoryProviderPort(
    private val vault: VaultRepository,
    private val credentials: CredentialRepository,
    private val otpRecords: CredentialTotpRepository,
    private val totp: TotpService,
    private val dao: CredentialDao,
    private val writer: ProviderWriter,
    private val scope: CoroutineScope,
) : ProviderPort {
    private class Lease(
        val context: ProviderContext, val id: CredentialId, val version: RowVersion,
        val fields: Set<RequestedField>, val pending: Credential? = null,
    ) {
        val issued = System.nanoTime()
    }
    private val leases = mutableMapOf<String, Lease>()

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            vault.getSessionState().collect { state ->
                val generation = (state as? VaultSessionState.Unlocked)?.sessionId?.value
                synchronized(leases) {
                    leases.entries.removeAll {
                        (it.value.context.generation != generation).also { drop ->
                            if (drop) it.value.pending?.clearSensitiveValues()
                        }
                    }
                }
            }
        }
    }

    override suspend fun session() = (vault.getSessionState().first() as? VaultSessionState.Unlocked)?.sessionId?.value
    override suspend fun vaultId() = vault.getMetadata().getOrThrow().id.value

    override suspend fun candidates(context: ProviderContext, fields: Set<RequestedField>): List<Candidate> {
        check(session() == context.generation)
        val found = mutableListOf<Candidate>()
        for (summary in credentials.getAllSummaries().getOrThrow().sortedByDescending { it.isFavorite }) {
            if (summary.type == CredentialType.Login) {
                candidate(context, summary.id, fields)?.let(found::add)
            }
            if (found.size == 20) break
        }
        check(session() == context.generation)
        return found
    }

    private suspend fun candidate(
        context: ProviderContext, id: CredentialId, fields: Set<RequestedField>,
    ): Candidate? {
        val version = dao.version(id.value)
        val record = credentials.getById(id).getOrThrow() ?: return null
        return try {
            if (context.target.matches(record) && version == dao.version(id.value)) {
                val token = issue(Lease(context, record.id, version, fields.toSet()))
                Candidate(token, record.title, mask(record.username ?: record.email), record.isFavorite)
            } else null
        } finally {
            record.clearSensitiveValues()
        }
    }

    override suspend fun resolve(context: ProviderContext, handle: String, fields: Set<RequestedField>): Resolved {
        val lease = take(context, handle, save = false)
        require(fields.isNotEmpty() && lease.fields.containsAll(fields))
        val values = mutableMapOf<RequestedField, CharArray>()
        var success = false
        try {
            val record = requireNotNull(credentials.getById(lease.id).getOrThrow())
            try {
                require(context.target.matches(record))
                for (field in fields) {
                    val secret = when (field) {
                        RequestedField.USERNAME -> record.username
                        RequestedField.EMAIL -> record.email
                        RequestedField.PASSWORD -> record.password
                        RequestedField.OTP -> null
                    }
                    secret?.expose()?.let { values[field] = it }
                }
            } finally {
                record.clearSensitiveValues()
            }
            val code = if (RequestedField.OTP in fields) currentOtp(lease.id) else null
            code?.let { values[RequestedField.OTP] = it.value.toCharArray() }
            check(dao.version(lease.id.value) == lease.version && session() == context.generation)
            val updateHandle = issue(Lease(context, lease.id, lease.version, emptySet()))
            success = true
            return Resolved(values, code?.expiresAt?.toEpochMilliseconds(), updateHandle)
        } finally {
            if (!success) values.values.forEach { it.fill('\u0000') }
        }
    }

    private suspend fun currentOtp(id: CredentialId) = otpRecords.getCredentialsForTotpDisplay().getOrThrow().let {
        val inputs = requireNotNull(it.take())
        try {
            inputs.singleOrNull { input -> input.id == id }?.let { input ->
                totp.generate(input.configuration, Clock.System.now()).getOrThrow()
            }
        } finally {
            inputs.forEach { input -> input.clear() }
        }
    }

    override suspend fun propose(
        context: ProviderContext, username: CharArray, password: CharArray, selected: String?,
    ): String? {
        check(session() == context.generation)
        require(password.size in 1..4096 && username.size <= 4096)
        if (selected == null && duplicate(context, username, password)) return null
        return stage(context, username, password, selected)
    }

    private suspend fun stage(
        context: ProviderContext, username: CharArray, password: CharArray, selected: String?,
    ): String? {
        val lease = selected?.let { take(context, it, save = false) }
        val id = lease?.id ?: CredentialId(UUID.randomUUID().toString())
        val version = lease?.version ?: RowVersion(null, emptySet())
        require(dao.version(id.value) == version)
        val existing = lease?.let { requireNotNull(credentials.getById(id).getOrThrow()) }
        var staged: Credential? = null
        var retained = false
        try {
            val updated = updatedRecord(context.target, id, existing, username, password) ?: return null
            staged = updated
            check(session() == context.generation)
            return issue(Lease(context, id, version, emptySet(), updated)).also { retained = true }
        } finally {
            if (!retained) {
                existing?.clearSensitiveValues()
                staged?.clearSensitiveValues()
            }
        }
    }

    /** Identical submissions require no prompt. A changed matching account must be explicitly selected for update. */
    private suspend fun duplicate(context: ProviderContext, username: CharArray, password: CharArray): Boolean {
        val summaries = credentials.getAllSummaries().getOrThrow().filter { it.type == CredentialType.Login }
        for (summary in summaries) {
            val record = credentials.getById(summary.id).getOrThrow() ?: continue
            try {
                val sameUser = record.username?.withExposed { it.contentEquals(username) } ?: username.isEmpty()
                if (sameUser && context.target.matches(record)) {
                    require(record.password?.withExposed { it.contentEquals(password) } == true)
                    return true
                }
            } finally {
                record.clearSensitiveValues()
            }
        }
        return false
    }

    private fun updatedRecord(
        target: Target, id: CredentialId, existing: Credential?, username: CharArray, password: CharArray,
    ): Credential? {
        if (existing == null) return newRecord(target, id, username, password)
        return update(target, existing, username, password)
    }

    private fun newRecord(target: Target, id: CredentialId, username: CharArray, password: CharArray): Credential {
        val now = Clock.System.now()
        return Credential(
            id, CredentialType.Login, target.value, SensitiveText.from(username), null, SensitiveText.from(password),
            target.urls(), null, emptyList(), emptyList(), emptyList(), target.bindings(),
            null, emptySet(), false, emptyList(), emptyList(), now, now, null,
        )
    }

    private fun update(target: Target, existing: Credential, username: CharArray, password: CharArray): Credential? {
        val now = Clock.System.now()
        require(target.matches(existing))
        val sameUser = existing.username?.withExposed { it.contentEquals(username) } ?: username.isEmpty()
        if (sameUser && existing.password?.withExposed { it.contentEquals(password) } == true) return null
        existing.username?.clear()
        existing.password?.clear()
        return existing.copy(
            username = SensitiveText.from(username), password = SensitiveText.from(password), updatedAt = now,
        )
    }

    override suspend fun commit(context: ProviderContext, handle: String) {
        val lease = take(context, handle, save = true)
        val pending = requireNotNull(lease.pending)
        try {
            writer.save(pending, lease.version) { session() == context.generation }
        } finally {
            pending.clearSensitiveValues()
        }
    }

    private fun issue(lease: Lease): String {
        val token = UUID.randomUUID().toString()
        synchronized(leases) {
            check(leases.size < 256)
            leases[token] = lease
        }
        scope.launch {
            delay(30_000)
            synchronized(leases) { leases.remove(token)?.pending?.clearSensitiveValues() }
        }
        return token
    }

    private suspend fun take(context: ProviderContext, handle: String, save: Boolean): Lease {
        val lease = synchronized(leases) { requireNotNull(leases.remove(handle)) }
        var valid = false
        try {
            require(lease.context == context && (lease.pending != null) == save)
            check(System.nanoTime() - lease.issued < TimeUnit.SECONDS.toNanos(30) && session() == context.generation)
            valid = true
            return lease
        } finally {
            if (!valid) lease.pending?.clearSensitiveValues()
        }
    }

    private fun mask(value: SensitiveText?): String = value?.withExposed {
        if (it.isEmpty()) "•••" else "${it.first()}•••"
    } ?: "•••"

    override fun revoke() {
        synchronized(leases) {
            leases.values.forEach { it.pending?.clearSensitiveValues() }
            leases.clear()
        }
    }
}
