package com.passvault.desktop.provider

import java.io.Closeable
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.interfaces.XECPublicKey
import java.security.spec.NamedParameterSpec
import java.security.spec.XECPublicKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Responder for the extension's three empty-payload Noise XX messages and mutual seed approval. */
internal class NoiseResponder(
    private val identity: KeyPair,
    family: String,
    extensionId: String,
    private val pinnedPeer: String?,
    private val ephemeral: KeyPair = KeyPairGenerator.getInstance("X25519").generateKeyPair(),
) : Closeable {
    private val empty = ByteArray(0)
    private var chain = "Noise_XX_25519_ChaChaPoly_SHA256".encodeToByteArray().copyOf(32)
    private var hash = chain.copyOf()
    private var key = ByteArray(0)
    private var nonce = 0L
    private var stage = 0
    private var seed = ByteArray(0)
    private var incomingKey = ByteArray(0)

    init {
        require(family in setOf("chrome", "edge", "firefox", "safari"))
        require(extensionId.length in 1..255)
        mix(byteArrayOf(0x84.toByte(), 1) + cborText(family) + cborText(extensionId) +
            cborText("com.passvault.native_messaging"))
    }

    fun respond(clientEphemeral: ByteArray): ByteArray = transition(0) {
        require(clientEphemeral.size == 32)
        mix(clientEphemeral)
        mix(empty)
        val public = rawPublic(ephemeral)
        mix(public)
        mixKey(dh(ephemeral.private, clientEphemeral))
        val encryptedStatic = cryptAndMix(rawPublic(identity), Cipher.ENCRYPT_MODE)
        mixKey(dh(identity.private, clientEphemeral))
        public + encryptedStatic + cryptAndMix(empty, Cipher.ENCRYPT_MODE)
    }

    fun finishHandshake(message: ByteArray): String = transition(1) {
        require(message.size == 64)
        val peer = cryptAndMix(message.copyOfRange(0, 48), Cipher.DECRYPT_MODE)
        mixKey(dh(ephemeral.private, peer))
        check(cryptAndMix(message.copyOfRange(48, 64), Cipher.DECRYPT_MODE).isEmpty())
        val pin = Base64.getEncoder().encodeToString(peer)
        require(pinnedPeer == null || pin == pinnedPeer)
        pin
    }

    fun words(): String {
        check(stage == 2)
        val digest = sha256("PV pair".encodeToByteArray() + hash)
        val bits = BigInteger(1, digest)
        return (0 until 6).joinToString(" ") { words[bits.shiftRight(256 - (it + 1) * 11).toInt() and 2047] }
    }

    /** Invoke only after native approval or exact pin match. Neither side may send a seed earlier. */
    fun approve(): ByteArray = transition(2) {
        val split = hkdf(chain, empty, empty, 64)
        incomingKey = split.copyOfRange(0, 32)
        seed = ByteArray(32).also(SecureRandom()::nextBytes)
        val outgoingKey = split.copyOfRange(32, 64)
        try {
            noiseCipher(outgoingKey, 0, empty, seed, Cipher.ENCRYPT_MODE)
        } finally {
            split.fill(0)
            outgoingKey.fill(0)
        }
    }

    fun acceptApproval(encryptedSeed: ByteArray): NativeSession = transition(3) {
        require(encryptedSeed.size == 48)
        val other = noiseCipher(incomingKey, 0, empty, encryptedSeed, Cipher.DECRYPT_MODE)
        val seeds = other + seed
        try {
            NativeSession(hkdf(hash, seeds, "PVNM1".encodeToByteArray(), 96), hash)
        } finally {
            other.fill(0)
            seeds.fill(0)
            erase()
        }
    }

    private inline fun <T> transition(expected: Int, block: () -> T): T {
        var success = false
        try {
            check(stage == expected)
            stage++
            return block().also { success = true }
        } finally {
            if (!success) close()
        }
    }

    private fun mix(data: ByteArray) {
        hash = sha256(hash + data)
    }

    private fun mixKey(dh: ByteArray) {
        val derived = try { hkdf(chain, dh, empty, 64) } finally { dh.fill(0) }
        chain.fill(0)
        key.fill(0)
        chain = derived.copyOfRange(0, 32)
        key = derived.copyOfRange(32, 64)
        derived.fill(0)
        nonce = 0
    }

    private fun cryptAndMix(input: ByteArray, mode: Int): ByteArray {
        val result = noiseCipher(key, nonce++, hash, input, mode)
        mix(if (mode == Cipher.ENCRYPT_MODE) result else input)
        return result
    }

    private fun erase() {
        listOf(chain, key, incomingKey, seed).forEach { it.fill(0) }
    }

    override fun close() {
        stage = -1
        erase()
    }

    private companion object {
        val words by lazy {
            checkNotNull(NoiseResponder::class.java.getResourceAsStream("/provider/english.txt"))
                .bufferedReader().use { it.readLines() }.also { check(it.size == 2048) }
        }

        fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

        fun cborText(value: String): ByteArray {
            val bytes = value.encodeToByteArray()
            require(bytes.size <= 255)
            val header = if (bytes.size < 24) byteArrayOf((0x60 + bytes.size).toByte())
                else byteArrayOf(0x78, bytes.size.toByte())
            return header + bytes
        }

        fun rawPublic(pair: KeyPair): ByteArray =
            (pair.public as XECPublicKey).u.toByteArray().reversedArray().copyOf(32)

        fun dh(secret: PrivateKey, remote: ByteArray): ByteArray {
            val peer = XECPublicKeySpec(NamedParameterSpec.X25519, BigInteger(1, remote.reversedArray()))
            return KeyAgreement.getInstance("X25519").run {
                init(secret)
                doPhase(KeyFactory.getInstance("X25519").generatePublic(peer), true)
                generateSecret()
            }
        }

        fun noiseCipher(key: ByteArray, nonce: Long, ad: ByteArray, data: ByteArray, mode: Int): ByteArray {
            val iv = ByteBuffer.allocate(12).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(0).putLong(nonce).array()
            return Cipher.getInstance("ChaCha20-Poly1305").run {
                init(mode, SecretKeySpec(key, "ChaCha20"), IvParameterSpec(iv))
                updateAAD(ad)
                doFinal(data)
            }
        }

        fun hkdf(salt: ByteArray, ikm: ByteArray, info: ByteArray, size: Int): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(salt, "HmacSHA256"))
            val prk = mac.doFinal(ikm)
            val output = ByteArray(size)
            var previous = ByteArray(0)
            try {
                mac.init(SecretKeySpec(prk, "HmacSHA256"))
                for (offset in 0 until size step 32) {
                    mac.update(previous)
                    previous.fill(0)
                    mac.update(info)
                    previous = mac.doFinal(byteArrayOf((offset / 32 + 1).toByte()))
                    previous.copyInto(output, offset)
                }
                return output
            } finally {
                previous.fill(0)
                prk.fill(0)
            }
        }
    }
}
