@file:OptIn(ExperimentalUnsignedTypes::class)

package com.passvault.core.database.item

import com.ionspin.kotlin.crypto.generichash.GenericHash
import com.passvault.core.crypto.CryptoEngine
import com.passvault.core.crypto.CryptoEnvelope
import com.passvault.core.crypto.EncryptedData
import com.passvault.core.crypto.PaddedPayload
import com.passvault.core.crypto.SodiumRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal enum class ItemPurpose(val label: String) {
    STATE("state"), HISTORY("history"), TEMPLATE("template"), SUMMARY("summary"),
}

internal class ItemEnvelopeCipher(private val crypto: CryptoEngine) {
    suspend fun encrypt(
        vek: ByteArray, vault: String, purpose: ItemPurpose, owner: String, revision: String, plaintext: ByteArray,
    ): EncryptedData = onDefault(EncryptedData::clear) {
        withBinding(vek, vault, purpose, owner, revision) { key, aad ->
            PaddedPayload.encrypt(crypto, plaintext, key, aad, MAX_ITEM_BYTES).getOrThrow()
        }
    }

    suspend fun decrypt(
        vek: ByteArray, vault: String, purpose: ItemPurpose, owner: String, revision: String,
        nonce: ByteArray, payload: ByteArray,
    ): ByteArray = onDefault({ it.fill(0) }) {
        require(nonce.size == 24 && CryptoEnvelope.isPaddedPayload(payload))
        require(payload.size <= PaddedPayload.maximumEncodedSize(MAX_ITEM_BYTES) + 20)
        withBinding(vek, vault, purpose, owner, revision) { key, aad ->
            PaddedPayload.decrypt(crypto, payload, nonce, key, aad, MAX_ITEM_BYTES).getOrThrow()
        }
    }

    private suspend fun <T : Any> onDefault(clear: (T) -> Unit, block: suspend () -> T): T {
        var produced: T? = null
        return try {
            withContext(Dispatchers.Default) { block().also { produced = it } }
        } catch (cancel: CancellationException) {
            produced?.let(clear)
            throw cancel
        }
    }

    private suspend fun <T> withBinding(
        vek: ByteArray, vault: String, purpose: ItemPurpose, owner: String, revision: String,
        block: suspend (ByteArray, ByteArray) -> T,
    ): T {
        require(vek.size == 32)
        SodiumRuntime.ensureInitialized()
        val context = encodeItemCbor { array(4); text("pv6"); text(vault); text(purpose.label); text(owner) }
        val aad = encodeItemCbor { array(5); integer(1); text(vault); text(purpose.label); text(owner); text(revision) }
        return try {
            val key = GenericHash.genericHash(context.asUByteArray(), 32, vek.asUByteArray()).asByteArray()
            try {
                block(key, aad)
            } finally {
                key.fill(0)
            }
        } finally {
            aad.fill(0)
            context.fill(0)
        }
    }
}
