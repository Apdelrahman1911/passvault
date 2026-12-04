package com.passvault.core.interchange

import com.passvault.core.crypto.CryptoEngine

import com.passvault.core.interchange.model.ImportPlan
import com.passvault.core.interchange.model.InterchangeFormat
import kotlinx.serialization.json.Json
import okio.Source
import kotlinx.serialization.json.JsonObject

internal const val MAX_BYTES = 8 * 1024 * 1024

internal fun ByteArray.prefix(vararg bytes: Int) = size >= bytes.size && bytes.indices.all {
    (this[it].toInt() and 255) == bytes[it]
}

internal fun boundedJson(text: String): kotlinx.serialization.json.JsonElement {
    var quoted = false
    var escaped = false
    var depth = 0
    var tokens = 0
    for (c in text) {
        if (escaped) escaped = false
        else if (quoted && c == '\\') escaped = true
        else if (c == '"') quoted = !quoted
        else if (!quoted) {
            when (c) {
                '[', '{' -> require(++depth <= 64)
                ']', '}' -> depth--
                ',', ':' -> require(++tokens <= 500_000)
            }
        }
    }
    return Json.parseToJsonElement(text)
}

// Deserializers may include reads of protected values in their exception messages.
@Suppress("TooGenericExceptionCaught", "SwallowedException")
private inline fun <T> withRedactedErrors(block: () -> T): T = try {
    block()
} catch (failure: Exception) {
    throw IllegalArgumentException("Invalid or unsupported import, or incorrect credentials")
}

object FormatDetector {
    fun detect(bytes: ByteArray, filename: String = ""): InterchangeFormat = withRedactedErrors {
        require(bytes.size <= MAX_BYTES)
        when {
            EncryptedCsv.matches(bytes) -> InterchangeFormat.PASSVAULT_ENCRYPTED_CSV
            bytes.prefix(3, 217, 162, 154) || filename.endsWith(".kdbx", true) -> InterchangeFormat.KEEPASS_KDBX
            bytes.prefix(80, 75, 3, 4) -> InterchangeFormat.ONEPASSWORD_1PUX
            bytes.prefix(80, 86, 66, 65, 67, 75) -> InterchangeFormat.PASSVAULT_ENCRYPTED_BACKUP
            else -> detectText(bytes.decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF"), filename)
        }
    }

    private fun detectText(text: String, filename: String): InterchangeFormat {
        val start = text.trimStart()
        return when {
            start.startsWith("<") -> InterchangeFormat.KEEPASS_XML
            start.startsWith("{") || start.startsWith("[") -> detectJson(start)
            else -> detectCsv(text, filename)
        }
    }

    private fun detectJson(start: String): InterchangeFormat {
        val root = boundedJson(start) as? JsonObject
        return when {
            root?.str("format") == "PassVaultInterchange" -> InterchangeFormat.PASSVAULT_JSON
            root?.str("format") == "PassVaultEncryptedJSON" || root?.containsKey("ciphertext") == true ->
                InterchangeFormat.PASSVAULT_ENCRYPTED_BACKUP
            root?.containsKey("encrypted") == true || root?.objects("items")?.firstOrNull()?.containsKey("login")
                == true -> InterchangeFormat.BITWARDEN_JSON
            else -> InterchangeFormat.GENERIC_JSON
        }
    }

    private fun detectCsv(text: String, filename: String): InterchangeFormat {
        val header = csvRows(text, ',').first()
        return when {
            "login_password" in header -> InterchangeFormat.BITWARDEN_CSV
            "Group" in header -> InterchangeFormat.KEEPASS_CSV
            "OTPAuth" in header && ("Url" in header || filename.contains("1password", true)) ->
                InterchangeFormat.ONEPASSWORD_CSV
            "OTPAuth" in header -> InterchangeFormat.APPLE_CSV
            "name" in header && "url" in header -> InterchangeFormat.GOOGLE_CSV
            else -> InterchangeFormat.GENERIC_CSV
        }
    }
}


object InterchangeImporter {
    suspend fun parseEncryptedCsv(
        bytes: ByteArray,
        password: ByteArray,
        crypto: CryptoEngine,
        mapping: CsvFieldMapping = CsvFieldMapping(),
    ): ImportPlan {
        val plain = EncryptedCsv.open(bytes, password, crypto)
        return try {
            parse(plain, format = InterchangeFormat.GENERIC_CSV, mapping = mapping)
        } finally {
            crypto.secureWipe(plain)
        }
    }

    /** Takes ownership of the source and enforces admission before materializing the bounded document. */
    fun parse(
        source: Source,
        filename: String = "",
        format: InterchangeFormat? = null,
        password: ByteArray? = null,
        mapping: GenericCsvColumnMapping = GenericCsvColumnMapping(),
    ): ImportPlan {
        val bytes = source.bounded(MAX_BYTES)
        return try {
            parse(bytes, filename, format, password, mapping)
        } finally {
            bytes.fill(0)
        }
    }

    fun parse(
        bytes: ByteArray,
        filename: String = "",
        format: InterchangeFormat? = null,
        password: ByteArray? = null,
        mapping: GenericCsvColumnMapping = GenericCsvColumnMapping(),
    ): ImportPlan = withRedactedErrors {
        require(bytes.size <= MAX_BYTES)
        val detected = format ?: when {
            EncryptedCsv.matches(bytes) -> InterchangeFormat.PASSVAULT_ENCRYPTED_CSV
            mapping != GenericCsvColumnMapping() -> InterchangeFormat.GENERIC_CSV
            else -> FormatDetector.detect(bytes, filename)
        }
        when (detected) {
            InterchangeFormat.KEEPASS_KDBX -> openKdbx(bytes, requireNotNull(password))
            InterchangeFormat.ONEPASSWORD_1PUX -> openArchive(bytes)
            InterchangeFormat.PASSVAULT_ENCRYPTED_BACKUP -> error("Use backup recovery")
            InterchangeFormat.PASSVAULT_ENCRYPTED_CSV -> error("Use parseEncryptedCsv")
            else -> parseText(bytes, detected, mapping)
        }
    }
}

private fun parseText(bytes: ByteArray, format: InterchangeFormat, mapping: CsvFieldMapping): ImportPlan {
    val text = bytes.decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF")
    return when (format) {
        InterchangeFormat.GENERIC_JSON -> genericJson(boundedJson(text))
        InterchangeFormat.PASSVAULT_JSON -> {
            val root = boundedJson(text) as JsonObject
            require(root.str("format") == "PassVaultInterchange" && root.str("version") == "1")
            genericJson(root)
        }
        InterchangeFormat.BITWARDEN_JSON -> bitwarden(boundedJson(text) as JsonObject)
        InterchangeFormat.KEEPASS_XML -> keepassXml(text)
        else -> csvImport(text, mapping)
    }
}
