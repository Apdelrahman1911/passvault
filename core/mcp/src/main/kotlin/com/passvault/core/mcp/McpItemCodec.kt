package com.passvault.core.mcp

import com.passvault.core.database.item.VaultItemSummary
import com.passvault.core.domain.item.CardDetails
import com.passvault.core.domain.item.ItemPayload
import com.passvault.core.domain.item.RecoveryCode
import com.passvault.core.domain.item.VaultItem
import com.passvault.core.domain.item.VaultItemType
import com.passvault.core.domain.model.AttachmentId
import com.passvault.core.domain.model.AttachmentMetadata
import com.passvault.core.domain.model.CredentialId
import com.passvault.core.domain.model.CustomField
import com.passvault.core.domain.model.CustomFieldId
import com.passvault.core.domain.model.FolderId
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.domain.model.TagId
import com.passvault.core.domain.model.TotpAlgorithm
import com.passvault.core.domain.model.TotpConfiguration
import com.passvault.core.otp.StandardTotpService
import com.passvault.core.otp.TotpParseResult
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.util.UUID
import kotlin.time.Instant

/**
 * Bidirectional JSON codec between MCP tool payloads and PassVault's 18 [VaultItemType] models.
 */
@Suppress("TooManyFunctions") // Structured codec covering all 18 PassVault secret types.
internal object McpItemCodec {

    fun summaryToJson(summary: VaultItemSummary): JsonObject = buildJsonObject {
        put("id", summary.id.value)
        put("revision", summary.revision)
        put("type", summary.type.name)
        put("title", summary.title)
        summary.folder?.let { put("folderId", it.value) }
        put("tags", buildJsonArray { summary.tags.sortedBy { it.value }.forEach { add(JsonPrimitive(it.value)) } })
        put("favorite", summary.favorite)
        put("createdAt", summary.createdAt)
        put("updatedAt", summary.updatedAt)
        summary.lastUsedAt?.let { put("lastUsedAt", it) }
        summary.expiresAt?.let { put("expiresAt", it) }
        summary.deletedAt?.let { put("deletedAt", it) }
        summary.trashPurgeAt?.let { put("trashPurgeAt", it) }
    }

    fun detailToJson(
        item: VaultItem,
        attachments: List<AttachmentMetadata>,
        revisions: List<String>? = null,
    ): JsonObject = buildJsonObject {
        put("id", item.id.value)
        put("revision", item.revision)
        put("type", item.body.type.name)
        put("title", item.title.toStringUnsafe())
        put("data", payloadToJson(item.body))
        item.notes?.let { put("notes", it.toStringUnsafe()) }
        put("customFields", buildJsonArray {
            item.fields.forEach { field ->
                add(buildJsonObject {
                    put("id", field.id.value)
                    put("name", field.name)
                    put("value", field.value.toStringUnsafe())
                    put("isSecret", field.isSecret)
                })
            }
        })
        item.folder?.let { put("folderId", it.value) }
        put("tags", buildJsonArray { item.tags.sortedBy { it.value }.forEach { add(JsonPrimitive(it.value)) } })
        put("favorite", item.favorite)
        put("attachments", buildJsonArray {
            attachments.forEach { att ->
                add(buildJsonObject {
                    put("id", att.id.value)
                    put("fileName", att.fileName)
                    put("mimeType", att.mimeType)
                    put("sizeBytes", att.sizeBytes)
                    put("createdAt", att.createdAt.toEpochMilliseconds())
                })
            }
        })
        put("createdAt", item.createdAt)
        put("updatedAt", item.updatedAt)
        item.lastUsedAt?.let { put("lastUsedAt", it) }
        item.expiresAt?.let { put("expiresAt", it) }
        revisions?.let { list ->
            put("revisions", buildJsonArray { list.forEach { add(JsonPrimitive(it)) } })
        }
    }

