package com.passvault.core.sync.p2p

import com.passvault.core.crypto.CryptoEngine
import com.passvault.core.sync.model.DeviceIdentity
import com.passvault.core.sync.model.RedactedSyncValue
import com.passvault.core.sync.sharing.AgreementKey
import com.passvault.core.sync.transport.digest
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString

@Serializable
private class Invite(val vault: String, val device: String, val nonce: String, val expires: Long,
    val publicKey: String) : RedactedSyncValue()

private const val PREFIX = "passvault-pair://v1?invite="

class LanPairingSession private constructor(
    private val crypto: CryptoEngine, private val identity: DeviceIdentity, private val agreement: AgreementKey,
    private val invitation: Invite, val qr: String,
) {
    private val mutex = Mutex()
    private var bound = false

    suspend fun match(peerQr: String, now: Long): PendingPair = mutex.withLock {
        check(!bound && now < invitation.expires)
        require(peerQr.startsWith(PREFIX) && peerQr.length <= 8192)
        val parts = peerQr.removePrefix(PREFIX).split("&sig=")
        require(parts.size == 2)
        val payload = requireNotNull(parts.first().decodeBase64()).toByteArray()
        val peer = Json.decodeFromString<Invite>(payload.decodeToString())
        require(peer.vault == invitation.vault && peer.device != identity.deviceId)
        require(now < peer.expires && peer.expires - now in 1..120_000)
        require(identity.verify(peer.device, signingBytes(payload),
            requireNotNull(parts.last().decodeBase64()).toByteArray()))
        val shared = agreement.agree(requireNotNull(peer.publicKey.decodeBase64()).toByteArray())
        val transcript = listOf(peerQr, qr).sorted().joinToString("|").encodeToByteArray().digest()
        val key = try {
            require(shared.size == 32 && shared.any { it != 0.toByte() })
            crypto.deriveSubkey(shared, "passvault/lan/v1/$transcript").getOrThrow()
        } finally {
            shared.fill(0)
        }
        val sas = crypto.deriveSubkey(key, "passvault/lan/sas/v1").getOrThrow()
        val number = sas.take(4).fold(0L) { acc, b -> acc * 256 + (b.toInt() and 255) } % 1_000_000
        sas.fill(0)
        bound = true
        PendingPair(number.toString().padStart(6, '0'), key, minOf(invitation.expires, peer.expires), peer.device)
    }

    companion object {
        suspend fun create(crypto: CryptoEngine, identity: DeviceIdentity, key: AgreementKey,
            vault: String, now: Long): LanPairingSession {
            require(now in 0..Long.MAX_VALUE - 120_000)
            val invite = Invite(vault, identity.deviceId, crypto.generateRandom(32).getOrThrow().toByteString().hex(),
                now + 120_000, key.publicKey.toByteString().base64Url())
            val bytes = Json.encodeToString(invite).encodeToByteArray()
            val sig = identity.sign(signingBytes(bytes)).toByteString().base64Url()
            return LanPairingSession(crypto, identity, key, invite,
                PREFIX + bytes.toByteString().base64Url() + "&sig=$sig")
        }

        private fun signingBytes(payload: ByteArray) = "passvault/lan/invite/v1/".encodeToByteArray() + payload
    }
}

class PendingPair internal constructor(val sas: String, private val key: ByteArray, private val expires: Long,
    val peer: String) : RedactedSyncValue() {
    private val mutex = Mutex()
    private var consumed = false

    suspend fun approve(comparedCode: String, now: Long): ByteArray = mutex.withLock {
        check(!consumed)
        consumed = true
        try {
            require(now < expires && comparedCode == sas)
            key.copyOf()
        } finally {
            key.fill(0)
        }
    }
}

/** Optional transport discovery only. Membership and revocation stay in the sync engine. */
fun interface LanPeerDiscovery { suspend fun discover(): List<String> }
interface P2pKitTransportAdapter : LanPeerDiscovery
