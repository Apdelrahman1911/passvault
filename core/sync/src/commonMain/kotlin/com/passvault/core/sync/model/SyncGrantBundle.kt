package com.passvault.core.sync.model

import com.passvault.core.sync.crypto.SyncWire
import com.passvault.core.sync.sharing.EncryptedShareEnvelope
import kotlinx.serialization.Serializable
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString

/**
 * Authenticated out-of-band pairing bundle transferred from an authority device to a newly enrolled peer.
 * The encrypted epoch-root grant inside [grant] can only be opened by the target peer's X25519 agreement key.
 */
@Serializable
class SyncGrantBundle(
    val vaultId: String,
    val authorityId: String,
    val authorityPublicKey: ByteArray,
    val endpoint: String?,
    val namespace: String?,
    val membershipHistory: List<SignedMembership>,
    val grant: EncryptedShareEnvelope,
    val peerKeys: Map<String, ByteArray>,
) : RedactedSyncValue() {
    fun encodeBase64(): String = SyncWire.encode(this).toByteString().base64()

    companion object {
        private const val MAX_BUNDLE_CHARS = 2 * 1024 * 1024

        fun decodeBase64(encoded: String): SyncGrantBundle {
            val trimmed = encoded.trim()
            require(trimmed.isNotEmpty() && trimmed.length <= MAX_BUNDLE_CHARS) { "Invalid sync grant bundle length" }
            val raw = requireNotNull(trimmed.decodeBase64()) { "Malformed sync grant base64" }.toByteArray()
            return SyncWire.decode(raw)
        }
    }
}
