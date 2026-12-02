package com.passvault.core.sync.crypto

import com.passvault.core.sync.model.DeviceIdentity
import com.passvault.core.sync.sharing.AgreementKey
import com.passvault.core.sync.transport.digest
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import javax.crypto.KeyAgreement

class JcaDeviceIdentity(override val deviceId: String, private val signingKey: KeyPair,
    private val enrolled: (String) -> PublicKey?) : DeviceIdentity {
    override fun fingerprint(deviceId: String) = enrolled(deviceId)?.encoded?.digest()

    override fun sign(bytes: ByteArray): ByteArray = Signature.getInstance("Ed25519").run {
        initSign(signingKey.private)
        update(bytes)
        sign()
    }

    override fun verify(deviceId: String, bytes: ByteArray, signature: ByteArray): Boolean {
        val key = enrolled(deviceId) ?: return false
        return Signature.getInstance("Ed25519").run {
            initVerify(key)
            update(bytes)
            verify(signature)
        }
    }
}

class JcaAgreementKey(private val pair: KeyPair = KeyPairGenerator.getInstance("X25519").generateKeyPair()) :
    AgreementKey {
    override val publicKey: ByteArray get() = pair.public.encoded
    override fun agree(peerPublic: ByteArray): ByteArray {
        val public = KeyFactory.getInstance("X25519").generatePublic(X509EncodedKeySpec(peerPublic))
        return KeyAgreement.getInstance("X25519").run {
            init(pair.private)
            doPhase(public, true)
            generateSecret().also { require(it.any { byte -> byte != 0.toByte() }) }
        }
    }
}
