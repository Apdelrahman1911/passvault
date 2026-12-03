package com.passvault.core.crypto

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SodiumEd25519Test {
    @Test
    fun `android bridge rejects malformed and unauthentic signatures`() {
        val seed = ByteArray(32)
        val message = byteArrayOf(1)
        try {
            val publicKey = SodiumEd25519.publicKey(seed)
            val signature = SodiumEd25519.sign(seed, message)
            assertTrue(SodiumEd25519.verify(publicKey, message, signature))
            assertFalse(SodiumEd25519.verify(publicKey, byteArrayOf(2), signature))
            assertFalse(SodiumEd25519.verify(publicKey, message, signature.copyOf(63)))
            assertFalse(SodiumEd25519.verify(ByteArray(32), message, signature))
        } finally {
            seed.fill(0)
        }
    }
}
