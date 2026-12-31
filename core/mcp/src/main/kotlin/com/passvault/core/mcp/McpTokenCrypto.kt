package com.passvault.core.mcp

import com.passvault.core.crypto.CryptoEngine
import com.passvault.core.crypto.CryptoEnvelope
import com.passvault.core.crypto.EncryptedData
import com.passvault.core.domain.mcp.McpTokenPolicy
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
internal data class EncryptedMcpTokenMetadata(
    val name: String,
    val policy: McpTokenPolicy,
) {
    override fun toString(): String = "EncryptedMcpTokenMetadata([REDACTED])"
}

/**
 * Cryptographic primitives for `PVM1` Token-Wrapped Revocable Capability Slots.
 *
 * All immutable policy columns (`vaultId`, `tokenId`, `vekGeneration`, `createdAt`, `expiresAt`,
 * `canonicalScopeJson`) are bound into `wrapped_vek`'s XChaCha20-Poly1305 AEAD AAD so local
 * SQLite tampering cannot extend a token's TTL or escalate its scopes.
 */
internal object McpTokenCrypto {
    private const val SUBKEY_BYTES = 32
    private const val VERIFIER_PREFIX = "passvault/mcp-verifier/v1"
    private const val CAP_KEK_PREFIX = "passvault/mcp-cap-kek/v1"
    private const val META_KEY_PREFIX = "passvault/mcp-meta/v1"
    private const val CAP_AAD_PREFIX = "passvault:mcp-cap:v1"
    private const val META_AAD_PREFIX = "passvault:mcp-meta:v1"

    private val json = Json { ignoreUnknownKeys = false }

    suspend fun verifierHash(
        crypto: CryptoEngine,
        tokenSecret: ByteArray,
        vaultId: String,
        tokenId: String,
    ): ByteArray = crypto.deriveSubkey(
        masterKey = tokenSecret,
        context = "$VERIFIER_PREFIX:$vaultId:$tokenId",
        size = SUBKEY_BYTES,
    ).getOrThrow()

    fun capabilityAad(
        vaultId: String,
        tokenId: String,
        vekGeneration: Long,
        createdAt: Long,
        expiresAt: Long?,
        canonicalScopeJson: String,
    ): ByteArray =
        "$CAP_AAD_PREFIX|$vaultId|$tokenId|$vekGeneration|$createdAt|${expiresAt ?: 0L}|$canonicalScopeJson"
            .encodeToByteArray()

    @Suppress("LongParameterList")
    suspend fun wrapVek(
        crypto: CryptoEngine,
        vek: ByteArray,
        tokenSecret: ByteArray,
        vaultId: String,
        tokenId: String,
        vekGeneration: Long,
        createdAt: Long,
        expiresAt: Long?,
        canonicalScopeJson: String,
    ): EncryptedData {
        require(vek.size == SUBKEY_BYTES) { "VEK must be $SUBKEY_BYTES bytes" }
        val kek = crypto.deriveSubkey(
            masterKey = tokenSecret,
            context = "$CAP_KEK_PREFIX:$vaultId:$tokenId:$vekGeneration",
            size = SUBKEY_BYTES,
        ).getOrThrow()
        val aad = capabilityAad(vaultId, tokenId, vekGeneration, createdAt, expiresAt, canonicalScopeJson)
        return try {
            crypto.encrypt(vek, kek, aad).getOrThrow()
        } finally {
            kek.fill(0)
        }
    }

    @Suppress("LongParameterList")
    suspend fun unwrapVek(
        crypto: CryptoEngine,
        wrappedVek: ByteArray,
        vekNonce: ByteArray,
        tokenSecret: ByteArray,
        vaultId: String,
        tokenId: String,
        vekGeneration: Long,
        createdAt: Long,
        expiresAt: Long?,
        canonicalScopeJson: String,
    ): ByteArray {
        val kek = crypto.deriveSubkey(
            masterKey = tokenSecret,
            context = "$CAP_KEK_PREFIX:$vaultId:$tokenId:$vekGeneration",
            size = SUBKEY_BYTES,
        ).getOrThrow()
        val aad = capabilityAad(vaultId, tokenId, vekGeneration, createdAt, expiresAt, canonicalScopeJson)
        val normalized = CryptoEnvelope.normalize(wrappedVek)
        return try {
            crypto.decrypt(normalized, vekNonce, kek, aad).getOrThrow()
        } finally {
            kek.fill(0)
            normalized.fill(0)
        }
    }

    suspend fun encryptMetadata(
        crypto: CryptoEngine,
        vek: ByteArray,
        vaultId: String,
        tokenId: String,
        metadata: EncryptedMcpTokenMetadata,
    ): EncryptedData {
        val key = crypto.deriveSubkey(vek, "$META_KEY_PREFIX:$tokenId", SUBKEY_BYTES).getOrThrow()
        val plaintext = json.encodeToString(EncryptedMcpTokenMetadata.serializer(), metadata).encodeToByteArray()
        val aad = "$META_AAD_PREFIX|$vaultId|$tokenId".encodeToByteArray()
        return try {
            crypto.encrypt(plaintext, key, aad).getOrThrow()
        } finally {
            key.fill(0)
            plaintext.fill(0)
        }
    }

    suspend fun decryptMetadata(
        crypto: CryptoEngine,
        vek: ByteArray,
        vaultId: String,
        tokenId: String,
        nonce: ByteArray,
        ciphertext: ByteArray,
    ): EncryptedMcpTokenMetadata {
        val key = crypto.deriveSubkey(vek, "$META_KEY_PREFIX:$tokenId", SUBKEY_BYTES).getOrThrow()
        val normalized = CryptoEnvelope.normalize(ciphertext)
        val plaintext = try {
            crypto.decrypt(
                normalized,
                nonce,
                key,
                "$META_AAD_PREFIX|$vaultId|$tokenId".encodeToByteArray(),
            ).getOrThrow()
        } finally {
            key.fill(0)
            normalized.fill(0)
        }
        return try {
            json.decodeFromString(
                EncryptedMcpTokenMetadata.serializer(),
                plaintext.decodeToString(throwOnInvalidSequence = true),
            )
        } finally {
            plaintext.fill(0)
        }
    }
}