    fun buildNewItem(
        args: JsonObject,
        totpService: StandardTotpService,
        forcedFolderId: String?,
    ): VaultItem {
        val typeName = args.requiredString("type").uppercase()
        val type = runCatching { VaultItemType.valueOf(typeName) }.getOrElse {
            throw IllegalArgumentException("Unsupported item type: $typeName")
        }
        val title = SensitiveText.from(args.requiredString("title"))
        val data = args["data"]?.jsonObject ?: JsonObject(emptyMap())
        val payload = parsePayload(type, data, totpService)
        val notes = args.optionalString("notes")?.let(SensitiveText::from)
        val fields = parseCustomFields(args["customFields"]?.jsonArray)
        val requestedFolder = args.optionalString("folderId")
        if (forcedFolderId != null && requestedFolder != null && requestedFolder != forcedFolderId) {
            throw McpAuthException.FolderOutOfScope()
        }
        val folder = (requestedFolder ?: forcedFolderId)?.let(::FolderId)
        val tags = args["tags"]?.jsonArray?.map { TagId(it.jsonPrimitive.content) }?.toSet().orEmpty()
        val favorite = args["favorite"]?.jsonPrimitive?.booleanOrNull ?: false
        val expiresAt = args["expiresAt"]?.jsonPrimitive?.longOrNull
        return VaultItem(
            id = CredentialId(""),
            revision = "",
            title = title,
            body = payload,
            notes = notes,
            fields = fields,
            folder = folder,
            tags = tags,
            favorite = favorite,
            createdAt = 0L,
            updatedAt = 0L,
            expiresAt = expiresAt,
        )
    }

    fun buildUpdatedItem(
        existing: VaultItem,
        args: JsonObject,
        totpService: StandardTotpService,
        forcedFolderId: String?,
    ): VaultItem {
        val title = args.optionalString("title")?.let(SensitiveText::from) ?: cloneSensitive(existing.title)
        val dataObj = args["data"]?.jsonObject
        val payload = if (dataObj != null) {
            parsePayload(existing.body.type, dataObj, totpService)
        } else {
            parsePayload(existing.body.type, payloadToJson(existing.body), totpService)
        }
        val notes = if ("notes" in args) {
            args.optionalString("notes")?.let(SensitiveText::from)
        } else {
            existing.notes?.let(::cloneSensitive)
        }
        val fields = if ("customFields" in args) {
            parseCustomFields(args["customFields"]?.jsonArray)
        } else {
            existing.fields.map { it.copy(value = cloneSensitive(it.value)) }
        }
        val folder = if ("folderId" in args) {
            val next = args.optionalString("folderId")
            if (forcedFolderId != null && next != forcedFolderId) throw McpAuthException.FolderOutOfScope()
            next?.let(::FolderId)
        } else {
            existing.folder
        }
        val tags = if ("tags" in args) {
            args["tags"]?.jsonArray?.map { TagId(it.jsonPrimitive.content) }?.toSet().orEmpty()
        } else {
            existing.tags
        }
        val favorite = args["favorite"]?.jsonPrimitive?.booleanOrNull ?: existing.favorite
        val expiresAt = if ("expiresAt" in args) args["expiresAt"]?.jsonPrimitive?.longOrNull else existing.expiresAt
        return existing.copy(
            title = title,
            body = payload,
            notes = notes,
            fields = fields,
            folder = folder,
            tags = tags,
            favorite = favorite,
            expiresAt = expiresAt,
        )
    }

    @Suppress("CyclomaticComplexMethod", "LongMethod")
    fun extractSecretField(item: VaultItem, fieldName: String): CharArray? {
        val key = fieldName.trim().lowercase()
        val builtIn: SensitiveText? = when (val body = item.body) {
            is ItemPayload.Login -> when (key) {
                "username" -> body.username
                "email" -> body.email
                "password" -> body.password
                "url" -> body.urls.firstOrNull()
                "totp_secret" -> body.otp?.secret
                else -> null
            }
            is ItemPayload.CreditCard -> extractCardField(body.card, key)
            is ItemPayload.DebitCard -> extractCardField(body.card, key)
            is ItemPayload.SecureNote -> if (key == "text" || key == "notes") body.text else null
            is ItemPayload.ApiKey -> when (key) {
                "service" -> body.service
                "key", "api_key", "token", "password" -> body.key
                "endpoint", "url" -> body.endpoint
                else -> null
            }
            is ItemPayload.SshKey -> when (key) {
                "public_key", "publickey" -> body.publicKey
                "private_key", "privatekey" -> body.privateKey
                "passphrase", "password" -> body.passphrase
                else -> null
            }
            is ItemPayload.DatabaseCredential -> when (key) {
                "engine" -> body.engine
                "host" -> body.host
                "database" -> body.database
                "user", "username" -> body.user
                "password" -> body.password
                "uri", "url" -> body.uri
                else -> null
            }
            is ItemPayload.ServerCredential -> when (key) {
                "host" -> body.host
                "protocol" -> body.protocol
                "user", "username" -> body.user
                "password" -> body.password
                else -> null
            }
            is ItemPayload.WiFiCredential -> when (key) {
                "ssid" -> body.ssid
                "identity", "username" -> body.identity
                "password" -> body.password
                else -> null
            }
            is ItemPayload.LicenseKey -> when (key) {
                "product" -> body.product
                "license", "key" -> body.license
                "owner" -> body.owner
                else -> null
            }
            is ItemPayload.Certificate -> when (key) {
                "chain_pem", "chainpem" -> body.chainPem
                "private_pem", "privatepem" -> body.privatePem
                else -> null
            }
            is ItemPayload.BankAccount -> when (key) {
                "account" -> body.account
                "routing" -> body.routing
                "iban" -> body.iban
                "bic" -> body.bic
                else -> null
            }
            is ItemPayload.Identity -> when (key) {
                "fullname", "full_name" -> body.fullName
                "email" -> body.email
                "phone" -> body.phone
                "national_id", "nationalid" -> body.nationalId
                else -> null
            }
            is ItemPayload.Passport -> if (key == "number") body.number else null
            is ItemPayload.DriversLicense -> if (key == "number") body.number else null
            is ItemPayload.RecoveryCodes -> body.codes.firstOrNull { it.usedAt == null }?.value
            is ItemPayload.EncryptedFile, is ItemPayload.CustomTemplate -> null
        }
        val notesMatch = if (key == "notes") item.notes else null
        val match = builtIn
            ?: notesMatch
            ?: item.fields.firstOrNull { it.name.equals(fieldName, ignoreCase = true) }?.value
        return match?.expose()
    }

