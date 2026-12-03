package com.passvault.core.security.recovery

import com.passvault.core.crypto.CryptoEngine
import com.passvault.core.crypto.EncryptedData
import com.passvault.core.security.rotation.ReauthenticationGate
import com.passvault.core.security.rotation.SensitiveAction
import java.security.MessageDigest
import java.util.UUID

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
    fun printableSheet(gate: ReauthenticationGate): RecoverySheet {
        gate.consume(SensitiveAction.RECOVERY_EXPORT, slot.binding())
        check(key.first() != '\u0000')
        return RecoverySheet(slot.vault, key.copyOf())
    }

    @Synchronized
    override fun close() = key.fill('\u0000')
    override fun toString() = "RecoveryKit([REDACTED])"
}

class RecoveryKitGenerator(private val crypto: CryptoEngine) {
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
                val verified = recover(slot, formatted, envelope)
                try {
                    check(crypto.constantTimeEquals(vek, verified))
                } finally {
                    verified.fill(0)
                }
                return RecoveryKit(slot, envelope, formatted).also { transferred = true }
            } finally {
                if (!transferred) formatted.fill('\u0000')
            }
        } finally {
            raw.fill(0)
        }
    }

    suspend fun recover(slot: RecoverySlot, printed: CharArray, envelope: EncryptedData): ByteArray {
        val raw = RecoveryKeyCodec.decode(printed)
        return try {
            withKek(raw, slot) { kek ->
                crypto.decrypt(envelope.ciphertext, envelope.nonce, kek, slot.binding().encodeToByteArray())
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
