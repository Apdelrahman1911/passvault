package com.passvault.core.interchange

private val iv = listOf(
    "6a09e667f3bcc908", "bb67ae8584caa73b", "3c6ef372fe94f82b", "a54ff53a5f1d36f1",
    "510e527fade682d1", "9b05688c2b3e6c1f", "1f83d9abfb41bd6b", "5be0cd19137e2179",
).map { it.toULong(16).toLong() }.toLongArray()

private val sigma = listOf(
    "0123456789abcdef", "ea489fd61c02b753", "b8c052fdae367194", "7931dcbe265a40f8",
    "905724afe1bc683d", "2c6a0b834d75fe19", "c51fed4a0763928b", "db7ec13950f4862a",
    "6fe9b308c2d714a5", "a2847615fb9e3cd0",
).map { row -> row.map { it.digitToInt(16) } }

internal fun blake2b(input: ByteArray, length: Int): ByteArray {
    val h = iv.copyOf()
    h[0] = h[0] xor (0x01010000L + length)
    var position = 0
    do {
        val n = minOf(128, input.size - position)
        val message = buffer(input.copyOfRange(position, position+n).copyOf(128))
        val words = LongArray(16) { message.long }
        val v = h + iv
        position += n
        v[12] = v[12] xor position.toLong()
        if (position == input.size) v[14] = v[14].inv()
        repeat(12) { round ->
            val order = sigma[round % 10]
            fun mix(a: Int, b: Int, c: Int, d: Int, i: Int) {
                v[a] += v[b] + words[order[i]]
                v[d] = (v[d] xor v[a]).rotateRight(32)
                v[c] += v[d]
                v[b] = (v[b] xor v[c]).rotateRight(24)
                v[a] += v[b] + words[order[i+1]]
                v[d] = (v[d] xor v[a]).rotateRight(16)
                v[c] += v[d]
                v[b] = (v[b] xor v[c]).rotateRight(63)
            }
            for (i in 0..3) mix(i, i+4, i+8, i+12, i*2)
            for (i in 0..3) mix(i, 4+(i+1)%4, 8+(i+2)%4, 12+(i+3)%4, 8+i*2)
        }
        for (i in h.indices) h[i] = h[i] xor v[i] xor v[i+8]
    } while (position < input.size)
    val output = buffer(ByteArray(64))
    h.forEach(output::putLong)
    return output.bytes.copyOf(length)
}

internal fun variableHash(input: ByteArray, length: Int): ByteArray {
    val prefixed = buffer(ByteArray(4)).putInt(length).bytes + input
    if (length <= 64) return blake2b(prefixed, length)
    val result = ByteArray(length)
    var hash = blake2b(prefixed, 64)
    var offset = 0
    while (length-offset > 64) {
        hash.copyInto(result, offset, 0, 32)
        offset += 32
        if (length-offset > 64) hash = blake2b(hash, 64)
    }
    blake2b(hash, length-offset).copyInto(result, offset)
    return result
}
