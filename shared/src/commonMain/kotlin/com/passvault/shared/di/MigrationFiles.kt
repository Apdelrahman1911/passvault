package com.passvault.shared.di

import com.passvault.core.crypto.CryptoEngine
import com.passvault.core.database.repository.RoomImportBatchBackend
import com.passvault.core.database.repository.VaultSessionManager
import com.passvault.core.domain.item.ItemPayload
import com.passvault.core.domain.item.VaultItem
import com.passvault.core.domain.model.AttachmentId
import com.passvault.core.domain.model.AttachmentMetadata
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.domain.model.TotpAlgorithm
import com.passvault.core.domain.model.TotpConfiguration
import com.passvault.core.interchange.CsvFieldMapping
import com.passvault.core.interchange.InterchangeExport
import com.passvault.core.interchange.InterchangeExporter
import com.passvault.core.interchange.InterchangeImporter
import com.passvault.core.interchange.PlaintextExportAuthorization
import com.passvault.core.interchange.model.ImportPlan
import com.passvault.core.interchange.model.InterchangeAttachment
import com.passvault.core.interchange.model.InterchangeCustomField
import com.passvault.core.interchange.model.InterchangeFormat
import com.passvault.core.interchange.model.InterchangeItem
import com.passvault.core.interchange.model.InterchangeItemType
import com.passvault.core.domain.repository.AttachmentContentSink
import com.passvault.core.domain.repository.AttachmentRepository
import com.passvault.feature.credential.AttachmentFileStore
import com.passvault.feature.credential.AttachmentOutputAction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import com.passvault.core.interchange.model.InterchangeWarning
import com.passvault.shared.navigation.adapters.editableFields
import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okio.Buffer

internal class MigrationFiles(
    private val files: AttachmentFileStore,
    private val backend: RoomImportBatchBackend,
    private val lease: VaultSessionManager,
    private val session: ExpansionSession,
    private val crypto: CryptoEngine,
    private val typedFiles: TypedAttachmentFiles,
    private val attachments: AttachmentRepository,
) {
    suspend fun select(
        format: InterchangeFormat,
        password: ByteArray?,
        mapping: CsvFieldMapping = CsvFieldMapping(),
    ): ImportPlan {
        session.requireCurrent()
        val source = files.selectForImport().getOrThrow()
        val chunk = ByteArray(8192)
        val buffer = Buffer()
        try {
            return withContext(Dispatchers.Default) {
                val limit = MAX_INTERCHANGE_BYTES
                require((source.declaredSizeBytes ?: 0) in 0..limit)
                while (true) {
                    val count = source.read(chunk)
                    if (count == -1) break
                    require(count in 1..chunk.size && buffer.size + count <= limit)
                    buffer.write(chunk, 0, count)
                }
                session.requireCurrent()
                val bytes = buffer.readByteArray()
                try {
                    if (format == InterchangeFormat.PASSVAULT_ENCRYPTED_CSV) {
                        InterchangeImporter.parseEncryptedCsv(bytes, requireNotNull(password), crypto, mapping)
                    } else {
                        InterchangeImporter.parse(bytes, source.displayName, format, password, mapping)
                    }
                } finally {
                    bytes.fill(0)
                }
            }
        } finally {
            chunk.fill(0)
            buffer.clear()
            withContext(NonCancellable) { source.close() }
        }
    }

    suspend fun preview(format: InterchangeFormat): List<InterchangeWarning> {
        val rows = exportRows(includeAttachmentContent = false)
        return InterchangeExporter.preview(rows, format)
    }

    /** The caller confirms plaintext exposure before invoking this path. */
    suspend fun export(
        format: InterchangeFormat,
        password: SensitiveText,
        archivePassword: ByteArray? = null,
    ): List<InterchangeWarning> {
        session.requireCurrent()
        check(lease.matchesMasterPassword(password))
        val portable = format in LOSSLESS_FORMATS
        val rows = exportRows(includeAttachmentContent = portable)
        val result = when (format) {
            InterchangeFormat.PASSVAULT_ENCRYPTED_CSV -> InterchangeExport(
                InterchangeExporter.exportEncryptedCsv(rows, requireNotNull(archivePassword), crypto, true),
                InterchangeExporter.preview(rows, format),
            )
            InterchangeFormat.KEEPASS_KDBX ->
                InterchangeExporter.exportKeePassKdbx(rows, requireNotNull(archivePassword), crypto, true)
            else -> InterchangeExporter.exportWithWarnings(rows, format, PlaintextExportAuthorization(true, true))
        }
        try {
            writeExport(format, result.bytes)
            return result.warnings
        } finally {
            result.bytes.fill(0)
        }
    }

    private suspend fun exportRows(includeAttachmentContent: Boolean): List<InterchangeItem> {
        session.requireCurrent()
        val inventory = backend.read()
        try {
            val paths = destinationFolders(inventory.folders).associate { it.sourceId to it.path }
            val labels = inventory.tags.associate { it.id to it.name }
            var remaining = MAX_INTERCHANGE_BYTES
            return inventory.items.map { item ->
                val linkedFiles = typedFiles.list(item.id).filter {
                    it.availability == com.passvault.core.domain.model.AttachmentAvailability.AVAILABLE
                }.map { attachment ->
                    val content = if (includeAttachmentContent) {
                        check(attachment.sizeBytes in 0..remaining)
                        remaining -= attachment.sizeBytes
                        attachmentData(item, attachment)
                    } else ""
                    InterchangeAttachment(attachment.fileName, content, attachment.mimeType)
                }
                item.exportItem(item.folder?.let { paths[it.value] }).copy(
                    tags = item.tags.mapNotNull(labels::get),
                    attachments = linkedFiles,
                )
            }
        } finally {
            inventory.items.forEach(VaultItem::clearSensitiveValues)
        }
    }

    private suspend fun attachmentData(item: VaultItem, attachment: AttachmentMetadata): String {
        val content = Buffer()
        val sink = object : AttachmentContentSink {
            override suspend fun write(buffer: ByteArray, byteCount: Int) {
                check(content.size + byteCount <= attachment.sizeBytes)
                content.write(buffer, 0, byteCount)
            }

            override suspend fun commit() = Unit
            override suspend fun abort() = content.clear()
        }
        try {
            attachments.copyContentTo(item.id, attachment.id, sink).getOrThrow()
            val bytes = content.readByteArray()
            return try { Base64.encode(bytes) } finally { bytes.fill(0) }
        } finally {
            content.clear()
        }
    }

    private suspend fun writeExport(format: InterchangeFormat, bytes: ByteArray) {
        val (extension, mimeType) = format.outputType()
        val metadata = AttachmentMetadata(
            AttachmentId("migration-export"), "passvault-export.$extension", mimeType,
            bytes.size.toLong(), Clock.System.now(),
        )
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
    }
}

