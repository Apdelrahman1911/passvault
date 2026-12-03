package com.passvault.provider

import com.passvault.core.database.dao.CredentialDao
import com.passvault.core.database.item.VaultItemRepository
import com.passvault.core.domain.item.ItemPayload
import com.passvault.core.domain.item.VaultItem
import com.passvault.core.domain.item.VaultItemType
import com.passvault.core.domain.model.Credential
import com.passvault.core.domain.model.CredentialId
import com.passvault.core.domain.model.CredentialType
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.domain.model.UrlValue
import com.passvault.core.domain.model.VaultSessionState
import com.passvault.core.domain.repository.CredentialRepository
import com.passvault.core.domain.repository.VaultRepository
import com.passvault.core.otp.TotpService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.time.Clock
import kotlin.time.Instant

internal class RepositoryProviderPort(
    private val vault: VaultRepository,
    private val credentials: CredentialRepository,
    private val items: VaultItemRepository,
    private val totp: TotpService,
    private val dao: CredentialDao,
    private val writer: ProviderWriter,
    private val scope: CoroutineScope,
) : ProviderPort {
    private class Lease(
        val context: ProviderContext, val id: CredentialId, val version: RowVersion,
        val fields: Set<RequestedField>, val pending: Credential? = null, val typedRevision: String? = null,
    ) {
        val issued = System.nanoTime()
    }
    private val leases = linkedMapOf<String, Lease>()
    private val selectionKey = ByteArray(32).also(SecureRandom()::nextBytes).let {
        SecretKeySpec(it, "HmacSHA256").also { _ -> it.fill(0) }
    }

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

    override suspend fun candidates(context: ProviderContext, fields: Set<RequestedField>): List<Candidate> =
        page(context, fields, CandidateQuery()).items

    override suspend fun page(
        context: ProviderContext, fields: Set<RequestedField>, query: CandidateQuery,
    ): CandidatePage {
        require(query.limit in 1..50 && query.search.length <= 256)
        checkCurrent(context)
        val found = mutableListOf<Candidate>()
        var after = query.after
        val next = loginIds(after).firstOrNull { entry ->
            val candidate = candidate(context, entry, fields, query, found.size < query.limit)
            if (candidate != null && found.size == query.limit) true else {
                candidate?.let(found::add)
                after = entry.cursor
                false
            }
        }
        checkCurrent(context)
        return CandidatePage(found, after.takeIf { next != null })
    }

    private fun loginIds(after: String?) = flow {
        val typedOnly = after?.startsWith("typed:") == true
        if (!typedOnly) {
            var cursor = after
            do {
                val rows = dao.loginPage(cursor, 32)
                rows.forEach { emit(LoginEntry(CredentialId(it.id), typed = false)) }
                cursor = rows.lastOrNull()?.id
            } while (rows.size == 32)
        }
        var cursor = if (typedOnly) requireNotNull(after).removePrefix("typed:") else ""
        do {
            val page = items.listSummariesPage(cursor, 32)
            page.items.filter { it.type == VaultItemType.LOGIN }.forEach { emit(LoginEntry(it.id, typed = true)) }
            cursor = page.nextCursor ?: break
        } while (true)
    }

    private class LoginEntry(val id: CredentialId, val typed: Boolean) {
        val cursor = if (typed) "typed:${id.value}" else id.value
    }

    private class BrowserRecord(val record: Credential, val typedRevision: String? = null)

    private suspend fun read(id: CredentialId, typed: Boolean): BrowserRecord? =
        if (typed) items.get(id)?.let(::readTyped)
        else credentials.getById(id).getOrThrow()?.let { BrowserRecord(it) }

    private fun readTyped(item: VaultItem): BrowserRecord? {
        val login = item.body as? ItemPayload.Login
        if (login == null) {
            item.clearSensitiveValues()
            return null
        }
        val title = item.title.withExposed(CharArray::concatToString)
        val urls = login.urls.map { UrlValue(it.withExposed(CharArray::concatToString)) }
        item.title.clear()
        login.urls.forEach(SensitiveText::clear)
        val record = Credential(
            item.id, CredentialType.Login, title, login.username, login.email, login.password, urls, item.notes,
            emptyList(), emptyList(), emptyList(), item.fields, item.folder, item.tags, item.favorite,
            emptyList(), emptyList(), Instant.fromEpochMilliseconds(item.createdAt),
            Instant.fromEpochMilliseconds(item.updatedAt), null, totp = login.otp,
        )
        return BrowserRecord(record, item.revision)
    }

    private fun matches(record: Credential, context: ProviderContext, query: CandidateQuery): Boolean =
        record.type == CredentialType.Login && context.target.matches(record) &&
            (!query.favoritesOnly || record.isFavorite) &&
            (record.title.contains(query.search, ignoreCase = true) ||
                listOfNotNull(record.username, record.email).any { value ->
                    value.withExposed { chars -> chars.concatToString().contains(query.search, ignoreCase = true) }
                })

    private suspend fun candidate(
        context: ProviderContext, entry: LoginEntry, fields: Set<RequestedField>, query: CandidateQuery,
        issueHandle: Boolean,
    ): Candidate? {
        val id = entry.id
        val version = dao.version(id.value)
        val loaded = read(id, entry.typed) ?: return null
        val record = loaded.record
        return try {
            if (matches(record, context, query) && version == dao.version(id.value)) {
                val lease = Lease(context, record.id, version, fields.toSet(), typedRevision = loaded.typedRevision)
                val token = if (issueHandle) issue(lease) else ""
                Candidate(
                    token, record.title, mask(record.username ?: record.email), record.isFavorite,
                    selectionId(context, id),
                )
            } else null
        } finally {
            record.clearSensitiveValues()
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    private fun selectionId(context: ProviderContext, id: CredentialId): String {
        val identity = listOf(context.vault, context.target.value, context.selectionDocument, id.value)
        val hash = Mac.getInstance("HmacSHA256").run {
            init(selectionKey)
            doFinal(identity.joinToString("\u0000").encodeToByteArray())
        }
        return Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(hash)
    }

    private suspend fun checkCurrent(context: ProviderContext) {
        check(session() == context.generation && (context.vault.isEmpty() || vaultId() == context.vault))
    }

    override suspend fun resolve(context: ProviderContext, handle: String, fields: Set<RequestedField>): Resolved {
        val lease = take(context, handle, save = false)
        require(fields.isNotEmpty() && lease.fields.containsAll(fields))
        val values = mutableMapOf<RequestedField, CharArray>()
        var success = false
        try {
            val loaded = requireNotNull(read(lease.id, lease.typedRevision != null))
            val record = loaded.record
            val code = try {
                require(loaded.typedRevision == lease.typedRevision && context.target.matches(record))
                for (field in fields) record.secret(field)?.expose()?.let { values[field] = it }
                if (RequestedField.OTP in fields) {
                    record.totp?.let { totp.generate(it, Clock.System.now()).getOrThrow() }
                } else null
            } finally {
                record.clearSensitiveValues()
            }
            code?.let { values[RequestedField.OTP] = it.value.toCharArray() }
            check(dao.version(lease.id.value) == lease.version && session() == context.generation)
            check(lease.typedRevision == null || currentTypedRevision(lease.id) == lease.typedRevision)
            success = true
            val update = issue(Lease(context, lease.id, lease.version, emptySet(), typedRevision = lease.typedRevision))
            return Resolved(values, code?.expiresAt?.toEpochMilliseconds(), update)
        } finally {
            if (!success) values.values.forEach { it.fill('\u0000') }
        }
    }

    private fun Credential.secret(field: RequestedField): SensitiveText? = when (field) {
        RequestedField.USERNAME -> username
        RequestedField.EMAIL -> email
        RequestedField.PASSWORD -> password
        RequestedField.OTP -> null
    }

    override suspend fun propose(
        context: ProviderContext, username: CharArray, password: CharArray, selected: String?,
    ): String? {
        checkCurrent(context)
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
        val loaded = lease?.let { requireNotNull(read(id, it.typedRevision != null)) }
        val existing = loaded?.record
        var staged: Credential? = null
        var retained = false
        try {
            require(loaded?.typedRevision == lease?.typedRevision)
            val updated = updatedRecord(context.target, id, existing, username, password) ?: return null
            staged = updated
            check(session() == context.generation)
            return issue(Lease(context, id, version, emptySet(), updated, lease?.typedRevision))
                .also { retained = true }
        } finally {
            if (!retained) {
                existing?.clearSensitiveValues()
                staged?.clearSensitiveValues()
            }
        }
    }

    /** Identical submissions require no prompt. A changed matching account must be explicitly selected for update. */
    private suspend fun duplicate(context: ProviderContext, username: CharArray, password: CharArray): Boolean =
        loginIds(null).firstOrNull { entry ->
            val record = read(entry.id, entry.typed)?.record
            if (record == null) false else try {
                val sameUser = record.username?.withExposed { it.contentEquals(username) } ?: username.isEmpty()
                (sameUser && context.target.matches(record)).also { matching ->
                    if (matching) require(record.password?.withExposed { it.contentEquals(password) } == true)
                }
            } finally {
                record.clearSensitiveValues()
            }
        } != null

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
            if (lease.typedRevision == null) {
                writer.save(pending, lease.version) { session() == context.generation }
            } else {
                updateTyped(lease, pending)
            }
        } finally {
            pending.clearSensitiveValues()
        }
    }

    private suspend fun currentTypedRevision(id: CredentialId): String? =
        items.get(id)?.let { item -> item.revision.also { item.clearSensitiveValues() } }

    private suspend fun updateTyped(lease: Lease, pending: Credential) {
        val item = requireNotNull(items.get(lease.id))
        try {
            require(item.revision == lease.typedRevision)
            val login = item.body as ItemPayload.Login
            checkCurrent(lease.context)
            val replacement = ItemPayload.Login(pending.username, login.email, pending.password, login.urls, login.otp)
            items.update(item.copy(body = replacement)).clearSensitiveValues()
        } finally {
            item.clearSensitiveValues()
        }
    }

    private fun issue(lease: Lease): String {
        val token = UUID.randomUUID().toString()
        synchronized(leases) {
            if (leases.size >= 256) {
                val oldest = leases.keys.first()
                leases.remove(oldest)?.pending?.clearSensitiveValues()
            }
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

    override fun revoke(client: String?) {
        synchronized(leases) {
            leases.values.removeAll { lease ->
                (client == null || lease.context.client == client).also { drop ->
                    if (drop) lease.pending?.clearSensitiveValues()
                }
            }
        }
    }
}
