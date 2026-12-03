package com.passvault.core.interchange.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

enum class InterchangeFormat {
    BITWARDEN_JSON, BITWARDEN_CSV, ONEPASSWORD_1PUX, ONEPASSWORD_CSV, KEEPASS_KDBX, KEEPASS_XML,
    KEEPASS_CSV, GOOGLE_CSV, APPLE_CSV, GENERIC_CSV, GENERIC_JSON, PASSVAULT_ENCRYPTED_BACKUP,
    PASSVAULT_JSON, PASSVAULT_ENCRYPTED_CSV
}

@Serializable
enum class InterchangeItemType {
    Login, SecureNote, CreditCard, DebitCard, Identity, SshKey, ApiCredential, PasskeyMetadata, Passport,
    DriversLicense, WiFiCredential, DatabaseCredential, ServerCredential, LicenseKey, RecoveryCodes,
    BankAccount, EncryptedFile, Certificate, Custom
}

abstract class Sensitive {
    final override fun toString(): String = "[redacted]"
}

@Serializable
data class InterchangeCustomField(val name: String, val value: String, val hidden: Boolean = false) : Sensitive()

@Serializable
data class InterchangeAttachment(val name: String, val contentBase64: String, val mediaType: String? = null) :
    Sensitive()

typealias InterchangeRecord = InterchangeItem

@Serializable
data class InterchangeItem(
    val title: String,
    val type: InterchangeItemType = InterchangeItemType.Login,
    val urls: List<String> = emptyList(),
    val username: String? = null,
    val password: String? = null,
    val notes: String? = null,
    val totp: String? = null,
    val folder: String? = null,
    val favorite: Boolean = false,
    val customFields: List<InterchangeCustomField> = emptyList(),
    val card: JsonObject? = null,
    val identity: JsonObject? = null,
    val sourceItemId: String? = null,
    val sourceFolderId: String? = null,
    val uriMatch: List<Int?> = emptyList(),
    val reprompt: Int? = null,
    val metadata: JsonObject = JsonObject(emptyMap()),
    val tags: List<String> = emptyList(),
    val expiresAt: Long? = null,
    val attachments: List<InterchangeAttachment> = emptyList(),
) : Sensitive() {
    val folderPath: String? get() = folder
}

data class InterchangeFolder(val path: String, val sourceId: String? = null) : Sensitive()
data class InterchangeWarning(val code: String, val count: Int = 1, val ordinal: Int? = null)
enum class ConflictResolutionPolicy { SKIP, OVERWRITE, KEEP_BOTH }
data class DuplicateMatch(val ordinal: Int, val candidates: Int)
data class ImportPreview(
    val counts: Map<InterchangeItemType, Int>,
    val folderCount: Int,
    val duplicates: List<DuplicateMatch>,
    val warnings: List<InterchangeWarning>,
)
class ImportPlan(
    val items: List<InterchangeItem>,
    val folders: List<InterchangeFolder> = items.mapNotNull { it.folder }.distinct().map { InterchangeFolder(it) },
    val warnings: List<InterchangeWarning> = emptyList(),
) : Sensitive()

data class ImportResult(val created: Int, val updated: Int, val skipped: Int)

