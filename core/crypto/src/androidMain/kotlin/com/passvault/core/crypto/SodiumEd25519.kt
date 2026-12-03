package com.passvault.core.crypto

import kotlinx.coroutines.runBlocking

/** Android compatibility bridge for providers without JCA Ed25519. */
object SodiumEd25519 {
    private val ready by lazy { runBlocking { SodiumRuntime.ensureInitialized() } }

    fun publicKey(seed: ByteArray): ByteArray {
        require(seed.size == 32)
        ready
        return InitializedEd25519.publicKey(seed)
    }

    fun verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean {
        if (publicKey.size != 32 || signature.size != 64) return false
        ready
        return InitializedEd25519.verify(publicKey, message, signature)
    }

    fun sign(seed: ByteArray, message: ByteArray): ByteArray {
        require(seed.size == 32)
        ready
        return InitializedEd25519.sign(seed, message)
    }
}