    private fun extractCardField(card: CardDetails, key: String): SensitiveText? = when (key) {
        "holder" -> card.holder
        "number" -> card.number
        "cvv" -> card.cvv
        "pin" -> card.pin
        "issuer" -> card.issuer
        else -> null
    }

    @Suppress("CyclomaticComplexMethod", "LongMethod")
    private fun payloadToJson(body: ItemPayload): JsonObject = when (body) {
        is ItemPayload.Login -> buildJsonObject {
            body.username?.let { put("username", it.toStringUnsafe()) }
            body.email?.let { put("email", it.toStringUnsafe()) }
            body.password?.let { put("password", it.toStringUnsafe()) }
            put("urls", buildJsonArray { body.urls.forEach { add(JsonPrimitive(it.toStringUnsafe())) } })
            body.otp?.let { otp ->
                put("totp", buildJsonObject {
                    put("secret", otp.secret.toStringUnsafe())
                    otp.issuer?.let { put("issuer", it) }
                    otp.accountName?.let { put("accountName", it) }
                    put("algorithm", otp.algorithm.name)
                    put("digits", otp.digits)
                    put("periodSeconds", otp.periodSeconds)
                })
            }
        }
        is ItemPayload.CreditCard -> cardToJson(body.card)
        is ItemPayload.DebitCard -> cardToJson(body.card)
        is ItemPayload.SecureNote -> buildJsonObject { put("text", body.text.toStringUnsafe()) }
        is ItemPayload.Identity -> buildJsonObject {
            body.fullName?.let { put("fullName", it.toStringUnsafe()) }
            body.address?.let { put("address", it.toStringUnsafe()) }
            body.email?.let { put("email", it.toStringUnsafe()) }
            body.phone?.let { put("phone", it.toStringUnsafe()) }
            body.nationalId?.let { put("nationalId", it.toStringUnsafe()) }
        }
        is ItemPayload.Passport -> buildJsonObject {
            body.holder?.let { put("holder", it.toStringUnsafe()) }
            body.number?.let { put("number", it.toStringUnsafe()) }
            body.country?.let { put("country", it.toStringUnsafe()) }
            body.issued?.let { put("issued", it.toStringUnsafe()) }
            body.birthDate?.let { put("birthDate", it.toStringUnsafe()) }
        }
        is ItemPayload.DriversLicense -> buildJsonObject {
            body.holder?.let { put("holder", it.toStringUnsafe()) }
            body.number?.let { put("number", it.toStringUnsafe()) }
            body.jurisdiction?.let { put("jurisdiction", it.toStringUnsafe()) }
            put("classes", buildJsonArray { body.classes.forEach { add(JsonPrimitive(it.toStringUnsafe())) } })
        }
        is ItemPayload.SshKey -> buildJsonObject {
            body.publicKey?.let { put("publicKey", it.toStringUnsafe()) }
            body.privateKey?.let { put("privateKey", it.toStringUnsafe()) }
            body.hardwareRef?.let { put("hardwareRef", it.toStringUnsafe()) }
            body.passphrase?.let { put("passphrase", it.toStringUnsafe()) }
        }
        is ItemPayload.ApiKey -> buildJsonObject {
            body.service?.let { put("service", it.toStringUnsafe()) }
            body.key?.let { put("key", it.toStringUnsafe()) }
            body.endpoint?.let { put("endpoint", it.toStringUnsafe()) }
            put("scopes", buildJsonArray { body.scopes.forEach { add(JsonPrimitive(it.toStringUnsafe())) } })
        }
        is ItemPayload.WiFiCredential -> buildJsonObject {
            body.ssid?.let { put("ssid", it.toStringUnsafe()) }
            body.security?.let { put("security", it.toStringUnsafe()) }
            body.identity?.let { put("identity", it.toStringUnsafe()) }
            body.password?.let { put("password", it.toStringUnsafe()) }
            body.hidden?.let { put("hidden", it) }
        }
        is ItemPayload.DatabaseCredential -> buildJsonObject {
            body.engine?.let { put("engine", it.toStringUnsafe()) }
            body.host?.let { put("host", it.toStringUnsafe()) }
            body.port?.let { put("port", it) }
            body.database?.let { put("database", it.toStringUnsafe()) }
            body.user?.let { put("user", it.toStringUnsafe()) }
            body.password?.let { put("password", it.toStringUnsafe()) }
            body.uri?.let { put("uri", it.toStringUnsafe()) }
        }
        is ItemPayload.ServerCredential -> buildJsonObject {
            body.host?.let { put("host", it.toStringUnsafe()) }
            body.port?.let { put("port", it) }
            body.protocol?.let { put("protocol", it.toStringUnsafe()) }
            body.user?.let { put("user", it.toStringUnsafe()) }
            body.password?.let { put("password", it.toStringUnsafe()) }
            body.sshItem?.let { put("sshItem", it.value) }
        }
        is ItemPayload.LicenseKey -> buildJsonObject {
            body.product?.let { put("product", it.toStringUnsafe()) }
            body.license?.let { put("license", it.toStringUnsafe()) }
            body.owner?.let { put("owner", it.toStringUnsafe()) }
            body.seats?.let { put("seats", it) }
        }
        is ItemPayload.RecoveryCodes -> buildJsonObject {
            body.service?.let { put("service", it.toStringUnsafe()) }
            put("codes", buildJsonArray {
                body.codes.forEach { rc ->
                    add(buildJsonObject {
                        put("value", rc.value.toStringUnsafe())
                        rc.usedAt?.let { put("usedAt", it.toEpochMilliseconds()) }
                    })
                }
            })
        }
        is ItemPayload.BankAccount -> buildJsonObject {
            body.holder?.let { put("holder", it.toStringUnsafe()) }
            body.bank?.let { put("bank", it.toStringUnsafe()) }
            body.account?.let { put("account", it.toStringUnsafe()) }
            body.routing?.let { put("routing", it.toStringUnsafe()) }
            body.iban?.let { put("iban", it.toStringUnsafe()) }
            body.bic?.let { put("bic", it.toStringUnsafe()) }
        }
        is ItemPayload.EncryptedFile -> buildJsonObject {
            put("files", buildJsonArray { body.files.forEach { add(JsonPrimitive(it.value)) } })
        }
        is ItemPayload.Certificate -> buildJsonObject {
            body.chainPem?.let { put("chainPem", it.toStringUnsafe()) }
            body.privatePem?.let { put("privatePem", it.toStringUnsafe()) }
            body.hardwareRef?.let { put("hardwareRef", it.toStringUnsafe()) }
            body.issuer?.let { put("issuer", it.toStringUnsafe()) }
            body.serial?.let { put("serial", it.toStringUnsafe()) }
        }
        is ItemPayload.CustomTemplate -> buildJsonObject {
            put("templateId", body.templateId)
            put("templateRevision", body.templateRevision)
        }
    }