private const val MAX_INTERCHANGE_BYTES = 8L * 1024 * 1024

private val LOSSLESS_FORMATS = setOf(
    InterchangeFormat.PASSVAULT_JSON, InterchangeFormat.GENERIC_JSON, InterchangeFormat.GENERIC_CSV,
    InterchangeFormat.PASSVAULT_ENCRYPTED_CSV, InterchangeFormat.KEEPASS_XML, InterchangeFormat.KEEPASS_KDBX,
    InterchangeFormat.ONEPASSWORD_1PUX,
)

private fun InterchangeFormat.outputType() = when (this) {
    InterchangeFormat.KEEPASS_XML -> "xml" to "application/xml"
    InterchangeFormat.KEEPASS_KDBX -> "kdbx" to "application/octet-stream"
    InterchangeFormat.PASSVAULT_ENCRYPTED_CSV -> "pvcsv" to "application/octet-stream"
    InterchangeFormat.ONEPASSWORD_1PUX -> "1pux" to "application/zip"
    InterchangeFormat.GENERIC_JSON, InterchangeFormat.PASSVAULT_JSON, InterchangeFormat.BITWARDEN_JSON ->
        "json" to "application/json"
    else -> "csv" to "text/csv"
}

internal fun VaultItem.exportItem(path: String?): InterchangeItem {
    val common = InterchangeItem(
        title.toStringUnsafe(), type = body.type.importType(), folder = path, notes = notes?.toStringUnsafe(),
        favorite = favorite, expiresAt = expiresAt, sourceItemId = id.value, customFields = fields.map {
            InterchangeCustomField(it.name, it.value.toStringUnsafe(), it.isSecret)
        },
        metadata = buildJsonObject {
            put(PAYLOAD_METADATA, buildJsonObject {
                body.editableFields().forEach { field -> put(field.key, field.value) }
                val template = body as? ItemPayload.CustomTemplate
                if (template != null) {
                    put("templateId", template.templateId)
                    put("templateRevision", template.templateRevision)
                }
            })
        },
    )
    return when (val payload = body) {
        is ItemPayload.Login -> common.copy(
            urls = payload.urls.map { it.toStringUnsafe() }, username = payload.username?.toStringUnsafe(),
            password = payload.password?.toStringUnsafe(), totp = payload.otp?.exportSecret(),
        )
        is ItemPayload.SecureNote -> common.copy(notes = common.notes ?: payload.text.toStringUnsafe())
        is ItemPayload.CreditCard -> common.copy(card = payload.card.exportCard())
        is ItemPayload.DebitCard -> common.copy(card = payload.card.exportCard())
        is ItemPayload.Identity -> common.copy(identity = buildJsonObject {
            payload.fullName?.let { put("firstName", it.toStringUnsafe()) }
            payload.email?.let { put("email", it.toStringUnsafe()) }
            payload.phone?.let { put("phone", it.toStringUnsafe()) }
            payload.address?.let { put("address1", it.toStringUnsafe()) }
        })
        else -> common
    }
}

private fun com.passvault.core.domain.item.CardDetails.exportCard() = buildJsonObject {
    holder?.let { put("cardholderName", it.toStringUnsafe()) }
    number?.let { put("number", it.toStringUnsafe()) }
    month?.let { put("expMonth", it.toString()) }
    year?.let { put("expYear", it.toString()) }
    cvv?.let { put("code", it.toStringUnsafe()) }
    issuer?.let { put("brand", it.toStringUnsafe()) }
}

internal const val PAYLOAD_METADATA = "passvaultPayloadV1"

internal fun TotpConfiguration.exportSecret(): String {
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
