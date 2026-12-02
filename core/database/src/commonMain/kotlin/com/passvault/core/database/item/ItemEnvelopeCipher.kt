@file:OptIn(ExperimentalUnsignedTypes::class)

package com.passvault.core.database.item

import com.ionspin.kotlin.crypto.LibsodiumInitializer
import com.ionspin.kotlin.crypto.generichash.GenericHash
import com.passvault.core.crypto.CryptoEngine
import com.passvault.core.crypto.CryptoEnvelope
import com.passvault.core.crypto.EncryptedData
import com.passvault.core.crypto.PaddedPayload

internal enum class ItemPurpose(val label: String) { STATE("state"), HISTORY("history"), TEMPLATE("template") }

internal class ItemEnvelopeCipher(private val crypto: CryptoEngine) {
    suspend fun encrypt(
        vek: ByteArray, vault: String, purpose: ItemPurpose, owner: String, revision: String, plaintext: ByteArray,
    ): EncryptedData = withBinding(vek, vault, purpose, owner, revision) { key, aad ->
        PaddedPayload.encrypt(crypto, plaintext, key, aad, MAX_ITEM_BYTES).getOrThrow()
    }

    suspend fun decrypt(
        vek: ByteArray, vault: String, purpose: ItemPurpose, owner: String, revision: String,
        nonce: ByteArray, payload: ByteArray,
    ): ByteArray = withBinding(vek, vault, purpose, owner, revision) { key, aad ->
        require(nonce.size == 24 && CryptoEnvelope.isPaddedPayload(payload))
        require(payload.size <= PaddedPayload.maximumEncodedSize(MAX_ITEM_BYTES) + 20)
        PaddedPayload.decrypt(crypto, payload, nonce, key, aad, MAX_ITEM_BYTES).getOrThrow()
    }

    private suspend fun <T> withBinding(
        vek: ByteArray, vault: String, purpose: ItemPurpose, owner: String, revision: String,
        block: suspend (ByteArray, ByteArray) -> T,
    ): T {
        require(vek.size == 32)
        val context = encodeItemCbor { array(4); text("pv6"); text(vault); text(purpose.label); text(owner) }
        val aad = encodeItemCbor { array(5); integer(1); text(vault); text(purpose.label); text(owner); text(revision) }
        LibsodiumInitializer.initialize()
        val key = GenericHash.genericHash(context.asUByteArray(), 32, vek.asUByteArray()).asByteArray()
        return try {
            block(key, aad)
        } finally {
            key.fill(0)
            aad.fill(0)
            context.fill(0)
        }
    }
}
