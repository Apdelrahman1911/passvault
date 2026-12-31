package com.passvault.core.mcp

import com.passvault.core.domain.model.SensitiveText
import java.nio.ByteBuffer
import java.util.Base64
import java.util.UUID

/** Decoded `PVM1` bearer token holding the public opaque [tokenId] and 32-byte [secret]. */
class ParsedMcpToken(
    val tokenId: String,
    val secret: ByteArray,
) : AutoCloseable {
    override fun close() {
        secret.fill(0)
    }

    override fun toString(): String = "ParsedMcpToken([REDACTED])"
}

/**
 * Encodes and parses `pvm1_<base64url(tokenId_16B || tokenSecret_32B)>` bearer tokens.
 *
 * Raw secrets are never converted to persistent [String] instances; all temporary byte and
 * character buffers are zeroized in `finally`.
 */
object McpTokenCodec {
    const val PREFIX = "pvm1_"
    const val SECRET_BYTES = 32
    private const val UUID_BYTES = 16
    private const val RAW_PAYLOAD_BYTES = UUID_BYTES + SECRET_BYTES
    private const val ENCODED_BODY_LENGTH = 64
    const val EXPECTED_TOKEN_LENGTH = PREFIX.length + ENCODED_BODY_LENGTH

    private val urlEncoder = Base64.getUrlEncoder().withoutPadding()
    private val urlDecoder = Base64.getUrlDecoder()

    fun encode(tokenId: UUID, tokenSecret: ByteArray): SensitiveText {
        require(tokenSecret.size == SECRET_BYTES) { "MCP token secret must be $SECRET_BYTES bytes" }
        val raw = ByteArray(RAW_PAYLOAD_BYTES)
        val encodedBytes = ByteArray(ENCODED_BODY_LENGTH)
        val chars = CharArray(EXPECTED_TOKEN_LENGTH)
        return try {
            val buffer = ByteBuffer.wrap(raw)
            buffer.putLong(tokenId.mostSignificantBits)
            buffer.putLong(tokenId.leastSignificantBits)
            tokenSecret.copyInto(raw, destinationOffset = UUID_BYTES)
            val b64 = urlEncoder.encode(raw)
            try {
                check(b64.size == ENCODED_BODY_LENGTH)
                b64.copyInto(encodedBytes)
                PREFIX.toCharArray().copyInto(chars, 0)
                for (i in encodedBytes.indices) {
                    chars[PREFIX.length + i] = encodedBytes[i].toInt().toChar()
                }
                SensitiveText.from(chars)
            } finally {
                b64.fill(0)
            }
        } finally {
            raw.fill(0)
            encodedBytes.fill(0)
            chars.fill('\u0000')
        }
    }

    fun parse(tokenChars: CharArray): ParsedMcpToken? {
        val (start, end) = trimAsciiBounds(tokenChars)
        val validHeader = (end - start) == EXPECTED_TOKEN_LENGTH &&
            PREFIX.indices.all { tokenChars[start + it] == PREFIX[it] }
        return if (validHeader) decodeBody(tokenChars, start + PREFIX.length) else null
    }

    private fun decodeBody(tokenChars: CharArray, bodyStart: Int): ParsedMcpToken? {
        val bodyBytes = ByteArray(ENCODED_BODY_LENGTH)
        var decoded: ByteArray? = null
        return try {
            var allBase64Url = true
            for (i in 0 until ENCODED_BODY_LENGTH) {
                val ch = tokenChars[bodyStart + i]
                if (!isBase64UrlChar(ch)) {
                    allBase64Url = false
                    break
                }
                bodyBytes[i] = ch.code.toByte()
            }
            if (!allBase64Url) {
                null
            } else {
                decoded = runCatching { urlDecoder.decode(bodyBytes) }.getOrNull()
                decoded?.takeIf { it.size == RAW_PAYLOAD_BYTES }?.let { raw ->
                    val bb = ByteBuffer.wrap(raw, 0, UUID_BYTES)
                    val uuid = UUID(bb.long, bb.long)
                    ParsedMcpToken(uuid.toString(), raw.copyOfRange(UUID_BYTES, RAW_PAYLOAD_BYTES))
                }
            }
        } finally {
            bodyBytes.fill(0)
            decoded?.fill(0)
        }
    }

    private fun trimAsciiBounds(chars: CharArray): Pair<Int, Int> {
        var start = 0
        var end = chars.size
        while (start < end && chars[start].isWhitespace()) start++
        while (end > start && chars[end - 1].isWhitespace()) end--
        return start to end
    }

    private fun isBase64UrlChar(ch: Char): Boolean =
        ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '-' || ch == '_'
}
