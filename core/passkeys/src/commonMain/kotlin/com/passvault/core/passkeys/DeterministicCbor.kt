package com.passvault.core.passkeys

/** RFC 8949 core deterministic order compares the complete encoded key as unsigned bytes. */
sealed interface Cbor {
    data class Integer(val argument: ULong, val negative: Boolean = false) : Cbor {
        constructor(value: Int) : this((if (value < 0) value.inv() else value).toULong(), value < 0)
    }
    class Bytes(val value: ByteArray) : Cbor
    data class Text(val value: String) : Cbor
    data class Array(val items: List<Cbor>) : Cbor
    data class Map(val entries: List<Pair<Cbor, Cbor>>) : Cbor
}

object DeterministicCbor {
    private const val MAX_SIZE = 65536
    private const val MAX_DEPTH = 16

    private fun compare(a: ByteArray, b: ByteArray): Int {
        for (i in 0 until minOf(a.size, b.size)) {
            val diff = a[i].toUByte().compareTo(b[i].toUByte())
            if (diff != 0) return diff
        }
        return a.size.compareTo(b.size)
    }

    fun encode(value: Cbor): ByteArray = buildList { write(value, 0) }.toByteArray()

    private fun MutableList<Byte>.head(major: Int, arg: ULong) {
        val width = when {
            arg < 24u -> 0
            arg <= 255u -> 1
            arg <= 65535u -> 2
            arg <= UInt.MAX_VALUE.toULong() -> 4
            else -> 8
        }
        val additional = if (width == 0) arg.toInt() else 24 + width.countTrailingZeroBits()
        add(((major shl 5) or additional).toByte())
        for (i in width - 1 downTo 0) add((arg shr (8 * i)).toByte())
    }

    private fun MutableList<Byte>.write(value: Cbor, depth: Int) {
        require(depth <= MAX_DEPTH && size < MAX_SIZE)
        when (value) {
            is Cbor.Integer -> head(if (value.negative) 1 else 0, value.argument)
            is Cbor.Bytes -> blob(2, value.value)
            is Cbor.Text -> blob(3, value.value.encodeToByteArray(throwOnInvalidSequence = true))
            is Cbor.Array -> {
                head(4, value.items.size.toULong())
                value.items.forEach { write(it, depth + 1) }
            }
            is Cbor.Map -> {
                val entries = value.entries.map { (key, item) ->
                    buildList { write(key, depth + 1) }.toByteArray() to item
                }.sortedWith { a, b -> compare(a.first, b.first) }
                head(5, entries.size.toULong())
                entries.forEachIndexed { index, (key, item) ->
                    require(index == 0 || compare(entries[index - 1].first, key) < 0)
                    addAll(key.toList())
                    write(item, depth + 1)
                }
            }
        }
        require(size <= MAX_SIZE)
    }

    private fun MutableList<Byte>.blob(type: Int, bytes: ByteArray) {
        require(bytes.size <= MAX_SIZE)
        head(type, bytes.size.toULong())
        addAll(bytes.toList())
    }

    fun decode(bytes: ByteArray): Cbor {
        require(bytes.size in 1..MAX_SIZE)
        val reader = Reader(bytes)
        val value = reader.read(0)
        require(reader.pos == bytes.size)
        return value
    }

    private class Reader(val bytes: ByteArray) {
        var pos = 0
        fun next(): Int {
            require(pos < bytes.size)
            return bytes[pos++].toInt() and 255
        }

        fun read(depth: Int): Cbor {
            require(depth <= MAX_DEPTH)
            val tag = next()
            val type = tag shr 5
            val arg = argument(tag and 31)
            if (type < 2) return Cbor.Integer(arg, type == 1)
            require(arg <= (bytes.size - pos).toULong())
            val size = arg.toInt()
            return when (type) {
                2, 3 -> {
                    val data = bytes.copyOfRange(pos, pos + size)
                    pos += size
                    if (type == 2) Cbor.Bytes(data) else Cbor.Text(data.decodeToString(throwOnInvalidSequence = true))
                }
                4 -> Cbor.Array(List(size) { read(depth + 1) })
                5 -> {
                    var previous = byteArrayOf()
                    Cbor.Map(List(size) {
                        val start = pos
                        val key = read(depth + 1)
                        val encoded = bytes.copyOfRange(start, pos)
                        require(compare(previous, encoded) < 0)
                        previous = encoded
                        key to read(depth + 1)
                    })
                }
                else -> throw IllegalArgumentException("Unsupported CBOR type")
            }
        }

        private fun argument(ai: Int): ULong {
            if (ai < 24) return ai.toULong()
            require(ai in 24..27)
            val width = 1 shl (ai - 24)
            var arg = 0uL
            repeat(width) { arg = (arg shl 8) or next().toULong() }
            require(arg >= if (width == 1) 24uL else 1uL shl (width * 4))
            return arg
        }
    }
}
