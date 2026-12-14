@file:OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class, kotlin.uuid.ExperimentalUuidApi::class)

package com.passvault.shared.expansion

import com.passvault.core.crypto.CryptoEnvelope
import com.passvault.core.domain.model.SensitiveText
import okio.Buffer
import okio.ByteString.Companion.toByteString
import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlin.uuid.Uuid

internal fun createMultiplatformExpansionRecovery(
    context: ExpansionContext,
    clock: Clock = Clock.System,
): ExpansionRecovery = ExpansionRecovery(
    recovery = RecoveryKitController(MultiplatformRecoveryKit(context)),
    emergency = EmergencyAccessController(MultiplatformEmergencyAccess(context, clock)),
    close = {},
)

internal class MultiplatformRecoveryKit(
    private val context: ExpansionContext,
) : RecoveryKitAccess {
    private val persistence = context.state("recovery-kit")

    override suspend fun activeFingerprint(): String? {
        val stored = persistence.read() ?: return null
        return try {
            if (stored.size <= SLOT_HEADER_BYTES) null else readHeader(stored).slotId
        } finally {
            stored.fill(0)
        }
    }

    override suspend fun generate(): SensitiveText {
        check(context.authentication.confirm()) { "Fresh master-password confirmation required" }
        context.requireCurrent()
        val prior = persistence.read()
        val nextEpoch = if (prior == null) {
            1L
        } else {
            try {
                check(prior.size <= SLOT_HEADER_BYTES) { "Active recovery slot must be revoked before regenerating" }
                readHeader(prior).epoch + 1L
            } finally {
                prior.fill(0)
            }
        }
        val slotId = Uuid.random().toString()
        val binding = slotBinding(context.vaultId, nextEpoch, slotId)
        val rawKey = context.crypto.generateRandom(KEY_BYTES).getOrThrow()
        val codeChars = formatRecoveryCode(rawKey)
        val wrapKey = context.crypto.deriveSubkey(rawKey, "$RECOVERY_KDF_CONTEXT:$binding").getOrThrow()
        try {
            val wrapped = context.withKey { vek ->
                context.crypto.encrypt(vek, wrapKey, binding.encodeToByteArray()).getOrThrow()
            }
            try {
                persistence.update { existing ->
                    if (existing != null) {
                        val header = readHeader(existing)
                        require(header.vaultId == context.vaultId && nextEpoch > header.epoch) {
                            "Recovery slot epoch is stale"
                        }
                    }
                    encodeSlot(context.vaultId, nextEpoch, slotId, wrapped.nonce, wrapped.ciphertext) to Unit
                }
            } finally {
                wrapped.clear()
            }
            return SensitiveText.from(codeChars)
        } finally {
            rawKey.fill(0)
            wrapKey.fill(0)
            codeChars.fill('\u0000')
        }
    }

    override suspend fun verify(code: CharArray): Boolean {
        val stored = persistence.read()
        val rawKey = if (stored != null && stored.size > SLOT_HEADER_BYTES) parseRecoveryCode(code) else null
        return try {
            if (stored == null || rawKey == null) false else verifyStoredSlot(stored, rawKey)
        } finally {
            stored?.fill(0)
            rawKey?.fill(0)
        }
    }

    private suspend fun verifyStoredSlot(stored: ByteArray, rawKey: ByteArray): Boolean {
        val header = readHeader(stored)
        val input = Buffer().write(stored, SLOT_HEADER_BYTES, stored.size - SLOT_HEADER_BYTES)
        val nonce = input.readByteArray(NONCE_BYTES.toLong())
        val ciphertext = input.readByteArray()
        val binding = slotBinding(header.vaultId, header.epoch, header.slotId)
        val wrapKey = context.crypto.deriveSubkey(rawKey, "$RECOVERY_KDF_CONTEXT:$binding").getOrThrow()
        val recovered = try {
            context.crypto.decrypt(ciphertext, nonce, wrapKey, binding.encodeToByteArray()).getOrNull()
        } finally {
            wrapKey.fill(0)
        }
        return if (recovered == null) {
            false
        } else {
            try {
                context.withKey { currentVek -> context.crypto.constantTimeEquals(currentVek, recovered) }
            } finally {
                recovered.fill(0)
            }
        }
    }

    override suspend fun revoke() {
        check(context.authentication.confirm()) { "Fresh master-password confirmation required" }
        context.requireCurrent()
        persistence.update { previous ->
            val stored = requireNotNull(previous) { "No active recovery slot" }
            require(stored.size > SLOT_HEADER_BYTES) { "Recovery slot is already revoked" }
            stored.copyOf(SLOT_HEADER_BYTES) to Unit
        }
    }

    private data class SlotHeader(val vaultId: String, val epoch: Long, val slotId: String)

    private fun readHeader(bytes: ByteArray): SlotHeader {
        require(bytes.size >= SLOT_HEADER_BYTES) { "Truncated recovery slot header" }
        val buf = Buffer().write(bytes, 0, SLOT_HEADER_BYTES)
        val vaultUuid = Uuid.fromLongs(buf.readLong(), buf.readLong())
        val epoch = buf.readLong()
        val slotUuid = Uuid.fromLongs(buf.readLong(), buf.readLong())
        require(epoch > 0) { "Invalid recovery epoch" }
        val normalizedVault = if (context.vaultId.startsWith("vault-")) "vault-$vaultUuid" else vaultUuid.toString()
        return SlotHeader(normalizedVault, epoch, slotUuid.toString())
    }

    private fun encodeSlot(
        vaultId: String,
        epoch: Long,
        slotId: String,
        nonce: ByteArray,
        ciphertext: ByteArray,
    ): ByteArray {
        val vaultUuid = parseVaultUuid(vaultId)
        val slotUuid = Uuid.parse(slotId)
        return Buffer()
            .writeLong(vaultUuid.toLongs { msb, _ -> msb })
            .writeLong(vaultUuid.toLongs { _, lsb -> lsb })
            .writeLong(epoch)
            .writeLong(slotUuid.toLongs { msb, _ -> msb })
            .writeLong(slotUuid.toLongs { _, lsb -> lsb })
            .write(nonce)
            .write(ciphertext)
            .readByteArray()
    }

    private fun parseVaultUuid(vaultId: String): Uuid {
        val stripped = vaultId.removePrefix("vault-")
        return runCatching { Uuid.parse(stripped) }.getOrElse {
            val hash = vaultId.encodeToByteArray().toByteString().sha256().toByteArray()
            Uuid.fromByteArray(hash.copyOf(16))
        }
    }

    private companion object {
        const val KEY_BYTES = 32
        const val NONCE_BYTES = 24
        const val SLOT_HEADER_BYTES = 40
        const val RECOVERY_KDF_CONTEXT = "passvault/recovery-kit/v1"
        const val CODE_PREFIX = "PV-RK1-"
        val BASE32 = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789".toCharArray()

        fun slotBinding(vaultId: String, epoch: Long, slotId: String) = "PV-RK1:$vaultId:$epoch:$slotId"

        fun formatRecoveryCode(rawKey: ByteArray): CharArray {
            val checksum = rawKey.toByteString().sha256().toByteArray().copyOf(2)
            val combined = rawKey + checksum
            val chars = encodeBase32(combined)
            val grouped = chars.concatToString().chunked(4).joinToString("-")
            return (CODE_PREFIX + grouped).toCharArray()
        }

        fun parseRecoveryCode(code: CharArray): ByteArray? {
            val normalized = code.concatToString().trim().uppercase()
            val body = normalized.takeIf { it.startsWith(CODE_PREFIX) }?.removePrefix(CODE_PREFIX)?.replace("-", "")
            val decoded = body?.let(::decodeBase32)?.takeIf { it.size == KEY_BYTES + 2 }
            val key = decoded?.copyOf(KEY_BYTES)
            val valid = key != null && verifyChecksum(key, decoded)
            if (!valid) key?.fill(0)
            return if (valid) key else null
        }

        fun verifyChecksum(key: ByteArray, decoded: ByteArray): Boolean {
            val expected = key.toByteString().sha256().toByteArray()
            return decoded[KEY_BYTES] == expected[0] && decoded[KEY_BYTES + 1] == expected[1]
        }

        fun encodeBase32(bytes: ByteArray): CharArray {
            val out = StringBuilder()
            var buffer = 0
            var bits = 0
            for (b in bytes) {
                buffer = (buffer shl 8) or (b.toInt() and 0xFF)
                bits += 8
                while (bits >= 5) {
                    bits -= 5
                    out.append(BASE32[(buffer ushr bits) and 0x1F])
                }
            }
            if (bits > 0) out.append(BASE32[(buffer shl (5 - bits)) and 0x1F])
            return out.toString().toCharArray()
        }

        fun decodeBase32(input: String): ByteArray? {
            val out = Buffer()
            var buffer = 0
            var bits = 0
            for (ch in input) {
                val idx = BASE32.indexOf(ch)
                if (idx < 0) return null
                buffer = (buffer shl 5) or idx
                bits += 5
                if (bits >= 8) {
                    bits -= 8
                    out.writeByte((buffer ushr bits) and 0xFF)
                }
            }
            return out.readByteArray()
        }
    }
}

