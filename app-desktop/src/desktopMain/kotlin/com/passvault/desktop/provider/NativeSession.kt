package com.passvault.desktop.provider

import com.ionspin.kotlin.crypto.aead.AuthenticatedEncryptionWithAssociatedData
import java.io.Closeable
import java.nio.ByteBuffer
import java.util.Base64

internal data class NativeFrame(val seq: String, val data: String)

/** Transport following mutual Noise approval. Takes ownership of the 96-byte HKDF output. */
@OptIn(ExperimentalUnsignedTypes::class)
internal class NativeSession(private val keys: ByteArray, transcriptHash: ByteArray) : Closeable {
    private val hash = transcriptHash.copyOf()
    private var sent = 0uL
    private var received = 0uL
    private var closed = false

    init {
        require(keys.size == 96 && hash.size == 32)
    }

    @Synchronized
    fun seal(plaintext: ByteArray): NativeFrame {
        check(!closed)
        var success = false
        try {
            require(sent < ULong.MAX_VALUE && plaintext.size <= 65536 - 16)
            val seq = sent.toString()
            val overhead = """{"type":"frame","data":{"seq":"$seq","data":""}}""".length
            require(4 * ((plaintext.size + 18) / 3) + overhead <= 65536)
            val cipher = crypt(1, sent, plaintext)
            val frame = NativeFrame(seq, Base64.getEncoder().encodeToString(cipher))
            sent++
            success = true
            return frame
        } finally {
            if (!success) close()
        }
    }

    @Synchronized
    fun open(frame: NativeFrame): ByteArray {
        check(!closed)
        var success = false
        try {
            require(received < ULong.MAX_VALUE && frame.seq == received.toString())
            val overhead = """{"type":"frame","data":{"seq":"${frame.seq}","data":""}}""".length
            require(frame.data.length <= 65536 - overhead)
            val cipher = Base64.getDecoder().decode(frame.data)
            require(cipher.size >= 16 && Base64.getEncoder().encodeToString(cipher) == frame.data)
            val message = crypt(0, received, cipher)
            received++
            success = true
            return message
        } finally {
            if (!success) close()
        }
    }

    private fun crypt(direction: Int, seq: ULong, input: ByteArray): ByteArray {
        val key = keys.copyOfRange(direction * 32, direction * 32 + 32)
        val offset = 64 + direction * 16
        val nonce = ByteBuffer.allocate(24).put(keys, offset, 16).putLong(seq.toLong()).array().asUByteArray()
        // Definite CBOR array [version, bytes(32), direction, unsigned sequence].
        val aad = (byteArrayOf(0x84.toByte(), 1, 0x58, 32) + hash + direction.toByte() + uint(seq)).asUByteArray()
        val aead = AuthenticatedEncryptionWithAssociatedData
        return try {
            if (direction == 1) {
                aead.xChaCha20Poly1305IetfEncrypt(input.asUByteArray(), aad, nonce, key.asUByteArray()).asByteArray()
            } else {
                aead.xChaCha20Poly1305IetfDecrypt(input.asUByteArray(), aad, nonce, key.asUByteArray()).asByteArray()
            }
        } finally {
            key.fill(0)
        }
    }

    private fun uint(value: ULong): ByteArray = when {
        value < 24u -> byteArrayOf(value.toByte())
        value <= 0xffu -> byteArrayOf(24, value.toByte())
        value <= 0xffffu -> ByteBuffer.allocate(3).put(25).putShort(value.toShort()).array()
        value <= 0xffffffffu -> ByteBuffer.allocate(5).put(26).putInt(value.toInt()).array()
        else -> ByteBuffer.allocate(9).put(27).putLong(value.toLong()).array()
    }

    @Synchronized
    override fun close() {
        keys.fill(0)
        closed = true
    }
}
