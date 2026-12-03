package com.passvault.shared.di

import com.passvault.core.database.repository.RoomImportBatchBackend
import com.passvault.core.database.repository.VaultSessionManager
import com.passvault.core.domain.item.ItemPayload
import com.passvault.core.domain.item.VaultItem
import com.passvault.core.domain.model.AttachmentId
import com.passvault.core.domain.model.AttachmentMetadata
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.domain.model.TotpAlgorithm
import com.passvault.core.domain.model.TotpConfiguration
import com.passvault.core.interchange.InterchangeExporter
import com.passvault.core.interchange.InterchangeImporter
import com.passvault.core.interchange.PlaintextExportAuthorization
import com.passvault.core.interchange.model.ImportPlan
import com.passvault.core.interchange.model.InterchangeCustomField
import com.passvault.core.interchange.model.InterchangeFormat
import com.passvault.core.interchange.model.InterchangeItem
import com.passvault.core.interchange.model.InterchangeItemType
import com.passvault.feature.credential.AttachmentFileStore
import com.passvault.feature.credential.AttachmentOutputAction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.time.Clock
import okio.Buffer

internal class MigrationFiles(
    private val files: AttachmentFileStore,
    private val backend: RoomImportBatchBackend,
    private val lease: VaultSessionManager,
    private val session: ExpansionSession,
) {
    suspend fun select(format: InterchangeFormat, password: ByteArray?): ImportPlan {
        session.requireCurrent()
        val source = files.selectForImport().getOrThrow()
        val chunk = ByteArray(8192)
        val buffer = Buffer()
        try {
            return withContext(Dispatchers.Default) {
                val limit = 8L * 1024 * 1024
                require((source.declaredSizeBytes ?: 0) in 0..limit)
                while (true) {
                    val count = source.read(chunk)
                    if (count == -1) break
                    require(count in 1..chunk.size && buffer.size + count <= limit)
                    buffer.write(chunk, 0, count)
                }
                session.requireCurrent()
                val bytes = buffer.readByteArray()
                try { InterchangeImporter.parse(bytes, source.displayName, format, password) } finally { bytes.fill(0) }
            }
        } finally {
            chunk.fill(0)
            buffer.clear()
            withContext(NonCancellable) { source.close() }
        }
    }

    /** Called only after MigrationWizard has confirmed the plaintext warning. */
    suspend fun export(password: SensitiveText) {
        session.requireCurrent()
        check(lease.matchesMasterPassword(password))
        val inventory = backend.read()
        val bytes = try {
            session.requireCurrent()
            val paths = destinationFolders(inventory.folders).associate { it.sourceId to it.path }
            val rows = inventory.items.map { item -> item.exportItem(item.folder?.let { paths.getValue(it.value) }) }
            InterchangeExporter.export(rows, InterchangeFormat.GENERIC_JSON, PlaintextExportAuthorization(true, true))
        } finally {
            inventory.items.forEach(VaultItem::clearSensitiveValues)
        }
        try {
            val metadata = AttachmentMetadata(AttachmentId("migration-export"), "passvault-export.json",
                "application/json", bytes.size.toLong(), Clock.System.now())
            val output = files.createOutput(metadata, AttachmentOutputAction.EXPORT).getOrThrow()
            try {
                lease.withUnlockedSession {
                    session.requireCurrent()
                    output.sink.write(bytes, bytes.size)
                    output.sink.commit()
                }
                session.requireCurrent()
                output.present().getOrThrow()
            } finally {
                withContext(NonCancellable) { output.abort() }
            }
        } finally {
            bytes.fill(0)
        }
    }
}

private fun VaultItem.exportItem(path: String?): InterchangeItem {
    val common = InterchangeItem(title.toStringUnsafe(), folder = path, notes = notes?.toStringUnsafe(),
        favorite = favorite, sourceItemId = id.value, customFields = fields.map {
            InterchangeCustomField(it.name, it.value.toStringUnsafe(), it.isSecret)
        })
    return when (val payload = body) {
        is ItemPayload.Login -> common.copy(
            urls = payload.urls.map { it.toStringUnsafe() }, username = payload.username?.toStringUnsafe(),
            password = payload.password?.toStringUnsafe(), totp = payload.otp?.exportSecret(),
            customFields = common.customFields + listOfNotNull(payload.email?.let {
                InterchangeCustomField("Email", it.toStringUnsafe())
            }),
        )
        is ItemPayload.SecureNote -> {
            require(common.notes == null || common.notes == payload.text.toStringUnsafe())
            common.copy(type = InterchangeItemType.SecureNote, notes = payload.text.toStringUnsafe())
        }
        else -> error("Item cannot be represented by this plaintext export")
    }
}

private fun TotpConfiguration.exportSecret(): String {
    val defaultParameters = algorithm == TotpAlgorithm.SHA1 && digits == 6 && periodSeconds == 30
    if (accountName == null && issuer == null && defaultParameters) {
        return secret.toStringUnsafe()
    }
    fun encode(text: String) = text.encodeToByteArray().joinToString("") { "%" + it.toHexString() }
    val label = encode(accountName ?: "TOTP")
    return "otpauth://totp/" + label + "?secret=" + encode(secret.toStringUnsafe()) +
        "&algorithm=" + algorithm.name + "&digits=" + digits + "&period=" + periodSeconds +
        (issuer?.let { "&issuer=" + encode(it) } ?: "")
}
