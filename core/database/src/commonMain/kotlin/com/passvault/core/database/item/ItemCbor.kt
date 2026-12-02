package com.passvault.core.database.item

import com.passvault.core.domain.model.SensitiveText

/** Definite-length canonical CBOR subset used by the version-one item format. */
internal const val MAX_ITEM_BYTES = 1024 * 1024

internal class ItemWriter {
    private var data = ByteArray(128)
    private var position = 0

    private fun reserve(count: Int) {
        require(count in 0..MAX_ITEM_BYTES - position)
        if (position + count > data.size) {
            val old = data
            data = old.copyOf(maxOf(position + count, old.size * 2).coerceAtMost(MAX_ITEM_BYTES))
            old.fill(0)
        }
    }

    private fun byte(value: Int) {
        reserve(1)
        data[position++] = value.toByte()
    }

    private fun head(kind: Int, number: Long) {
        require(number >= 0)
        val bytes = when (number) {
            in 0..23 -> 0
            in 24..255 -> 1
            in 256..65535 -> 2
            in 65536..0xffffffffL -> 4
            else -> 8
        }
        val argument = when (bytes) {
            0 -> number.toInt()
            1 -> 24
            2 -> 25
            4 -> 26
            else -> 27
        }
        byte(kind * 32 + argument)
        for (i in bytes - 1 downTo 0) byte((number ushr (i * 8)).toInt())
    }

    fun integer(value: Long) = if (value >= 0) head(0, value) else head(1, value.inv())
    fun array(size: Int) = head(4, size.toLong())
    fun bool(value: Boolean) = byte(if (value) 0xf5 else 0xf4)
    fun nil() = byte(0xf6)
    fun text(value: String) = utf8(value.encodeToByteArray(throwOnInvalidSequence = true))
    fun secret(value: SensitiveText) = utf8(value.toUtf8ByteArray())

    private fun utf8(bytes: ByteArray) {
        try {
            head(3, bytes.size.toLong())
            reserve(bytes.size)
            bytes.copyInto(data, position)
            position += bytes.size
        } finally {
            bytes.fill(0)
        }
    }

    fun <T> optional(value: T?, write: (T) -> Unit) {
        if (value == null) nil() else write(value)
    }

    fun <T> list(values: List<T>, write: (T) -> Unit) {
        array(values.size)
        values.forEach(write)
    }

    fun finish(): ByteArray = data.copyOf(position)
    fun clear() = data.fill(0)
}

internal inline fun encodeItemCbor(block: ItemWriter.() -> Unit): ByteArray {
    val writer = ItemWriter()
    return try {
        writer.block()
        writer.finish()
    } finally {
        writer.clear()
    }
}

internal class ItemReader(private val data: ByteArray) {
    private var position = 0
    private val ownedSecrets = mutableListOf<SensitiveText>()

    init {
        require(data.size <= MAX_ITEM_BYTES)
    }

    private fun byte(): Int {
        require(position < data.size)
        return data[position++].toInt() and 255
    }

    private fun head(kind: Int): Long {
        val initial = byte()
        require(initial ushr 5 == kind)
        val argument = initial and 31
        if (argument < 24) return argument.toLong()
        require(argument <= 27)
        val count = 1 shl (argument - 24)
        var number = 0L
        repeat(count) { number = (number shl 8) or byte().toLong() }
        val minimum = when (count) {
            1 -> 24L
            2 -> 256L
            4 -> 65536L
            else -> 0x100000000L
        }
        require(number >= minimum)
        return number
    }

    fun integer(): Long = if (peek() ushr 5 == 0) head(0) else head(1).inv()
    fun int(): Int = integer().also { require(it in Int.MIN_VALUE..Int.MAX_VALUE) }.toInt()
    fun arraySize(): Int = head(4).also { require(it <= MAX_ITEM_BYTES) }.toInt()
    fun array(size: Int) = require(arraySize() == size)
    fun bool(): Boolean = byte().let { require(it in 0xf4..0xf5); it == 0xf5 }

    private fun peek(): Int {
        require(position < data.size)
        return data[position].toInt() and 255
    }

    private fun textBytes(): ByteArray {
        val length = head(3)
        require(length <= data.size - position)
        return data.copyOfRange(position, position + length.toInt()).also { position += it.size }
    }

    fun text(): String = textBytes().let {
        try {
            it.decodeToString(throwOnInvalidSequence = true)
        } finally {
            it.fill(0)
        }
    }

    fun secret(): SensitiveText = textBytes().let {
        try { SensitiveText.from(it).also(ownedSecrets::add) } finally { it.fill(0) }
    }

    fun <T> optional(read: () -> T): T? {
        if (peek() != 0xf6) return read()
        byte()
        return null
    }

    fun <T> list(read: () -> T): List<T> {
        val count = head(4)
        require(count <= data.size - position)
        return List(count.toInt()) { read() }
    }

    fun finish() {
        require(position == data.size)
        ownedSecrets.clear()
    }

    fun clearOnFailure() = ownedSecrets.forEach(SensitiveText::clear)
}
