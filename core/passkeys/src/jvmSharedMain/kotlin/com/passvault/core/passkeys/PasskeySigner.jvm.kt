package com.passvault.core.passkeys

import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec


internal interface Ed25519Backend : SigningBackend {
    fun verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean
}

private val Algorithm.family get() = if (this == Algorithm.ES256) "EC" else "Ed25519"
private val Algorithm.signature get() = if (this == Algorithm.ES256) "SHA256withECDSA" else "Ed25519"

actual object PasskeySigner : SigningBackend {
    actual fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
    actual fun randomId(): ByteArray = ByteArray(32).also(SecureRandom()::nextBytes)

    private val supported by lazy {
        Algorithm.entries.filter { algorithm ->
            runCatching {
                val key = generate(algorithm)
                try {
                    validateSoftwareKey(key)
                } finally {
                    (key.privateKey as SigningKey.Software).pkcs8.fill(0)
                }
            }.getOrDefault(false)
        }
    }

    internal actual fun validateSoftwareKey(key: GeneratedKey): Boolean {
        val algorithm = key.publicKey.algorithm
        val message = randomId()
        val signature = sign(algorithm, key.privateKey, message)
        if (algorithm == Algorithm.Ed25519) {
            edFallback?.let { return it.verify(key.publicKey.x, message, signature) }
        }
        val spki = when (algorithm) {
            Algorithm.Ed25519 -> "302a300506032b6570032100".hexToByteArray() + key.publicKey.x
            Algorithm.ES256 -> "3059301306072a8648ce3d020106082a8648ce3d03010703420004".hexToByteArray() +
                key.publicKey.x + requireNotNull(key.publicKey.y)
        }
        val publicKey = KeyFactory.getInstance(algorithm.family).generatePublic(X509EncodedKeySpec(spki))
        return Signature.getInstance(algorithm.signature).run {
            initVerify(publicKey)
            update(message)
            verify(signature)
        }
    }

    override fun supports(algorithm: Algorithm) = algorithm in supported

    override fun generate(algorithm: Algorithm): GeneratedKey {
        if (algorithm == Algorithm.Ed25519) edFallback?.let { return it.generate(algorithm) }
        val generator = KeyPairGenerator.getInstance(algorithm.family)
        if (algorithm == Algorithm.ES256) generator.initialize(ECGenParameterSpec("secp256r1"))
        val pair = generator.generateKeyPair()
        val publicKey = when (algorithm) {
            Algorithm.ES256 -> (pair.public as ECPublicKey).w.run {
                CosePublicKey(algorithm, affineX.coordinate(), affineY.coordinate())
            }
            Algorithm.Ed25519 -> CosePublicKey(algorithm, pair.public.encoded.takeLast(32).toByteArray())
        }
        return GeneratedKey(publicKey, SigningKey.Software(pair.private.encoded))
    }

    override fun sign(algorithm: Algorithm, key: SigningKey, message: ByteArray): ByteArray {
        if (algorithm == Algorithm.Ed25519) edFallback?.let { return it.sign(algorithm, key, message) }
        require(key is SigningKey.Software)
        val privateKey = KeyFactory.getInstance(algorithm.family).generatePrivate(PKCS8EncodedKeySpec(key.pkcs8))
        return Signature.getInstance(algorithm.signature).run {
            initSign(privateKey)
            update(message)
            sign()
        }
    }

    private fun BigInteger.coordinate(): ByteArray = ByteArray(32).also { out ->
        val bytes = toByteArray()
        val count = minOf(32, bytes.size)
        bytes.copyInto(out, 32 - count, bytes.size - count)
    }
}
