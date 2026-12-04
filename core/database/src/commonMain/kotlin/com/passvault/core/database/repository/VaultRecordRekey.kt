package com.passvault.core.database.repository

import com.passvault.core.crypto.CryptoEngine
import com.passvault.core.crypto.CryptoEnvelope
import com.passvault.core.crypto.EncryptedData
import com.passvault.core.crypto.PaddedPayload
import com.passvault.core.database.VaultDatabase
import com.passvault.core.database.attachment.AttachmentRepositoryImpl
import com.passvault.core.database.entity.CredentialRecordEntity
import com.passvault.core.database.entity.ItemHistoryEntity
import com.passvault.core.database.entity.ItemStateEntity
import com.passvault.core.database.entity.ItemTemplateEntity
import com.passvault.core.database.entity.PasskeyRecordEntity
import com.passvault.core.database.item.ItemEnvelopeCipher
import com.passvault.core.database.item.ItemPurpose
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Re-encrypts authenticated bytes without projecting away historical or unknown fields. */
@Suppress("TooManyFunctions")
internal class VaultRecordRekey(
    private val database: VaultDatabase,
    private val crypto: CryptoEngine,
    private val oldVek: ByteArray,
    private val newVek: ByteArray,
    private val vaultId: String,
) {
    private val backup = database.vaultBackupDao()
    private val items = database.itemEnvelopeDao()
    private val cipher = ItemEnvelopeCipher(crypto)

    suspend fun run(attachments: AttachmentRepositoryImpl?, checkActive: suspend () -> Unit) {
        pages(backup::getCredentialPage, CredentialRecordEntity::id) { row ->
            checkActive()
            rotateCredential(row)
            rotatePasswords(row.id)
        }
        rotateFoldersAndTags(checkActive)
        rotateItems(checkActive)
        rotatePasskeys(checkActive)
        if (attachments == null) check(backup.getAttachmentCount() == 0) { "Attachment storage is required" }
        else pages(backup::getAttachmentPage, { it.id }) {
            checkActive()
            attachments.rotateObject(it, oldVek, newVek)
        }
    }

    private suspend fun rotateCredential(row: CredentialRecordEntity) {
        withKeys("record:${row.id}") { old, fresh ->
            val summary = rotatePayload(row.summaryPayload, row.summaryNonce, old, fresh,
                "passvault:credential:${row.id}:summary:v1".encodeToByteArray(), MAX_CREDENTIAL_PLAINTEXT_BYTES)
            try {
                val secret = rotatePayload(row.secretPayload, row.secretNonce, old, fresh,
                    "passvault:credential:${row.id}:secret:v1".encodeToByteArray(), MAX_CREDENTIAL_PLAINTEXT_BYTES)
                try {
                    check(database.credentialDao().update(row.copy(
                        summaryPayload = CryptoEnvelope.encode(summary), summaryNonce = summary.nonce,
                        secretPayload = CryptoEnvelope.encode(secret), secretNonce = secret.nonce,
                    )) == 1)
                } finally {
                    secret.clear()
                }
            } finally {
                summary.clear()
            }
        }
    }

    private suspend fun rotatePasswords(id: String) {
        for (row in database.passwordHistoryDao().getByCredential(id)) {
            withKeys("history:${row.id}") { old, fresh ->
                val encrypted = rotatePayload(row.encryptedPassword, row.passwordNonce, old, fresh,
                    "passvault:history:${row.id}:$id:v2".encodeToByteArray(), MAX_CREDENTIAL_PLAINTEXT_BYTES)
                try {
                    check(database.passwordHistoryDao().update(row.copy(
                        encryptedPassword = CryptoEnvelope.encode(encrypted), passwordNonce = encrypted.nonce,
                    )) == 1)
                } finally {
                    encrypted.clear()
                }
            }
        }
    }

    private suspend fun rotateFoldersAndTags(checkActive: suspend () -> Unit) {
        pages(backup::getFolderPage, { it.id }) { row ->
            checkActive()
            rotateLabel("folder", row.id, row.encryptedPayload, row.payloadNonce) { digest, value ->
                database.folderDao().insertOrUpdate(row.copy(
                    nameHash = digest, encryptedPayload = CryptoEnvelope.encode(value), payloadNonce = value.nonce,
                ))
            }
        }
        pages(backup::getTagPage, { it.id }) { row ->
            checkActive()
            rotateLabel("tag", row.id, row.encryptedPayload, row.payloadNonce) { digest, value ->
                database.tagDao().insertOrUpdate(row.copy(
                    nameHash = digest, encryptedPayload = CryptoEnvelope.encode(value), payloadNonce = value.nonce,
                ))
            }
        }
    }

    private suspend fun rotateLabel(
        kind: String, id: String, payload: ByteArray, nonce: ByteArray,
        update: suspend (ByteArray, EncryptedData) -> Unit,
    ) = withKeys("$kind:$id") { old, fresh ->
        val aad = "passvault:$kind:$id:payload:v1".encodeToByteArray()
        val plain = crypto.decrypt(CryptoEnvelope.normalize(payload), nonce, old, aad).getOrThrow()
        try {
            val name = requireNotNull(Json.parseToJsonElement(plain.decodeToString()).jsonObject["name"])
                .jsonPrimitive.content.trim().lowercase()
            val hash = crypto.deriveSubkey(newVek, "blind-index:$kind-name:$name", 32).getOrThrow()
            try {
                val encrypted = crypto.encrypt(plain, fresh, aad).getOrThrow()
                try {
                    update(hash, encrypted)
                } finally {
                    encrypted.clear()
                }
            } finally {
                hash.fill(0)
            }
        } finally {
            plain.fill(0)
        }
    }

    private suspend fun rotateItems(checkActive: suspend () -> Unit) {
        pages(items::states, ItemStateEntity::credentialId) {
            checkActive()
            rotateItem(ItemPurpose.STATE, it.credentialId, it.revisionId, it.nonce, it.payload) { value ->
                check(items.update(ItemStateEntity(
                    it.credentialId, it.revisionId, value.nonce, CryptoEnvelope.encode(value),
                )) == 1)
            }
        }
        var historyCursor = 0L
        while (true) {
            checkActive()
            val row = items.nextHistory(historyCursor) ?: break
            val value = row.value
            rotateItem(ItemPurpose.HISTORY, value.credentialId, value.revisionId, value.nonce, value.payload) {
                check(items.update(ItemHistoryEntity(
                    value.credentialId, value.revisionId, it.nonce, CryptoEnvelope.encode(it),
                )) == 1)
            }
            historyCursor = row.sequence
        }
        pages(items::templates, ItemTemplateEntity::id) {
            checkActive()
            rotateItem(ItemPurpose.TEMPLATE, it.id, it.revisionId, it.nonce, it.payload) { value ->
                check(items.update(ItemTemplateEntity(
                    it.id, it.revisionId, value.nonce, CryptoEnvelope.encode(value),
                )) == 1)
            }
        }
    }

    private suspend fun rotateItem(
        purpose: ItemPurpose, id: String, revision: String, nonce: ByteArray, payload: ByteArray,
        update: suspend (EncryptedData) -> Unit,
    ) {
        val plain = cipher.decrypt(oldVek, vaultId, purpose, id, revision, nonce, payload)
        try {
            val encrypted = cipher.encrypt(newVek, vaultId, purpose, id, revision, plain)
            try {
                update(encrypted)
            } finally {
                encrypted.clear()
            }
        } finally {
            plain.fill(0)
        }
    }

    private suspend fun rotatePasskeys(checkActive: suspend () -> Unit) {
        withKeys("passvault/passkey-source/v1") { old, fresh ->
            for (row in database.passkeyDao().all()) {
                checkActive()
                val encrypted = rotatePayload(row.ciphertext, row.nonce, old, fresh, row.id, 65_536 - 8)
                try {
                    check(database.passkeyDao().replace(PasskeyRecordEntity(
                        row.id, encrypted.nonce, encrypted.ciphertext,
                    )) == 1)
                } finally {
                    encrypted.clear()
                }
            }
        }
    }

    private suspend fun rotatePayload(
        payload: ByteArray, nonce: ByteArray, old: ByteArray, fresh: ByteArray, aad: ByteArray, limit: Int,
    ): EncryptedData {
        val plain = PaddedPayload.decrypt(crypto, payload, nonce, old, aad, limit).getOrThrow()
        return try {
            if (CryptoEnvelope.isPaddedPayload(payload)) {
                PaddedPayload.encrypt(crypto, plain, fresh, aad, limit).getOrThrow()
            } else {
                crypto.encrypt(plain, fresh, aad).getOrThrow()
            }
        } finally {
            plain.fill(0)
        }
    }

    private suspend fun withKeys(context: String, use: suspend (ByteArray, ByteArray) -> Unit) {
        val old = crypto.deriveSubkey(oldVek, context, 32).getOrThrow()
        try {
            val fresh = crypto.deriveSubkey(newVek, context, 32).getOrThrow()
            try {
                use(old, fresh)
            } finally {
                fresh.fill(0)
            }
        } finally {
            old.fill(0)
        }
    }

    private suspend fun <T> pages(
        fetch: suspend (String, Int) -> List<T>, id: (T) -> String, visit: suspend (T) -> Unit,
    ) {
        var cursor = ""
        while (true) {
            val rows = fetch(cursor, 4)
            if (rows.isEmpty()) return
            for (row in rows) visit(row)
            cursor = id(rows.last())
        }
    }
}
