package com.passvault.core.interchange

import com.passvault.core.interchange.model.ImportPlan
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

private fun Binary.fields(old: Boolean): Map<Int, ByteArray> {
    val fields = mutableMapOf<Int, ByteArray>()
    while (true) {
        val id = get().toInt() and 255
        val value = take(if (old) u16() else int)
        if (id == 0) break
        require(fields.put(id, value) == null)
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
    val key = sha512(le64(index) + base).toByteString()
    require(equalBytes(data.toByteString().hmacSha256(key).toByteArray(), tag))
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
    require(version == 0x30001 || version == 0x40000)
    val old = version == 0x30001
    val fields = source.fields(old)
    require(source.offset <= 65536 && fields.getValue(4).size == 32)
    val header = bytes.copyOf(source.offset)
    val hash = sha256(header)
    if (!old) require(equalBytes(source.take(32), hash))
    val input = sha256(sha256(password))
    val key = if (old) aesKdf(input, fields.getValue(5), buffer(fields.getValue(6)).long)
        else derive(input, fields.getValue(11))
    val material = fields.getValue(4) + key
    val encrypted = if (old) source.take(source.remaining()) else {
        val base = sha512(material + 1.toByte())
        verifyTag(base, -1, header, source.take(32))
        authenticatedBlocks(source, base)
    }
    val plain = decryptPayload(fields, sha256(material), encrypted)
    val payload = if (old) hashedBlocks(plain, fields.getValue(9)) else plain
    return readInner(payload, fields, old, hash)
}

private fun readInner(payload: ByteArray, fields: Map<Int, ByteArray>, old: Boolean, hash: ByteArray): ImportPlan {
    val limit = minOf(MAX_BYTES.toLong(), payload.size * 200L + 1048576).toInt()
    val unpacked = when (buffer(fields.getValue(3)).int) {
        0 -> payload
        1 -> GzipSource(Buffer().write(payload)).bounded(limit)
        else -> error("Unsupported compression")
    }
    val reader = buffer(unpacked)
    val inner = if (old) fields else reader.fields(false)
    val id = buffer(inner.getValue(if (old) 10 else 1)).int
    val seed = inner.getValue(if (old) 8 else 2)
    val stream = when (id) {
        2 -> StreamCipher(sha256(seed), "e830094b97205d2a".hexToByteArray(), true)
        3 -> sha512(seed).let { StreamCipher(it.copyOf(32), it.copyOfRange(32, 44), false) }
        else -> error("Unsupported protected stream")
    }
    val xml = reader.take(reader.remaining()).decodeToString(throwOnInvalidSequence = true)
    return keepassXml(xml, hash, stream::apply)
}

private fun decryptPayload(fields: Map<Int, ByteArray>, key: ByteArray, encrypted: ByteArray): ByteArray =
    when (fields.getValue(2).toHexString()) {
        "31c1f2e6bf714350be5805216afc5aff" -> decryptAes(key, fields.getValue(7), encrypted)
        "d6038a2b8b6f4cb5a524339a31dbb59a" -> StreamCipher(key, fields.getValue(7), false).apply(encrypted)
        else -> error("Unsupported outer cipher")
    }

