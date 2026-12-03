package com.passvault.core.interchange

import okio.Buffer
import okio.Source
import okio.buffer
import okio.use

/** Checked little-endian cursor for KDBX and ZIP framing. */
internal class Binary(val bytes: ByteArray) {
    var offset = 0
        private set


    fun position(next: Int) { require(next in 0..bytes.size); offset = next }
    fun remaining() = bytes.size - offset
    fun hasRemaining() = offset < bytes.size
    fun take(size: Int): ByteArray {
        require(size in 0..remaining())
        return bytes.copyOfRange(offset, offset + size).also { offset += size }
    }
    fun get(): Byte { require(hasRemaining()); return bytes[offset++] }
    fun getShort(at: Int): Short {
        require(at in 0..bytes.size - 2)
        return ((bytes[at].toInt() and 255) or (bytes[at+1].toInt() shl 8)).toShort()
    }
    fun getInt(at: Int): Int {
        require(at in 0..bytes.size - 4)
        return (getShort(at).toInt() and 65535) or (getShort(at+2).toInt() shl 16)
    }
    fun u16() = short.toInt() and 65535
    val short: Short get() = getShort(offset).also { offset += 2 }
    val int: Int get() = getInt(offset).also { offset += 4 }
    val long: Long get() = (int.toLong() and 0xffffffffL) or (int.toLong() shl 32)

    fun putInt(value: Int): Binary {
        require(remaining() >= 4)
        repeat(4) { bytes[offset++] = (value ushr (it * 8)).toByte() }
        return this
    }
    fun putLong(value: Long) = putInt(value.toInt()).putInt((value ushr 32).toInt())
    fun put(value: ByteArray): Binary {
        require(remaining() >= value.size)
        value.copyInto(bytes, offset)
        offset += value.size
        return this
    }

}

internal fun buffer(bytes: ByteArray) = Binary(bytes)

internal fun Source.bounded(limit: Int): ByteArray = buffer().use { source ->
    val output = Buffer()
    while (true) {
        val n = source.read(output, minOf(8192L, limit + 1L - output.size))
        if (n == -1L) break
        require(n > 0 && output.size <= limit)
    }
    output.readByteArray()
}
