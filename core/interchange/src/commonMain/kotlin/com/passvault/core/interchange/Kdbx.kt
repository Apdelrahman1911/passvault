package com.passvault.core.interchange

import com.passvault.core.crypto.CryptoEngine
import com.passvault.core.interchange.model.ImportPlan
import kotlin.io.encoding.Base64
import okio.Buffer
import okio.ByteString.Companion.toByteString
import okio.GzipSource

private fun sha256(bytes: ByteArray) = bytes.toByteString().sha256().toByteArray()
private fun sha512(bytes: ByteArray) = bytes.toByteString().sha512().toByteArray()
private fun equalBytes(left: ByteArray, right: ByteArray): Boolean {
    if (left.size != right.size) return false
    var difference = 0
    for (i in left.indices) difference = difference or (left[i].toInt() xor right[i].toInt())
    return difference == 0
}

internal expect fun aesTransform(input: ByteArray, seed: ByteArray, rounds: Int)
internal expect fun decryptAes(key: ByteArray, iv: ByteArray, encrypted: ByteArray): ByteArray

private fun le64(value: Long) = buffer(ByteArray(8)).putLong(value).bytes

private fun Binary.fields(old: Boolean, attachments: MutableList<String>? = null): Map<Int, ByteArray> {
    val fields = mutableMapOf<Int, ByteArray>()
    while (true) {
        val id = get().toInt() and 255
        val value = take(if (old) u16() else int)
        if (id == 0) break
        if (id == 3 && attachments != null) {
            require(value.isNotEmpty() && (value[0].toInt() and 0xfe) == 0)
            attachments.add(Base64.encode(value, 1, value.size))
            value.fill(0)
        } else require(fields.put(id, value) == null)
    }
    return fields
}

private fun aesKdf(input: ByteArray, seed: ByteArray, rounds: Long): ByteArray {
    require(seed.size == 32 && rounds in 1..10_000_000)
    // KDBX AES-KDF transforms two independent 16-byte blocks for each round.
    aesTransform(input, seed, rounds.toInt())
    return sha256(input)
}

private val parameterTypes = mapOf(
    "\$UUID" to 0x42, "S" to 0x42, "R" to 5, "I" to 5, "M" to 5, "P" to 4, "V" to 4,
)

private fun kdfParameters(params: ByteArray): Map<String, ByteArray> {
    val b = buffer(params)
    require(b.u16() == 256)
    val fields = mutableMapOf<String, ByteArray>()
    while (true) {
        val type = b.get().toInt()
        if (type == 0) break
        val name = b.take(b.int).decodeToString(throwOnInvalidSequence = true)
        require(parameterTypes[name] == type)
        val value = b.take(b.int)
        if (type in 4..5) require(value.size == if (type == 4) 4 else 8)
        require(fields.put(name, value) == null)
    }
    require(!b.hasRemaining())
    return fields
}

private fun derive(input: ByteArray, params: ByteArray): ByteArray {
    val fields = kdfParameters(params)
    val seed = fields.getValue("S")
    return when (fields.getValue("\$UUID").toHexString()) {
        "c9d9f39a628a4460bf740d08c18a4fea" -> aesKdf(input, seed, buffer(fields.getValue("R")).long)
        "9e298b1956db4773b23dfc3ec6f0a1e6" -> {
            require(buffer(fields.getValue("V")).int == 19)
            argon2id(input, seed, buffer(fields.getValue("M")).long, buffer(fields.getValue("I")).long,
                buffer(fields.getValue("P")).int)
        }
        else -> error("Unsupported KDF")
    }
}

private fun verifyTag(base: ByteArray, index: Long, data: ByteArray, tag: ByteArray) {
    require(equalBytes(kdbxTag(base, index, data), tag))
}

private fun authenticatedBlocks(source: Binary, base: ByteArray): ByteArray {
    val output = Buffer()
    var index = 0L
    while (true) {
        val tag = source.take(32)
        val length = source.take(4)
        val data = source.take(buffer(length).int)
        verifyTag(base, index, le64(index) + length + data, tag)
        if (data.isEmpty()) break
        output.write(data)
        index++
    }
    require(!source.hasRemaining())
    return output.readByteArray()
}

