package com.passvault.core.interchange

private val rows = List(8) { row -> IntArray(16) { row*16 + it } }
private val columns = List(8) { col -> IntArray(16) { (it/2)*16 + 2*col + it%2 } }
private val permutation = rows + columns

private fun add(a: Long, b: Long) = a + b + 2 * (a and 0xffffffffL) * (b and 0xffffffffL)

private fun mix(x: LongArray, a: Int, b: Int, c: Int, d: Int) {
    x[a] = add(x[a], x[b])
    x[d] = (x[d] xor x[a]).rotateRight(32)
    x[c] = add(x[c], x[d])
    x[b] = (x[b] xor x[c]).rotateRight(24)
    x[a] = add(x[a], x[b])
    x[d] = (x[d] xor x[a]).rotateRight(16)
    x[c] = add(x[c], x[d])
    x[b] = (x[b] xor x[c]).rotateRight(63)
}

private fun compress(left: LongArray, right: LongArray, output: LongArray, xor: Boolean, work: LongArray) {
    for (i in work.indices) work[i] = left[i] xor right[i]
    for (idx in permutation) {
        for (i in 0..3) mix(work, idx[i], idx[i+4], idx[i+8], idx[i+12])
        for (i in 0..3) mix(work, idx[i], idx[4+(i+1)%4], idx[8+(i+2)%4], idx[12+(i+3)%4])
    }
    for (i in work.indices) output[i] = work[i] xor left[i] xor right[i] xor (if (xor) output[i] else 0L)
}

private class ArgonMemory(val lanes: Int, val segment: Int, val passes: Int) {
    val laneSize = segment * 4
    val blocks = Array(lanes * laneSize) { LongArray(128) }
    val work = LongArray(128)

    fun fill(pass: Int, slice: Int, lane: Int) {
        val independent = pass == 0 && slice < 2
        val address = LongArray(128)
        val zero = LongArray(128)
        val input = longArrayOf(pass.toLong(), lane.toLong(), slice.toLong(), blocks.size.toLong(),
            passes.toLong(), 2, 0).copyOf(128)
        val start = if (pass == 0 && slice == 0) 2 else 0
        for (i in start until segment) {
            val position = slice * segment + i
            val previous = blocks[lane*laneSize + (position + laneSize - 1)%laneSize]
            if (independent && (i == start || i%128 == 0)) {
                input[6]++
                compress(zero, input, address, false, work)
                compress(zero, address, address, false, work)
            }
            val random = if (independent) address[i%128] else previous[0]
            val target = if (pass == 0 && slice == 0) lane else ((random ushr 32)%lanes).toInt()
            val relative = referenceIndex(pass, slice, target == lane, i, random)
            val first = if (pass == 0) 0 else (slice+1)*segment
            val reference = blocks[target*laneSize + (first+relative)%laneSize]
            compress(previous, reference, blocks[lane*laneSize+position], pass != 0, work)
        }
    }

    private fun referenceIndex(pass: Int, slice: Int, sameLane: Boolean, i: Int, random: Long): Int {
        val before = if (pass == 0) slice*segment else laneSize-segment
        val area = before + when {
            sameLane -> i-1
            i == 0 -> -1
            else -> 0
        }
        val j = random and 0xffffffffL
        return area - 1 - ((area * ((j*j) ushr 32)) ushr 32).toInt()
    }
}

internal fun argon2id(input: ByteArray, salt: ByteArray, bytes: Long, iterations: Long, lanes: Int): ByteArray {
    require(lanes in 1..16 && bytes in 8192L*lanes..134217728L && bytes%1024 == 0L)
    require(iterations in 1..16 && salt.size in 8..1024 && bytes * iterations <= 536870912L)
    val kib = (bytes/1024).toInt()
    val parameters = buffer(ByteArray(40 + input.size + salt.size))
    listOf(lanes, 32, kib, iterations.toInt(), 19, 2, input.size).forEach(parameters::putInt)
    parameters.put(input).putInt(salt.size).put(salt).putInt(0).putInt(0)
    val h = blake2b(parameters.bytes, 64)
    val memory = ArgonMemory(lanes, kib/(4*lanes), iterations.toInt())
    try {
        for (lane in 0 until lanes) {
            repeat(2) { i ->
                val suffix = buffer(ByteArray(8)).putInt(i).putInt(lane).bytes
                val initial = buffer(variableHash(h+suffix, 1024))
                repeat(128) { j -> memory.blocks[lane*memory.laneSize+i][j] = initial.long }
            }
        }
        repeat(iterations.toInt()) { pass ->
            repeat(4) { slice -> repeat(lanes) { lane -> memory.fill(pass, slice, lane) } }
        }
        val result = buffer(ByteArray(1024))
        repeat(128) { i ->
            var word = 0L
            repeat(lanes) { lane -> word = word xor memory.blocks[(lane+1)*memory.laneSize-1][i] }
            result.putLong(word)
        }
        return variableHash(result.bytes, 32)
    } finally {
        memory.blocks.forEach { it.fill(0) }
        memory.work.fill(0)
        parameters.bytes.fill(0)
        h.fill(0)
    }
}
