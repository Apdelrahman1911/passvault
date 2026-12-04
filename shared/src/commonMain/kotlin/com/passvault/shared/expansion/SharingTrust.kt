package com.passvault.shared.expansion

import com.passvault.core.security.recovery.EncryptedRecoveryState
import kotlinx.coroutines.flow.MutableStateFlow
import okio.ByteString.Companion.toByteString

internal class SharingTrust(
    private val journal: EncryptedRecoveryState,
    val local: ExpansionPeer,
) {
    private val peers = MutableStateFlow(mapOf(local.id to local))

    suspend fun refresh() {
        val stored = journal.read()
        try {
            peers.value = decode(stored)
        } finally {
            stored?.fill(0)
        }
    }

    suspend fun pin(card: String) {
        val peer = ExpansionPeer.parse(card)
        journal.update { stored ->
            val previous = decode(stored)
            val existing = previous[peer.id]
            require(existing == null || existing.card == peer.card)
            val next = previous + (peer.id to peer)
            require(next.size <= 128)
            next.values.joinToString("\n") { it.card }.encodeToByteArray() to Unit
        }
        refresh()
    }

    fun signing(id: String) = peers.value[id]?.signing
    fun recipient(key: ByteArray) = peers.value.values.any { it.agreement.contentEquals(key) }
    fun allows(id: String) = id in peers.value
    fun ownKey() = local.agreement.toByteString().base64()

    private fun decode(bytes: ByteArray?): Map<String, ExpansionPeer> {
        val saved = bytes?.decodeToString(throwOnInvalidSequence = true)
            ?.lineSequence()?.filter(String::isNotEmpty)?.map(ExpansionPeer::parse)?.associateBy { it.id }.orEmpty()
        return saved + (local.id to local)
    }
}
