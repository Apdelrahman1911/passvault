package com.passvault.core.security.recovery

import com.passvault.core.crypto.CryptoEngine
import com.passvault.core.crypto.EncryptedData
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.security.rotation.ReauthenticationGate
import com.passvault.core.security.rotation.SensitiveAction
import java.security.MessageDigest
import java.util.UUID
import okio.Buffer

data class RecoverySlot(val vault: UUID, val epoch: Long, val id: UUID) {
    init {
        require(epoch > 0)
    }

    fun binding() = "PV-RK1:$vault:$epoch:$id"
}

class RecoverySheet internal constructor(private val vault: UUID, private val key: CharArray) : AutoCloseable {
    @Synchronized
    fun renderHtml(output: java.io.Writer) {
        check(key.first() != '\u0000')
        try {
            output.write("<h1>PassVault recovery kit</h1><p>Vault $vault</p><pre>")
            output.write(key)
            output.write("</pre><p>Keep this sheet offline with a matching vault copy. ")
            output.write("Retain the backup credential separately.</p>")
        } finally {
            close()
        }
    }

    @Synchronized
    override fun close() = key.fill('\u0000')
    override fun toString() = "RecoverySheet([REDACTED])"
}

class RecoveryKit internal constructor(
    val slot: RecoverySlot,
    val envelope: EncryptedData,
    private val key: CharArray,
) : AutoCloseable {
    @Synchronized
    fun exportCode(gate: ReauthenticationGate): SensitiveText {
        gate.consume(SensitiveAction.RECOVERY_EXPORT, slot.binding())
        check(key.first() != '\u0000')
        return SensitiveText.from(key)
    }

    @Synchronized
    fun printableSheet(gate: ReauthenticationGate): RecoverySheet {
        gate.consume(SensitiveAction.RECOVERY_EXPORT, slot.binding())
        check(key.first() != '\u0000')
        return RecoverySheet(slot.vault, key.copyOf())
    }

    @Synchronized
    override fun close() = key.fill('\u0000')
    override fun toString() = "RecoveryKit([REDACTED])"
}