    private fun cardToJson(card: CardDetails): JsonObject = buildJsonObject {
        card.holder?.let { put("holder", it.toStringUnsafe()) }
        card.number?.let { put("number", it.toStringUnsafe()) }
        card.month?.let { put("month", it) }
        card.year?.let { put("year", it) }
        card.cvv?.let { put("cvv", it.toStringUnsafe()) }
        card.pin?.let { put("pin", it.toStringUnsafe()) }
        card.issuer?.let { put("issuer", it.toStringUnsafe()) }
    }

    @Suppress("CyclomaticComplexMethod", "LongMethod")
    private fun parsePayload(
        type: VaultItemType,
        data: JsonObject,
        totpService: StandardTotpService,
    ): ItemPayload = when (type) {
        VaultItemType.LOGIN -> ItemPayload.Login(
            username = data.optSensitive("username"),
            email = data.optSensitive("email"),
            password = data.optSensitive("password"),
            urls = data.sensitiveList("urls"),
            otp = parseTotp(data, totpService),
        )
        VaultItemType.CREDIT_CARD -> ItemPayload.CreditCard(parseCard(data))
        VaultItemType.DEBIT_CARD -> ItemPayload.DebitCard(parseCard(data))
        VaultItemType.SECURE_NOTE -> ItemPayload.SecureNote(
            text = SensitiveText.from(data.optionalString("text").orEmpty()),
        )
        VaultItemType.IDENTITY -> ItemPayload.Identity(
            fullName = data.optSensitive("fullName"),
            address = data.optSensitive("address"),
            email = data.optSensitive("email"),
            phone = data.optSensitive("phone"),
            nationalId = data.optSensitive("nationalId"),
        )
        VaultItemType.PASSPORT -> ItemPayload.Passport(
            holder = data.optSensitive("holder"),
            number = data.optSensitive("number"),
            country = data.optSensitive("country"),
            issued = data.optSensitive("issued"),
            birthDate = data.optSensitive("birthDate"),
        )
        VaultItemType.DRIVERS_LICENSE -> ItemPayload.DriversLicense(
            holder = data.optSensitive("holder"),
            number = data.optSensitive("number"),
            jurisdiction = data.optSensitive("jurisdiction"),
            classes = data.sensitiveList("classes"),
        )
        VaultItemType.SSH_KEY -> ItemPayload.SshKey(
            publicKey = data.optSensitive("publicKey"),
            privateKey = data.optSensitive("privateKey"),
            hardwareRef = data.optSensitive("hardwareRef"),
            passphrase = data.optSensitive("passphrase"),
        )
        VaultItemType.API_KEY -> ItemPayload.ApiKey(
            service = data.optSensitive("service"),
            key = data.optSensitive("key"),
            endpoint = data.optSensitive("endpoint"),
            scopes = data.sensitiveList("scopes"),
        )
        VaultItemType.WIFI_CREDENTIAL -> ItemPayload.WiFiCredential(
            ssid = data.optSensitive("ssid"),
            security = data.optSensitive("security"),
            identity = data.optSensitive("identity"),
            password = data.optSensitive("password"),
            hidden = data["hidden"]?.jsonPrimitive?.booleanOrNull,
        )
        VaultItemType.DATABASE_CREDENTIAL -> ItemPayload.DatabaseCredential(
            engine = data.optSensitive("engine"),
            host = data.optSensitive("host"),
            port = data["port"]?.jsonPrimitive?.intOrNull,
            database = data.optSensitive("database"),
            user = data.optSensitive("user"),
            password = data.optSensitive("password"),
            uri = data.optSensitive("uri"),
        )
        VaultItemType.SERVER_CREDENTIAL -> ItemPayload.ServerCredential(
            host = data.optSensitive("host"),
            port = data["port"]?.jsonPrimitive?.intOrNull,
            protocol = data.optSensitive("protocol"),
            user = data.optSensitive("user"),
            password = data.optSensitive("password"),
            sshItem = data.optionalString("sshItem")?.let(::CredentialId),
        )
        VaultItemType.LICENSE_KEY -> ItemPayload.LicenseKey(
            product = data.optSensitive("product"),
            license = data.optSensitive("license"),
            owner = data.optSensitive("owner"),
            seats = data["seats"]?.jsonPrimitive?.intOrNull,
        )
        VaultItemType.RECOVERY_CODES -> ItemPayload.RecoveryCodes(
            service = data.optSensitive("service"),
            codes = parseRecoveryCodes(data["codes"]?.jsonArray),
        )
        VaultItemType.BANK_ACCOUNT -> ItemPayload.BankAccount(
            holder = data.optSensitive("holder"),
            bank = data.optSensitive("bank"),
            account = data.optSensitive("account"),
            routing = data.optSensitive("routing"),
            iban = data.optSensitive("iban"),
            bic = data.optSensitive("bic"),
        )
        VaultItemType.ENCRYPTED_FILE -> ItemPayload.EncryptedFile(
            files = data["files"]?.jsonArray?.map { AttachmentId(it.jsonPrimitive.content) }.orEmpty(),
        )
        VaultItemType.CERTIFICATE -> ItemPayload.Certificate(
            chainPem = data.optSensitive("chainPem"),
            privatePem = data.optSensitive("privatePem"),
            hardwareRef = data.optSensitive("hardwareRef"),
            issuer = data.optSensitive("issuer"),
            serial = data.optSensitive("serial"),
        )
        VaultItemType.CUSTOM_TEMPLATE -> ItemPayload.CustomTemplate(
            templateId = data.requiredString("templateId"),
            templateRevision = data.requiredString("templateRevision"),
        )
    }