private fun hashedBlocks(plain: ByteArray, start: ByteArray): ByteArray {
    val source = buffer(plain)
    require(equalBytes(source.take(32), start))
    val output = Buffer()
    var index = 0
    while (true) {
        require(source.int == index++)
        val hash = source.take(32)
        val data = source.take(source.int)
        if (data.isEmpty()) {
            require(hash.all { it == 0.toByte() })
            break
        }
        require(equalBytes(sha256(data), hash))
        output.write(data)
    }
    require(!source.hasRemaining())
    return output.readByteArray()
}

internal fun openKdbx(bytes: ByteArray, password: ByteArray): ImportPlan {
    val source = buffer(bytes)
    require(source.take(8).toHexString() == "03d9a29a67fb4bb5")
    val version = source.int
    val major = version ushr 16
    require(major == 3 || major == 4)
    val old = major == 3
    val fields = source.fields(old)
    require(source.offset <= 65536 && fields.getValue(4).size == 32)
    val header = bytes.copyOf(source.offset)
    val hash = sha256(header)
    if (!old) require(equalBytes(source.take(32), hash))
    val firstHash = sha256(password)
    val input = try {
        sha256(firstHash)
    } finally {
        firstHash.fill(0)
    }
    var key: ByteArray? = null
    var material: ByteArray? = null
    var cipherKey: ByteArray? = null
    var plain: ByteArray? = null
    var payload: ByteArray? = null
    return try {
        val derived = if (old) aesKdf(input, fields.getValue(5), buffer(fields.getValue(6)).long)
            else derive(input, fields.getValue(11))
        key = derived
        val combined = fields.getValue(4) + derived
        material = combined
        val encrypted = if (old) source.take(source.remaining()) else {
            val baseInput = combined + 1.toByte()
            val base = try {
                sha512(baseInput)
            } finally {
                baseInput.fill(0)
            }
            try {
                verifyTag(base, -1, header, source.take(32))
                authenticatedBlocks(source, base)
            } finally {
                base.fill(0)
            }
        }
        val payloadKey = sha256(combined)
        cipherKey = payloadKey
        val decrypted = decryptPayload(fields, payloadKey, encrypted)
        plain = decrypted
        val innerPayload = if (old) hashedBlocks(decrypted, fields.getValue(9)) else decrypted
        payload = innerPayload
        readInner(innerPayload, fields, old, hash)
    } finally {
        input.fill(0)
        key?.fill(0)
        material?.fill(0)
        cipherKey?.fill(0)
        plain?.fill(0)
        payload?.fill(0)
    }
}

private fun readInner(payload: ByteArray, fields: Map<Int, ByteArray>, old: Boolean, hash: ByteArray): ImportPlan {
    val limit = minOf(MAX_BYTES.toLong(), payload.size * 200L + 1048576).toInt()
    val unpacked = when (buffer(fields.getValue(3)).int) {
        0 -> payload
        1 -> GzipSource(Buffer().write(payload)).bounded(limit)
        else -> error("Unsupported compression")
    }
    var cipher: StreamCipher? = null
    return try {
        val reader = buffer(unpacked)
        val attachments = mutableListOf<String>()
        val inner = if (old) fields else reader.fields(false, attachments)
        val id = buffer(inner.getValue(if (old) 10 else 1)).int
        val (createdCipher, stream) = createProtectedStream(id, inner, old)
        cipher = createdCipher
        val xmlBytes = reader.take(reader.remaining())
        val xml = try {
            xmlBytes.decodeToString(throwOnInvalidSequence = true)
        } finally {
            xmlBytes.fill(0)
        }
        keepassXml(xml, hash, stream, attachments)
    } finally {
        cipher?.clear()
        if (unpacked !== payload) unpacked.fill(0)
    }
}

