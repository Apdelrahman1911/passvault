package com.passvault.core.sync.sharing

import com.passvault.core.crypto.CryptoEngine
import com.passvault.core.sync.model.DeviceIdentity
import com.passvault.core.sync.model.Fields
import com.passvault.core.sync.model.RedactedSyncValue
import com.passvault.core.sync.transport.digest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString

interface AgreementKey {
    val publicKey: ByteArray
    /** Returns the 32-byte X25519 result, rejecting low order points. */
    fun agree(peerPublic: ByteArray): ByteArray
}

@Serializable
class ShareHeader(val version: Int, val sender: String, val recipient: String, val ephemeral: String,
    val receipt: String, val expiresAt: Long?, val senderFingerprint: String) : RedactedSyncValue()

@Serializable
class EncryptedShareEnvelope(val header: ShareHeader, val ciphertext: String, val signature: String,
    val wrappedKey: String) : RedactedSyncValue()

class ItemSharing(private val crypto: CryptoEngine, private val identity: DeviceIdentity,
    private val ephemeral: () -> AgreementKey) {
    suspend fun seal(fields: Fields, selected: Set<String>, recipient: ByteArray,
        expiresAt: Long?): EncryptedShareEnvelope {
        require(selected.isNotEmpty() && fields.keys.containsAll(selected))
        val ephemeralKey = ephemeral()
        val header = ShareHeader(1, identity.deviceId, recipient.digest(),
            ephemeralKey.publicKey.toByteString().base64(),
            crypto.generateRandom(32).getOrThrow().toByteString().hex(), expiresAt,
            requireNotNull(identity.fingerprint(identity.deviceId)))
        val aad = Json.encodeToString(header).encodeToByteArray()
        val (wrap, blob) = shareKey(ephemeralKey, recipient, aad).useAndWipe { key ->
            crypto.generateMasterKey().getOrThrow().useAndWipe { dek ->
                Json.encodeToString(fields.filterKeys { it in selected }).encodeToByteArray().useAndWipe { plain ->
                    sealBytes(dek, key, aad) to sealBytes(plain, dek, aad)
                }
            }
        }
        return EncryptedShareEnvelope(header, blob.toByteString().base64(),
            identity.sign(transcript(aad, wrap, blob)).toByteString().base64(), wrap.toByteString().base64())
    }

    /** consume atomically records the receipt in durable local storage only if still unused and authorized. */
    suspend fun open(envelope: EncryptedShareEnvelope, recipient: AgreementKey, now: Long,
        authorized: (ShareHeader) -> Boolean, consume: (ShareHeader) -> Boolean): Fields {
        val head = envelope.header
        require(head.version == 1 && head.recipient == recipient.publicKey.digest() && authorized(head))
        require(head.senderFingerprint == identity.fingerprint(head.sender))
        require(head.expiresAt == null || now < head.expiresAt)
        val aad = Json.encodeToString(head).encodeToByteArray()
        val blob = requireNotNull(envelope.ciphertext.decodeBase64()).toByteArray()
        val signature = requireNotNull(envelope.signature.decodeBase64()).toByteArray()
        val wrap = requireNotNull(envelope.wrappedKey.decodeBase64()).toByteArray()
        require(identity.verify(head.sender, transcript(aad, wrap, blob), signature))
        val key = shareKey(recipient, requireNotNull(head.ephemeral.decodeBase64()).toByteArray(), aad)
        val dek = try {
            openBytes(wrap, key, aad)
        } finally {
            crypto.secureWipe(key)
        }
        val plain = try { openBytes(blob, dek, aad) } finally { crypto.secureWipe(dek) }
        return try {
            val fields = Json.decodeFromString<Fields>(plain.decodeToString())
            require(consume(head))
            fields
        } finally {
            crypto.secureWipe(plain)
        }
    }

    private suspend fun shareKey(key: AgreementKey, peer: ByteArray, aad: ByteArray): ByteArray {
        val secret = key.agree(peer)
        return try {
            require(secret.size == 32 && secret.any { it != 0.toByte() })
            crypto.deriveSubkey(secret, "passvault/share/item/v1/" + aad.digest()).getOrThrow()
        } finally {
            crypto.secureWipe(secret)
        }
    }

    private inline fun <T> ByteArray.useAndWipe(block: (ByteArray) -> T): T =
        try {
            block(this)
        } finally {
            crypto.secureWipe(this)
        }

    private suspend fun sealBytes(plain: ByteArray, key: ByteArray, aad: ByteArray): ByteArray {
        val box = crypto.encrypt(plain, key, aad).getOrThrow()
        return try { box.nonce + box.ciphertext } finally { box.clear() }
    }

    private suspend fun openBytes(blob: ByteArray, key: ByteArray, aad: ByteArray): ByteArray {
        require(blob.size > 24)
        return crypto.decrypt(blob.copyOfRange(24, blob.size), blob.copyOfRange(0, 24), key, aad).getOrThrow()
    }

    private fun transcript(aad: ByteArray, wrap: ByteArray, blob: ByteArray) =
        "passvault/share/sign/v1/${aad.digest()}/${wrap.digest()}/${blob.digest()}".encodeToByteArray()
}
