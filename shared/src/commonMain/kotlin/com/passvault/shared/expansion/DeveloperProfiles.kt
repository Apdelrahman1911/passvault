package com.passvault.shared.expansion

import com.passvault.core.database.item.VaultItemRepository
import com.passvault.core.database.item.VaultItemSummary
import com.passvault.core.domain.item.ItemPayload
import com.passvault.core.domain.item.VaultItemType
import com.passvault.core.domain.model.FolderId
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.domain.repository.FolderRepository
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days

internal enum class CertificateState { Expired, ExpiringSoon, Valid, Unknown }

internal fun certificateState(expiresAt: Long?, now: Long): CertificateState = when {
    expiresAt == null -> CertificateState.Unknown
    expiresAt <= now -> CertificateState.Expired
    expiresAt - now <= 30.days.inWholeMilliseconds -> CertificateState.ExpiringSoon
    else -> CertificateState.Valid
}

internal data class DeveloperProfile(
    val name: String?,
    val itemCount: Int,
    val certificates: Map<CertificateState, Int>,
) {
    override fun toString() = "DeveloperProfile([REDACTED])"
}

/** A host with CertificateExpiry can supply the PEM parser, returning epoch milliseconds. */
internal fun interface CertificateExpiryReader {
    fun expiresAt(pem: SensitiveText): Long?
}

internal class DeveloperProfiles(
    private val items: VaultItemRepository,
    private val folders: FolderRepository,
    private val certificateExpiry: CertificateExpiryReader? = null,
    private val clock: Clock = Clock.System,
) {
    suspend fun profiles(): List<DeveloperProfile> {
        val names = folders.getAll().getOrThrow().associate { it.id to it.name }
        val counts = mutableMapOf<FolderId?, ProfileCount>()
        val now = clock.now().toEpochMilliseconds()
        var cursor = ""
        do {
            val page = items.listSummariesPage(after = cursor)
            page.items.filter { it.type in TYPES }.forEach { item ->
                val count = counts.getOrPut(item.folder) { ProfileCount() }
                val status = if (item.type == VaultItemType.CERTIFICATE) certificateState(expiry(item), now) else null
                count.include(status)
            }
            cursor = page.nextCursor ?: break
        } while (true)
        return counts.map { (id, count) -> count.profile(names[id]) }
            .sortedBy { it.name }
    }

    private suspend fun expiry(summary: VaultItemSummary): Long? {
        val parse = certificateExpiry ?: return summary.expiresAt
        val item = items.get(summary.id)
        return try {
            val pem = (item?.body as? ItemPayload.Certificate)?.chainPem
            if (pem == null) summary.expiresAt else parse.expiresAt(pem)
        } finally {
            item?.clearSensitiveValues()
        }
    }

    private companion object {
        val TYPES = setOf(
            VaultItemType.SSH_KEY, VaultItemType.API_KEY, VaultItemType.DATABASE_CREDENTIAL,
            VaultItemType.SERVER_CREDENTIAL, VaultItemType.CERTIFICATE,
        )
    }
}


internal class ProfileCount {
    private var items = 0
    private val certificates = mutableMapOf<CertificateState, Int>()

    fun include(status: CertificateState?) {
        items++
        if (status != null) certificates[status] = (certificates[status] ?: 0) + 1
    }

    fun profile(name: String?): DeveloperProfile = DeveloperProfile(name, items, certificates.toMap())
}
