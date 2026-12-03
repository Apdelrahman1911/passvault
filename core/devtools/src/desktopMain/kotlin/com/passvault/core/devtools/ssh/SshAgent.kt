package com.passvault.core.devtools.ssh

import com.passvault.core.devtools.AuditEvent
import com.passvault.core.devtools.AuditTrail
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.EdECPublicKey

internal const val MAX_FRAME = 256 * 1024
private val algorithm = "ssh-ed25519".toByteArray()

internal fun wire(write: DataOutputStream.() -> Unit): ByteArray {
    val output = ByteArrayOutputStream()
    DataOutputStream(output).use(write)
    return output.toByteArray()
}

internal fun DataOutputStream.field(bytes: ByteArray) {
    writeInt(bytes.size)
    write(bytes)
}

private fun DataInputStream.field(): ByteArray {
    val length = readInt()
    require(length in 0..available())
    return ByteArray(length).also(::readFully)
}

enum class KeyPolicy { ALWAYS_CONFIRM, SESSION_ALLOW, LOCKED_DENY }

class AgentKey(
    publicKey: EdECPublicKey,
    private val privateKey: PrivateKey,
    val comment: String,
    val policy: KeyPolicy,
) {
    init {
        require(publicKey.params.name == "Ed25519" && comment.length <= 256 && comment.all { it in ' '..'~' })
    }

    internal fun sign(challenge: ByteArray): ByteArray = Signature.getInstance("Ed25519").run {
        initSign(privateKey)
        update(challenge)
        sign()
    }

    internal val blob = wire {
        field(algorithm)
        val raw = publicKey.point.y.toByteArray().reversedArray().copyOf(32)
        if (publicKey.point.isXOdd) raw[31] = (raw[31].toInt() or 128).toByte()
        field(raw)
    }
}

class SshAgent(
    keys: List<AgentKey>,
    private val confirm: (AgentKey, ByteArray) -> Boolean,
    private val audit: AuditTrail,
) {
    private val keys = keys.toList()
    private var locked = false
    private var epoch = 0L

    @Synchronized
    fun lock() {
        locked = true
        epoch++
    }

    /** Create one handler per accepted connection. A session allowance never crosses connections. */
    fun connection(): (ByteArray) -> ByteArray {
        val allowed = mutableSetOf<AgentKey>()
        return { payload -> handle(payload, allowed) }
    }

    private fun handle(payload: ByteArray, allowed: MutableSet<AgentKey>): ByteArray {
        val response = try {
            require(payload.size in 1..MAX_FRAME)
            val input = DataInputStream(payload.inputStream())
            when (input.readUnsignedByte()) {
                11 -> identities(input)
                13 -> sign(input, allowed)
                else -> byteArrayOf(5)
            }
        } catch (_: IOException) {
            byteArrayOf(5)
        } catch (_: IllegalArgumentException) {
            byteArrayOf(5)
        } catch (_: GeneralSecurityException) {
            byteArrayOf(5)
        }
        audit.record(AuditEvent.SSH, response.first().toInt() != 5)
        return response
    }

    @Synchronized
    private fun identities(input: DataInputStream) = wire {
        require(input.available() == 0)
        writeByte(12)
        val visible = keys.filter { !locked && it.policy != KeyPolicy.LOCKED_DENY }
        writeInt(visible.size)
        visible.forEach {
            field(it.blob)
            field(it.comment.toByteArray())
        }
    }

    private fun sign(input: DataInputStream, allowed: MutableSet<AgentKey>): ByteArray {
        val blob = input.field()
        val challenge = input.field()
        require(input.readInt() == 0 && input.available() == 0)
        val key = requireNotNull(keys.singleOrNull { it.blob.contentEquals(blob) })
        val revision = synchronized(this) {
            require(!locked && key.policy != KeyPolicy.LOCKED_DENY)
            epoch
        }
        require(key in allowed || confirm(key, challenge.copyOf()))
        return synchronized(this) {
            require(!locked && revision == epoch)
            if (key.policy == KeyPolicy.SESSION_ALLOW) allowed.add(key)
            wire {
                writeByte(14)
                field(wire { field(algorithm); field(key.sign(challenge)) })
            }
        }
    }
}
