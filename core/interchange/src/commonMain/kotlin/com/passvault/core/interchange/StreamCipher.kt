package com.passvault.core.interchange

/** KeePass uses a single continuous stream across protected XML values in document order. */
internal class StreamCipher(key: ByteArray, nonce: ByteArray, private val salsa: Boolean) {
    private val state = IntArray(16)
    private var block = ByteArray(0)
    private var offset = 0

    init {
        require(key.size == 32 && nonce.size == if (salsa) 8 else 12)
        val constants = buffer("expand 32-byte k".encodeToByteArray())
        val keys = buffer(key)
        val iv = buffer(nonce)
        if (salsa) {
            for (i in 0..3) state[i * 5] = constants.int
            for (i in 1..4) state[i] = keys.int
            for (i in 11..14) state[i] = keys.int
            state[6] = iv.int
            state[7] = iv.int
        } else {
            for (i in 0..3) state[i] = constants.int
            for (i in 4..11) state[i] = keys.int
            for (i in 13..15) state[i] = iv.int
        }
    }

    fun apply(bytes: ByteArray): ByteArray = ByteArray(bytes.size) {
        if (offset == block.size) refill()
        (bytes[it].toInt() xor block[offset++].toInt()).toByte()
    }

    fun clear() {
        state.fill(0)
        block.fill(0)
        offset = 0
    }

    private fun refill() {
        val x = state.copyOf()
        repeat(10) {
            for (i in 0..3) {
                if (salsa) salsaRound(x, 5*i, (5*i+4)%16, (5*i+8)%16, (5*i+12)%16)
                else chachaRound(x, i, i+4, i+8, i+12)
            }
            for (i in 0..3) {
                if (salsa) salsaRound(x, 5*i, 4*i+(i+1)%4, 4*i+(i+2)%4, 4*i+(i+3)%4)
                else chachaRound(x, i, 4+(i+1)%4, 8+(i+2)%4, 12+(i+3)%4)
            }
        }
        val output = buffer(ByteArray(64))
        x.indices.forEach { output.putInt(x[it] + state[it]) }
        block = output.bytes
        offset = 0
        if (salsa) state[8]++ else state[12]++
    }

    private fun salsaRound(x: IntArray, a: Int, b: Int, c: Int, d: Int) {
        x[b] = x[b] xor (x[a] + x[d]).rotateLeft(7)
        x[c] = x[c] xor (x[b] + x[a]).rotateLeft(9)
        x[d] = x[d] xor (x[c] + x[b]).rotateLeft(13)
        x[a] = x[a] xor (x[d] + x[c]).rotateLeft(18)
    }

    private fun chachaRound(x: IntArray, a: Int, b: Int, c: Int, d: Int) {
        x[a] += x[b]
        x[d] = (x[d] xor x[a]).rotateLeft(16)
        x[c] += x[d]
        x[b] = (x[b] xor x[c]).rotateLeft(12)
        x[a] += x[b]
        x[d] = (x[d] xor x[a]).rotateLeft(8)
        x[c] += x[d]
        x[b] = (x[b] xor x[c]).rotateLeft(7)
    }
}