private fun createProtectedStream(
    id: Int,
    inner: Map<Int, ByteArray>,
    old: Boolean,
): Pair<StreamCipher?, (ByteArray) -> ByteArray> = when (id) {
    0 -> null to { raw -> raw }
    2 -> {
        val seed = inner.getValue(if (old) 8 else 2)
        val key = sha256(seed)
        try {
            val streamCipher = StreamCipher(key, "e830094b97205d2a".hexToByteArray(), true)
            streamCipher to streamCipher::apply
        } finally {
            key.fill(0)
        }
    }
    3 -> {
        val seed = inner.getValue(if (old) 8 else 2)
        val digest = sha512(seed)
        try {
            val streamCipher = StreamCipher(digest.copyOf(32), digest.copyOfRange(32, 44), false)
            streamCipher to streamCipher::apply
        } finally {
            digest.fill(0)
        }
    }
    else -> error("Unsupported protected stream")
}

private fun decryptPayload(fields: Map<Int, ByteArray>, key: ByteArray, encrypted: ByteArray): ByteArray =
    when (fields.getValue(2).toHexString()) {
        "31c1f2e6bf714350be5805216afc5aff" -> decryptAes(key, fields.getValue(7), encrypted)
        "d6038a2b8b6f4cb5a524339a31dbb59a" -> {
            val cipher = StreamCipher(key, fields.getValue(7), false)
            try {
                cipher.apply(encrypted)
            } finally {
                cipher.clear()
            }
        }
        else -> error("Unsupported outer cipher")
    }


/** KDBX 4.0, ChaCha20, AES-KDF, uncompressed outer payload and a ChaCha20 protected-stream header. */
internal suspend fun sealKdbx(xml: ByteArray, password: ByteArray, crypto: CryptoEngine):
    ByteArray {
    require(password.isNotEmpty() && xml.size < MAX_BYTES - 1024)
    val seed = crypto.generateRandom(32).getOrThrow()
    val transform = crypto.generateRandom(32).getOrThrow()
    val nonce = crypto.generateRandom(12).getOrThrow()
    val innerSeed = crypto.generateRandom(64).getOrThrow()
    val rounds = 600_000L
    val parameters = Buffer().writeShortLe(256)
        .parameter(0x42, "\$UUID", "c9d9f39a628a4460bf740d08c18a4fea".hexToByteArray())
        .parameter(0x42, "S", transform).parameter(5, "R", le64(rounds)).writeByte(0).readByteArray()
    val header = Buffer().write("03d9a29a67fb4bb5".hexToByteArray()).writeIntLe(0x40000)
        .headerField(2, "d6038a2b8b6f4cb5a524339a31dbb59a".hexToByteArray())
        .headerField(3, le32(0)).headerField(4, seed).headerField(7, nonce).headerField(11, parameters)
        .headerField(0, byteArrayOf(13, 10, 13, 10)).readByteArray()
    val input = sha256(sha256(password))
    val transformed = aesKdf(input, transform, rounds)
    val material = seed + transformed
    val key = sha256(material)
    val hmacBase = sha512(material + 1.toByte())
    val inner = Buffer().headerField(1, le32(3)).headerField(2, innerSeed).headerField(0, byteArrayOf())
        .write(xml).readByteArray()
    return try {
        val cipher = StreamCipher(key, nonce, false)
        val encrypted = try {
            cipher.apply(inner)
        } finally {
            cipher.clear()
        }
        Buffer().write(header).write(sha256(header)).write(kdbxTag(hmacBase, -1, header))
            .block(hmacBase, 0, encrypted).block(hmacBase, 1, byteArrayOf()).readByteArray()
    } finally {
        listOf(input, transformed, material, key, hmacBase, inner, innerSeed).forEach(crypto::secureWipe)
    }
}

private fun le32(value: Int) = Buffer().writeIntLe(value).readByteArray()

private fun Buffer.headerField(id: Int, data: ByteArray) = writeByte(id).writeIntLe(data.size).write(data)

private fun Buffer.parameter(type: Int, name: String, data: ByteArray) =
    writeByte(type).writeIntLe(name.length).writeUtf8(name).writeIntLe(data.size).write(data)

private fun kdbxTag(base: ByteArray, index: Long, data: ByteArray): ByteArray {
    val key = sha512(le64(index) + base)
    return try {
        data.toByteString().hmacSha256(key.toByteString()).toByteArray()
    } finally {
        key.fill(0)
    }
}

private fun Buffer.block(key: ByteArray, index: Long, data: ByteArray): Buffer {
    val length = le32(data.size)
    return write(kdbxTag(key, index, le64(index) + length + data)).write(length).write(data)
}
