package com.passvault.core.passkeys

import android.os.Build
import com.passvault.core.crypto.SodiumEd25519

internal val edFallback: Ed25519Backend? get() = SodiumBackend.takeIf { Build.VERSION.SDK_INT < 33 }

private object SodiumBackend : Ed25519Backend {
    override fun verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean =
        SodiumEd25519.verify(publicKey, message, signature)

    // RFC 8410 OneAsymmetricKey header for a 32-byte Ed25519 seed.
    private val prefix = byteArrayOf(48, 46, 2, 1, 0, 48, 5, 6, 3, 43, 101, 112, 4, 34, 4, 32)
    override fun supports(algorithm: Algorithm) = algorithm == Algorithm.Ed25519

    override fun generate(algorithm: Algorithm): GeneratedKey {
        require(supports(algorithm))
        val seed = PasskeySigner.randomId()
        return try {
            GeneratedKey(CosePublicKey(algorithm, SodiumEd25519.publicKey(seed)), SigningKey.Software(prefix + seed))
        } finally {
            seed.fill(0)
        }
    }

    override fun sign(algorithm: Algorithm, key: SigningKey, message: ByteArray): ByteArray {
        require(supports(algorithm) && key is SigningKey.Software)
        require(key.pkcs8.size == prefix.size + 32 && prefix.indices.all { prefix[it] == key.pkcs8[it] })
        val seed = key.pkcs8.copyOfRange(prefix.size, key.pkcs8.size)
        return try {
            SodiumEd25519.sign(seed, message)
        } finally {
            seed.fill(0)
        }
    }
}
