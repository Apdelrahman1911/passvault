@file:OptIn(ExperimentalUnsignedTypes::class)

package com.passvault.core.crypto

import com.ionspin.kotlin.crypto.scalarmult.ScalarMultiplication
import com.ionspin.kotlin.crypto.util.LibsodiumRandom

/** Call after [SodiumRuntime.ensureInitialized]. Keys use the 32-byte RFC 7748 representation. */
object SodiumX25519 {
    fun generateSecret(): ByteArray = LibsodiumRandom.buf(32).asByteArray()

    fun publicKey(secret: ByteArray): ByteArray {
        require(secret.size == 32)
        return ScalarMultiplication.scalarMultiplicationBase(secret.asUByteArray()).asByteArray()
    }

    fun agree(secret: ByteArray, peer: ByteArray): ByteArray {
        require(secret.size == 32 && peer.size == 32)
        return ScalarMultiplication.scalarMultiplication(secret.asUByteArray(), peer.asUByteArray())
            .asByteArray().also { require(it.any { byte -> byte != 0.toByte() }) }
    }
}