    private fun parseCard(data: JsonObject): CardDetails = CardDetails(
        holder = data.optSensitive("holder"),
        number = data.optSensitive("number"),
        month = data["month"]?.jsonPrimitive?.intOrNull,
        year = data["year"]?.jsonPrimitive?.intOrNull,
        cvv = data.optSensitive("cvv"),
        pin = data.optSensitive("pin"),
        issuer = data.optSensitive("issuer"),
    )

    private fun parseRecoveryCodes(array: JsonArray?): List<RecoveryCode> = array.orEmpty().map { el ->
        when (el) {
            is JsonPrimitive -> RecoveryCode(SensitiveText.from(el.content), null)
            is JsonObject -> RecoveryCode(
                value = SensitiveText.from(el.requiredString("value")),
                usedAt = el["usedAt"]?.jsonPrimitive?.longOrNull?.let(Instant::fromEpochMilliseconds),
            )
            else -> throw IllegalArgumentException("Invalid recovery code entry")
        }
    }

    private fun parseTotp(data: JsonObject, totpService: StandardTotpService): TotpConfiguration? {
        val uri = data.optionalString("totpUri")
        val obj = data["totp"]?.jsonObject
        val secret = obj?.optionalString("secret")
        return when {
            uri != null -> requireNotNull((totpService.parse(uri) as? TotpParseResult.Success)?.configuration) {
                "Invalid TOTP URI"
            }
            secret != null -> {
                val base = requireNotNull((totpService.parse(secret) as? TotpParseResult.Success)?.configuration) {
                    "Invalid TOTP secret"
                }
                val algorithm = obj.optionalString("algorithm")?.let { raw ->
                    requireNotNull(TotpAlgorithm.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }) {
                        "Unsupported TOTP algorithm: $raw"
                    }
                } ?: base.algorithm
                base.copy(
                    issuer = obj.optionalString("issuer") ?: base.issuer,
                    accountName = obj.optionalString("accountName") ?: base.accountName,
                    algorithm = algorithm,
                    digits = obj["digits"]?.jsonPrimitive?.intOrNull ?: base.digits,
                    periodSeconds = obj["periodSeconds"]?.jsonPrimitive?.intOrNull ?: base.periodSeconds,
                )
            }
            else -> null
        }
    }

    private fun parseCustomFields(array: JsonArray?): List<CustomField> = array.orEmpty().map { el ->
        val obj = el.jsonObject
        CustomField(
            id = CustomFieldId(obj.optionalString("id") ?: UUID.randomUUID().toString()),
            name = obj.requiredString("name"),
            value = SensitiveText.from(obj.optionalString("value").orEmpty()),
            isSecret = obj["isSecret"]?.jsonPrimitive?.booleanOrNull ?: true,
        )
    }

    private fun cloneSensitive(text: SensitiveText): SensitiveText =
        text.withExposed { chars -> SensitiveText.from(chars) }

    private fun JsonObject.requiredString(key: String): String =
        this[key]?.jsonPrimitive?.content?.takeIf { it.isNotEmpty() }
            ?: throw IllegalArgumentException("Missing required field: $key")

    private fun JsonObject.optionalString(key: String): String? =
        this[key]?.let { el ->
            if (el is JsonPrimitive && !el.isString && el.content == "null") null else el.jsonPrimitive.content
        }

    private fun JsonObject.optSensitive(key: String): SensitiveText? =
        optionalString(key)?.let(SensitiveText::from)

    private fun JsonObject.sensitiveList(key: String): List<SensitiveText> =
        this[key]?.jsonArray?.map { SensitiveText.from(it.jsonPrimitive.content) }.orEmpty()
}
