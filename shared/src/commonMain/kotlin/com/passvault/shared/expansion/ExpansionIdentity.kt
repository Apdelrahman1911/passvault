package com.passvault.shared.expansion

import com.passvault.core.crypto.InitializedEd25519
import com.passvault.core.crypto.SodiumRuntime
import com.passvault.core.crypto.SodiumX25519
import com.passvault.core.sync.model.DeviceIdentity
import com.passvault.core.sync.sharing.AgreementKey
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString

/** The pair of public keys is exchanged over a separately authenticated channel. */
internal class ExpansionPeer(val signing: ByteArray, val agreement: ByteArray) {
    val id = signing.toByteString().sha256().hex()
    val card get() = (signing + agreement).toByteString().base64()

    companion object {
        fun parse(card: String): ExpansionPeer {
            val bytes = requireNotNull(card.trim().decodeBase64()).toByteArray()
            require(bytes.size == 64)
            return ExpansionPeer(bytes.copyOfRange(0, 32), bytes.copyOfRange(32, 64))
        }
    }
}

internal class ExpansionIdentity(
    private val signingSeed: ByteArray,
    val agreement: SodiumAgreementKey,
    private val authoritySeed: ByteArray,
) : AutoCloseable {
    val local = ExpansionPeer(InitializedEd25519.publicKey(signingSeed), agreement.publicKey)
    val authorityPublicKey: ByteArray get() = InitializedEd25519.publicKey(authoritySeed)

    fun signing(resolve: (String) -> ByteArray?): DeviceIdentity =
        ExpansionSigner(signingSeed, local.signing, resolve)

    fun authority(): DeviceIdentity =
        ExpansionSigner(authoritySeed, authorityPublicKey) { null }

    override fun close() {
        signingSeed.fill(0)
        authoritySeed.fill(0)
        agreement.clear()
    }

    companion object {
        suspend fun load(context: ExpansionContext): ExpansionIdentity {
            SodiumRuntime.ensureInitialized()
            val state = context.state("device-identity")
            val secret = state.update { prior ->
                val bytes = prior?.copyOf() ?: context.crypto.generateRandom(96).getOrThrow()
                require(bytes.size == 96)
                bytes to bytes.copyOf()
            }
            return try {
                ExpansionIdentity(
                    secret.copyOfRange(0, 32), SodiumAgreementKey(secret.copyOfRange(32, 64)),
                    secret.copyOfRange(64, 96),
                )
            } finally {
                secret.fill(0)
            }
        }
    }
}

private class ExpansionSigner(
    private val seed: ByteArray,
    private val publicKey: ByteArray,
    private val resolve: (String) -> ByteArray?,
) : DeviceIdentity {
    override val deviceId = publicKey.toByteString().sha256().hex()
    private fun key(id: String) = if (id == deviceId) publicKey else resolve(id)
    override fun fingerprint(deviceId: String) = key(deviceId)?.toByteString()?.sha256()?.hex()
    override fun sign(bytes: ByteArray) = InitializedEd25519.sign(seed, bytes)
    override fun verify(deviceId: String, bytes: ByteArray, signature: ByteArray) =
        key(deviceId)?.let { InitializedEd25519.verify(it, bytes, signature) } == true
}

internal class VerifyOnlyDeviceIdentity(
    private val pinnedPublicKey: ByteArray,
    private val resolve: (String) -> ByteArray? = { null },
) : DeviceIdentity {
    override val deviceId = pinnedPublicKey.toByteString().sha256().hex()
    private fun key(id: String) = if (id == deviceId) pinnedPublicKey else resolve(id)
    override fun fingerprint(deviceId: String) = key(deviceId)?.toByteString()?.sha256()?.hex()
    override fun sign(bytes: ByteArray): ByteArray = error("Read-only authority identity cannot sign")
    override fun verify(deviceId: String, bytes: ByteArray, signature: ByteArray) =
        key(deviceId)?.let { InitializedEd25519.verify(it, bytes, signature) } == true
}

internal class SodiumAgreementKey(private val secret: ByteArray = SodiumX25519.generateSecret()) : AgreementKey {
    override val publicKey: ByteArray get() = SodiumX25519.publicKey(secret)
    override fun agree(peerPublic: ByteArray) = SodiumX25519.agree(secret, peerPublic)
    override fun clear() = secret.fill(0)
}
