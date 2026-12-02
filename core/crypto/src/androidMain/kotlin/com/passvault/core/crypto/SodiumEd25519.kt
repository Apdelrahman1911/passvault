@file:OptIn(ExperimentalUnsignedTypes::class)

package com.passvault.core.crypto

import com.ionspin.kotlin.crypto.LibsodiumInitializer
import com.ionspin.kotlin.crypto.signature.Signature
import kotlinx.coroutines.runBlocking

/** Android compatibility bridge for providers without JCA Ed25519. */
object SodiumEd25519 {
    private val ready by lazy { runBlocking { LibsodiumInitializer.initialize() } }

    fun publicKey(seed: ByteArray): ByteArray {
        require(seed.size == 32)
        ready
        val pair = Signature.seedKeypair(seed.asUByteArray())
        return try {
            pair.publicKey.asByteArray()
        } finally {
            pair.secretKey.fill(0u)
        }
    }

    fun verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean {
        require(publicKey.size == 32 && signature.size == 64)
        ready
        Signature.verifyDetached(signature.asUByteArray(), message.asUByteArray(), publicKey.asUByteArray())
        return true
    }

    fun sign(seed: ByteArray, message: ByteArray): ByteArray {
        require(seed.size == 32)
        ready
        val pair = Signature.seedKeypair(seed.asUByteArray())
        return try {
            Signature.detached(message.asUByteArray(), pair.secretKey).asByteArray()
        } finally {
            pair.secretKey.fill(0u)
        }
    }
}
