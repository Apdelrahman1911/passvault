package com.passvault.core.sync.crypto

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.long
import okio.Buffer
import okio.ByteString.Companion.toByteString

/** Deterministic RFC 8949 subset used by sync: signed integers, UTF-8, arrays, text-keyed maps, bool and null. */
internal object SyncWire {
    private val json = Json { encodeDefaults = true }
    inline fun <reified T> encode(value: T) = pack(json.encodeToJsonElement(value))
    inline fun <reified T> decode(bytes: ByteArray): T = Json.decodeFromJsonElement(unpack(bytes))

    fun pack(value: JsonElement): ByteArray = Buffer().apply { writeElement(value) }.readByteArray()

    fun unpack(bytes: ByteArray): JsonElement {
        require(bytes.size <= 8 * 1024 * 1024)
        val source = Buffer().write(bytes)
        val result = source.readElement(0)
        require(source.exhausted() && pack(result).contentEquals(bytes)) { "Noncanonical sync frame" }
        return result
    }

    private fun Buffer.writeElement(value: JsonElement) {
        when (value) {
            JsonNull -> writeByte(246)
            is JsonArray -> { argument(4, value.size.toLong()); value.forEach { writeElement(it) } }
            is JsonObject -> {
                argument(5, value.size.toLong())
                val keys = value.keys.map { it to pack(JsonPrimitive(it)).toByteString() }.sortedBy { it.second }
                keys.forEach { (name, encoded) -> write(encoded); writeElement(value.getValue(name)) }
            }
            is JsonPrimitive -> writePrimitive(value)
        }
    }

    private fun Buffer.writePrimitive(value: JsonPrimitive) {
        when {
            value.isString -> {
                val bytes = value.content.encodeToByteArray(throwOnInvalidSequence = true)
                argument(3, bytes.size.toLong())
                write(bytes)
            }
            value.booleanOrNull != null -> writeByte(if (value.booleanOrNull == true) 245 else 244)
            value.long >= 0 -> argument(0, value.long)
            else -> argument(1, value.long.inv())
        }
    }

    private fun Buffer.argument(type: Int, n: Long) {
        val prefix = type shl 5
        when (n) {
            in 0..23 -> writeByte(prefix + n.toInt())
            in 24..255 -> writeByte(prefix + 24).writeByte(n.toInt())
            in 256..65535 -> writeByte(prefix + 25).writeShort(n.toInt())
            in 65536..0xffffffffL -> writeByte(prefix + 26).writeInt(n.toInt())
            else -> writeByte(prefix + 27).writeLong(n)
        }
    }

    private fun Buffer.readArgument(info: Int): Long = when (info) {
        in 0..23 -> info.toLong()
        24 -> readByte().toLong() and 255
        25 -> readShort().toLong() and 65535
        26 -> readInt().toLong() and 0xffffffffL
        27 -> readLong().also { require(it >= 0) }
        else -> error("Unsupported CBOR length")
    }

    private fun Buffer.readElement(depth: Int): JsonElement {
        require(depth <= 24)
        val byte = readByte().toInt() and 255
        val n = readArgument(byte and 31)
        return when (byte ushr 5) {
            0 -> JsonPrimitive(n)
            1 -> JsonPrimitive(n.inv())
            3 -> {
                require(n <= size)
                JsonPrimitive(readByteArray(n).decodeToString(throwOnInvalidSequence = true))
            }
            4 -> JsonArray(List(count(n)) { readElement(depth + 1) })
            5 -> readMap(count(n), depth)
            7 -> when (byte) {
                244 -> JsonPrimitive(false)
                245 -> JsonPrimitive(true)
                246 -> JsonNull
                else -> error("Unsupported CBOR simple value")
            }
            else -> error("Unsupported CBOR major type")
        }
    }

    private fun Buffer.readMap(count: Int, depth: Int): JsonObject {
        val values = mutableMapOf<String, JsonElement>()
        repeat(count) {
            val key = readElement(depth + 1) as? JsonPrimitive
            require(key != null && key.isString && key.content !in values)
            values[key.content] = readElement(depth + 1)
        }
        return JsonObject(values)
    }

    private fun Buffer.count(n: Long) = n.also { require(it <= minOf(65536L, size)) }.toInt()
}