internal class MultiplatformEmergencyAccess(
    private val context: ExpansionContext,
    private val clock: Clock = Clock.System,
) : EmergencyAccess {
    private val persistence = context.state("emergency-access")

    override suspend fun contacts(): List<EmergencyContact> = readGrants().map { grant ->
        EmergencyContact(
            id = grant.id,
            fingerprint = grant.fingerprint,
            waitingDays = grant.waitingDays,
            status = grant.status,
            deadlineMillis = grant.deadlineMillis.takeIf { grant.status == EmergencyStatus.Requested },
        )
    }

    override suspend fun enroll(publicKey: String, waitingDays: Int) {
        require(waitingDays in 1..30) { "Waiting period must be 1..30 days" }
        val rawPublicKey = decodeRecipientX25519Key(publicKey)
        check(context.authentication.confirm()) { "Fresh master-password confirmation required" }
        context.requireCurrent()
        val fingerprint = rawPublicKey.toByteString().sha256().hex()
        val grant = StoredEmergencyGrant(
            id = Uuid.random().toString(),
            recipientPublicKey = rawPublicKey,
            fingerprint = fingerprint,
            waitingDays = waitingDays,
            status = EmergencyStatus.Enrolled,
            deadlineMillis = null,
        )
        mutateGrants { grants ->
            require(grants.size < MAX_CONTACTS) { "Maximum emergency contacts reached" }
            require(grants.none { it.fingerprint == fingerprint && it.status != EmergencyStatus.Revoked }) {
                "Emergency contact already enrolled"
            }
            (grants + grant) to Unit
        }
    }

    override suspend fun request(id: String) {
        check(context.authentication.confirm()) { "Fresh master-password confirmation required" }
        context.requireCurrent()
        val now = clock.now().toEpochMilliseconds()
        updateGrant(id) { grant ->
            require(grant.status == EmergencyStatus.Enrolled) { "Only enrolled grants can be requested" }
            grant.copy(
                status = EmergencyStatus.Requested,
                deadlineMillis = now + grant.waitingDays * MILLIS_PER_DAY,
            )
        }
    }

    override suspend fun release(id: String, approveNow: Boolean): String {
        check(context.authentication.confirm()) { "Fresh master-password confirmation required" }
        context.requireCurrent()
        val now = clock.now().toEpochMilliseconds()
        val grant = readGrants().singleOrNull { it.id == id }
            ?: throw IllegalArgumentException("Unknown emergency grant")
        require(grant.status == EmergencyStatus.Requested) { "Emergency grant must be in Requested state" }
        if (!approveNow) {
            val deadline = requireNotNull(grant.deadlineMillis)
            require(now >= deadline) { "Emergency waiting period has not elapsed" }
        }
        val ephemeral = SodiumAgreementKey()
        val shared = ephemeral.agree(grant.recipientPublicKey)
        val wrapKey = context.crypto.deriveSubkey(shared, "$EMERGENCY_KDF_CONTEXT:$id").getOrThrow()
        return try {
            val wrapped = context.withKey { vek ->
                context.crypto.encrypt(vek, wrapKey, "PVE1:$id".encodeToByteArray()).getOrThrow()
            }
            try {
                updateGrant(id) { current ->
                    require(current.status == EmergencyStatus.Requested) { "Grant state changed concurrently" }
                    current.copy(status = EmergencyStatus.Released)
                }
                val pubBytes = ephemeral.publicKey
                val encoded = CryptoEnvelope.encode(wrapped)
                val envelope = Buffer()
                    .writeUtf8("PVE1")
                    .writeUtf8(id)
                    .writeInt(pubBytes.size)
                    .write(pubBytes)
                    .write(wrapped.nonce)
                    .write(encoded)
                    .readByteArray()
                Base64.encode(envelope)
            } finally {
                wrapped.clear()
            }
        } finally {
            ephemeral.clear()
            shared.fill(0)
            wrapKey.fill(0)
        }
    }

    override suspend fun deny(id: String) = updateGrant(id) { grant ->
        require(grant.status == EmergencyStatus.Requested) { "Only requested grants can be denied" }
        grant.copy(status = EmergencyStatus.Denied, deadlineMillis = null)
    }

    override suspend fun cancel(id: String) = updateGrant(id) { grant ->
        require(grant.status == EmergencyStatus.Requested) { "Only requested grants can be cancelled" }
        grant.copy(status = EmergencyStatus.Cancelled, deadlineMillis = null)
    }

    override suspend fun revoke(id: String) {
        check(context.authentication.confirm()) { "Fresh master-password confirmation required" }
        context.requireCurrent()
        updateGrant(id) { grant ->
            require(grant.status != EmergencyStatus.Revoked) { "Grant is already revoked" }
            grant.copy(status = EmergencyStatus.Revoked, deadlineMillis = null)
        }
    }

    private suspend fun readGrants(): List<StoredEmergencyGrant> {
        val raw = persistence.read() ?: return emptyList()
        return try {
            decodeGrants(raw)
        } finally {
            raw.fill(0)
        }
    }

    private suspend fun <R> mutateGrants(
        transform: (List<StoredEmergencyGrant>) -> Pair<List<StoredEmergencyGrant>, R>,
    ): R = persistence.update { prior ->
        val current = if (prior == null) emptyList() else decodeGrants(prior)
        val (updated, result) = transform(current)
        encodeGrants(updated) to result
    }

    private suspend fun updateGrant(id: String, transform: (StoredEmergencyGrant) -> StoredEmergencyGrant) {
        mutateGrants { grants ->
            val index = grants.indexOfFirst { it.id == id }
            require(index >= 0) { "Unknown emergency grant" }
            val next = grants.toMutableList()
            next[index] = transform(next[index])
            next to Unit
        }
    }

    private data class StoredEmergencyGrant(
        val id: String,
        val recipientPublicKey: ByteArray,
        val fingerprint: String,
        val waitingDays: Int,
        val status: EmergencyStatus,
        val deadlineMillis: Long?,
    )

    private companion object {
        const val STORE_MAGIC = 0x50564541 // "PVEA"
        const val STORE_VERSION = 1
        const val MAX_CONTACTS = 10
        const val MILLIS_PER_DAY = 86_400_000L
        const val EMERGENCY_KDF_CONTEXT = "passvault/emergency-release/v1"
        val X25519_SPKI_PREFIX = byteArrayOf(
            0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x6e, 0x03, 0x21, 0x00,
        )

        fun encodeGrants(grants: List<StoredEmergencyGrant>): ByteArray {
            val out = Buffer().writeInt(STORE_MAGIC).writeInt(STORE_VERSION).writeInt(grants.size)
            for (g in grants) {
                val idBytes = g.id.encodeToByteArray()
                val fpBytes = g.fingerprint.encodeToByteArray()
                out.writeInt(idBytes.size).write(idBytes)
                    .writeInt(g.recipientPublicKey.size).write(g.recipientPublicKey)
                    .writeInt(fpBytes.size).write(fpBytes)
                    .writeInt(g.waitingDays)
                    .writeInt(g.status.ordinal)
                    .writeByte(if (g.deadlineMillis != null) 1 else 0)
                    .writeLong(g.deadlineMillis ?: 0L)
            }
            return out.readByteArray()
        }

        fun decodeGrants(bytes: ByteArray): List<StoredEmergencyGrant> {
            val buf = Buffer().write(bytes)
            require(buf.readInt() == STORE_MAGIC && buf.readInt() == STORE_VERSION) { "Corrupt emergency state" }
            val count = buf.readInt()
            require(count in 0..MAX_CONTACTS) { "Invalid emergency contact count" }
            return List(count) {
                val id = buf.readUtf8(buf.readInt().toLong())
                val keyLen = buf.readInt()
                require(keyLen == 32) { "Invalid stored recipient key" }
                val pubKey = buf.readByteArray(keyLen.toLong())
                val fp = buf.readUtf8(buf.readInt().toLong())
                val days = buf.readInt()
                val status = EmergencyStatus.entries[buf.readInt()]
                val hasDeadline = buf.readByte().toInt() != 0
                val deadline = buf.readLong().takeIf { hasDeadline }
                StoredEmergencyGrant(id, pubKey, fp, days, status, deadline)
            }
        }

        fun decodeRecipientX25519Key(encoded: String): ByteArray {
            val bytes = Base64.decode(encoded.trim())
            return when {
                bytes.size == 32 -> bytes
                bytes.size == 44 && bytes.copyOf(X25519_SPKI_PREFIX.size).contentEquals(X25519_SPKI_PREFIX) ->
                    bytes.copyOfRange(X25519_SPKI_PREFIX.size, 44)
                else -> throw IllegalArgumentException("Recipient key must be 32-byte raw or X.509 SPKI X25519")
            }
        }
    }
}