class RecoveryKitGenerator(
    private val crypto: CryptoEngine,
    private val persistence: EncryptedRecoveryState? = null,
) {
    suspend fun activeSlot(): RecoverySlot? {
        val stored = persistence?.read() ?: return null
        return try {
            readSlot(Buffer().write(stored)).takeIf { stored.size > SLOT_HEADER_BYTES }
        } finally {
            stored.fill(0)
        }
    }

    suspend fun nextEpoch(): Long {
        val stored = persistence?.read() ?: return 1
        return try {
            Math.addExact(readSlot(Buffer().write(stored)).epoch, 1)
        } finally {
            stored.fill(0)
        }
    }

    suspend fun revokeActive() {
        requireNotNull(persistence).update { previous ->
            val stored = requireNotNull(previous)
            require(stored.size > SLOT_HEADER_BYTES)
            stored.copyOf(SLOT_HEADER_BYTES) to Unit
        }
    }

    suspend fun recoverActive(printed: CharArray): ByteArray {
        val stored = requireNotNull(persistence?.read()) { "No active recovery slot" }
        try {
            val input = Buffer().write(stored)
            val slot = readSlot(input)
            require(input.size == 76L)
            val nonce = input.readByteArray(24)
            val ciphertext = input.readByteArray()
            return open(slot, printed, ciphertext, nonce)
        } finally {
            stored.fill(0)
        }
    }

    private fun readSlot(input: Buffer) = RecoverySlot(
        UUID(input.readLong(), input.readLong()), input.readLong(), UUID(input.readLong(), input.readLong()),
    )

    private suspend fun commitSlot(slot: RecoverySlot, envelope: EncryptedData) {
        persistence?.update { previous ->
            if (previous != null) {
                val existing = readSlot(Buffer().write(previous))
                require(slot.vault == existing.vault && slot.epoch > existing.epoch) { "Recovery generation is stale" }
            }
            Buffer().writeLong(slot.vault.mostSignificantBits).writeLong(slot.vault.leastSignificantBits)
                .writeLong(slot.epoch).writeLong(slot.id.mostSignificantBits).writeLong(slot.id.leastSignificantBits)
                .write(envelope.nonce).write(envelope.ciphertext).readByteArray() to Unit
        }
    }

    suspend fun generate(slot: RecoverySlot, vek: ByteArray): RecoveryKit {
        require(vek.size == 32)
        val raw = crypto.generateRandom(32).getOrThrow()
        try {
            val formatted = RecoveryKeyCodec.format(raw)
            var transferred = false
            try {
                val envelope = withKek(raw, slot) { kek ->
                    crypto.encrypt(vek, kek, slot.binding().encodeToByteArray()).getOrThrow()
                }
                val verified = open(slot, formatted, envelope.ciphertext, envelope.nonce)
                try {
                    check(crypto.constantTimeEquals(vek, verified))
                } finally {
                    verified.fill(0)
                }
                commitSlot(slot, envelope)
                return RecoveryKit(slot, envelope, formatted).also { transferred = true }
            } finally {
                if (!transferred) formatted.fill('\u0000')
            }
        } finally {
            raw.fill(0)
        }
    }

    suspend fun recover(slot: RecoverySlot, printed: CharArray, envelope: EncryptedData): ByteArray {
        if (persistence != null) check(activeSlot() == slot) { "Recovery slot is inactive" }
        return open(slot, printed, envelope.ciphertext, envelope.nonce)
    }

    private suspend fun open(
        slot: RecoverySlot, printed: CharArray, ciphertext: ByteArray, nonce: ByteArray,
    ): ByteArray {
        val raw = RecoveryKeyCodec.decode(printed)
        return try {
            withKek(raw, slot) { kek ->
                crypto.decrypt(ciphertext, nonce, kek, slot.binding().encodeToByteArray())
                    .getOrThrow()
            }
        } finally {
            raw.fill(0)
        }
    }

    private suspend fun <T> withKek(raw: ByteArray, slot: RecoverySlot, block: suspend (ByteArray) -> T): T {
        val kek = crypto.deriveSubkey(raw, slot.binding()).getOrThrow()
        return try {
            block(kek)
        } finally {
            kek.fill(0)
        }
    }
}

private const val SLOT_HEADER_BYTES = 40

internal object RecoveryKeyCodec {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

    fun format(raw: ByteArray): CharArray {
        require(raw.size == 32)
        val payload = raw + checksum(raw)
        return try {
            val output = CharArray(76) { '-' }
            "PV-RK1-".toCharArray().copyInto(output)
            repeat(56) { group ->
                var value = 0
                for (bit in group * 5 until group * 5 + 5) {
                    value = (value shl 1) or ((payload[bit / 8].toInt() ushr (7 - bit % 8)) and 1)
                }
                output[7 + group + group / 4] = ALPHABET[value]
            }
            output
        } finally {
            payload.fill(0)
        }
    }

    fun decode(printed: CharArray): ByteArray {
        require(printed.size in 63..160)
        require("PV-RK1-".indices.all { printed[it].uppercaseChar() == "PV-RK1-"[it] })
        val payload = ByteArray(35)
        try {
            var group = 0
            for (index in 7 until printed.size) {
                val symbol = printed[index].uppercaseChar()
                if (symbol == '-' || symbol == ' ') continue
                require(group < 56)
                val value = ALPHABET.indexOf(symbol)
                require(value >= 0)
                repeat(5) { offset ->
                    val bit = group * 5 + offset
                    val one = (value ushr (4 - offset)) and 1
                    payload[bit / 8] = (payload[bit / 8].toInt() or (one shl (7 - bit % 8))).toByte()
                }
                group++
            }
            require(group == 56)
            val key = payload.copyOf(32)
            if (!MessageDigest.isEqual(checksum(key), payload.copyOfRange(32, 35))) {
                key.fill(0)
                throw IllegalArgumentException("Invalid recovery checksum")
            }
            return key
        } finally {
            payload.fill(0)
        }
    }

    private fun checksum(raw: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").run {
        update("PV-RK1".encodeToByteArray())
        digest(raw).copyOf(3)
    }
}
