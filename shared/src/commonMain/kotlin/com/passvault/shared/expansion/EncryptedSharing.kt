@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package com.passvault.shared.expansion

import com.passvault.core.crypto.Argon2Parameters
import com.passvault.core.crypto.CryptoEngine
import com.passvault.core.crypto.CryptoEnvelope
import com.passvault.core.database.item.VaultItemRepository
import com.passvault.core.domain.item.ItemPayload
import com.passvault.core.domain.item.VaultItem
import com.passvault.core.domain.item.VaultItemType
import com.passvault.core.domain.model.BackupPasswordPolicy
import com.passvault.core.domain.model.CredentialId
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.sync.model.Fields
import com.passvault.core.sync.sharing.AgreementKey
import com.passvault.core.sync.sharing.EncryptedShareEnvelope
import com.passvault.core.sync.sharing.ItemSharing
import com.passvault.core.sync.sharing.ShareConsumptionStore
import com.passvault.core.sync.sharing.ShareHeader
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.uuid.Uuid

/** Sender and recipient must already be authenticated by the host's enrolled trust directory. */
internal class EncryptedSharing(
    private val items: VaultItemRepository,
    private val sharing: ItemSharing,
    private val recipient: AgreementKey,
    private val receipts: ShareConsumptionStore,
    private val verifyRecipient: (ByteArray) -> Boolean,
    private val authorizeSender: (ShareHeader) -> Boolean,
    private val crypto: CryptoEngine,
    private val clock: Clock = Clock.System,
    val trust: SharingTrust? = null,
) {
    suspend fun choices(): List<ShareItem> = buildList {
        var cursor = ""
        do {
            val page = items.listSummariesPage(after = cursor)
            page.items.filter { it.type == VaultItemType.SECURE_NOTE }.forEach { add(ShareItem(it.id, it.title)) }
            cursor = page.nextCursor ?: break
        } while (true)
    }

    suspend fun seal(id: CredentialId, recipientKey: String, expiry: Duration, password: SensitiveText): String {
        require(expiry.isPositive() && expiry <= 30.days)
        val peer = requireNotNull(recipientKey.decodeBase64()).toByteArray()
        try {
            require(peer.size == KEY_SIZE)
            val item = requireNotNull(items.get(id))
            try {
                require(item.deletedAt == null)
                val note = item.body as ItemPayload.SecureNote
                val fields = mapOf("title" to item.title.toStringUnsafe(), "note" to note.text.toStringUnsafe())
                val expiresAt = (clock.now() + expiry).toEpochMilliseconds()
                val envelope = sharing.seal(fields, fields.keys, peer, expiresAt, verifyRecipient)
                return PassphraseEnvelope(crypto).seal(envelope, password)
            } finally {
                item.clearSensitiveValues()
            }
        } finally {
            peer.fill(0)
        }
    }

    suspend fun import(text: String, password: SensitiveText) {
        val envelope = PassphraseEnvelope(crypto).open(text, password)
        val now = clock.now().toEpochMilliseconds()
        val fields = sharing.open(envelope, recipient, now, authorizeSender, receipts)
        importNote(fields, now)
    }

    private suspend fun importNote(fields: Fields, now: Long) {
        require(fields.keys == setOf("title", "note"))
        val item = VaultItem(
            id = CredentialId(Uuid.random().toString()),
            revision = "",
            title = SensitiveText.from(fields.getValue("title")),
            body = ItemPayload.SecureNote(SensitiveText.from(fields.getValue("note"))),
            createdAt = now,
            updatedAt = now,
        )
        try {
            items.create(item).clearSensitiveValues()
        } finally {
            item.clearSensitiveValues()
        }
    }

    companion object {
        private const val KEY_SIZE = 32
    }
}

internal data class ShareItem(val id: CredentialId, val title: String) {
    override fun toString() = "ShareItem([REDACTED])"
}

/** Outer passphrase protection leaves the signed recipient and single-use receipt unchanged. */
internal class PassphraseEnvelope(private val crypto: CryptoEngine) {
    suspend fun seal(envelope: EncryptedShareEnvelope, password: SensitiveText): String {
        val salt = crypto.generateRandom(SALT_BYTES).getOrThrow()
        val plain = encodeEnvelope(envelope)
        return try {
            withKey(password, salt) { key ->
                val encrypted = crypto.encrypt(plain, key, AAD).getOrThrow()
                try {
                    val wire = salt + encrypted.nonce + CryptoEnvelope.encode(encrypted)
                    try {
                        PREFIX + wire.toByteString().base64()
                    } finally {
                        crypto.secureWipe(wire)
                    }
                } finally {
                    encrypted.clear()
                }
            }
        } finally {
            crypto.secureWipe(plain)
            crypto.secureWipe(salt)
        }
    }

    suspend fun open(text: String, password: SensitiveText): EncryptedShareEnvelope {
        require(text.length <= MAX_WIRE && text.startsWith(PREFIX))
        val wire = requireNotNull(text.removePrefix(PREFIX).decodeBase64()).toByteArray()
        return try {
            require(wire.size > HEADER_BYTES)
            val salt = wire.copyOfRange(0, SALT_BYTES)
            try {
                withKey(password, salt) { key -> decryptEnvelope(wire, key) }
            } finally {
                crypto.secureWipe(salt)
            }
        } finally {
            crypto.secureWipe(wire)
        }
    }

    private suspend fun decryptEnvelope(wire: ByteArray, key: ByteArray): EncryptedShareEnvelope {
        val nonce = wire.copyOfRange(SALT_BYTES, HEADER_BYTES)
        val ciphertext = CryptoEnvelope.normalize(wire.copyOfRange(HEADER_BYTES, wire.size))
        val plain = crypto.decrypt(ciphertext, nonce, key, AAD).getOrThrow()
        return try {
            decodeEnvelope(plain)
        } finally {
            crypto.secureWipe(plain)
        }
    }

    private suspend inline fun <T> withKey(password: SensitiveText, salt: ByteArray, block: (ByteArray) -> T): T {
        require(BackupPasswordPolicy.acceptsNew(password))
        val input = password.toUtf8ByteArray()
        val derived = try {
            val profile = Argon2Parameters.INTERACTIVE
            crypto.deriveKey(input, salt, profile.opsLimit, profile.memLimit).getOrThrow()
        } finally {
            crypto.secureWipe(input)
        }
        return try {
            block(derived.key)
        } finally {
            derived.clear()
        }
    }

    private companion object {
        const val PREFIX = "PV-SHARE-1:"
        const val SALT_BYTES = 16
        const val HEADER_BYTES = SALT_BYTES + 24
        const val MAX_WIRE = 12 * 1024 * 1024
        val AAD = PREFIX.encodeToByteArray()
    }
}

private fun encodeEnvelope(envelope: EncryptedShareEnvelope): ByteArray {
    val header = envelope.header
    require(header.version == 1)
    val fields = listOf(
        header.sender, header.recipient, header.ephemeral, header.receipt, requireNotNull(header.expiresAt).toString(),
        header.senderFingerprint, envelope.ciphertext, envelope.signature, envelope.wrappedKey,
    )
    require(fields.none { '\n' in it })
    return fields.joinToString("\n").encodeToByteArray()
}

private fun decodeEnvelope(plain: ByteArray): EncryptedShareEnvelope {
    val fields = plain.decodeToString(throwOnInvalidSequence = true).split('\n', limit = 10)
    require(fields.size == 9)
    return EncryptedShareEnvelope(
        ShareHeader(1, fields[0], fields[1], fields[2], fields[3], fields[4].toLong(), fields[5]),
        fields[6],
        fields[7],
        fields[8],
    )
}
