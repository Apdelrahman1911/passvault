package com.passvault.shared.navigation.adapters

import com.passvault.core.designsystem.generated.resources.*
import com.passvault.core.domain.item.CardDetails
import com.passvault.core.domain.item.ItemPayload
import com.passvault.core.domain.item.RecoveryCode
import com.passvault.core.domain.item.VaultItemType
import com.passvault.core.domain.model.SensitiveText
import kotlin.time.Instant
import org.jetbrains.compose.resources.StringResource

internal val VaultItemType.label: StringResource get() = when (this) {
    VaultItemType.LOGIN -> Res.string.workspace_type_login
    VaultItemType.CREDIT_CARD -> Res.string.item_credit
    VaultItemType.DEBIT_CARD -> Res.string.item_debit
    VaultItemType.SECURE_NOTE -> Res.string.workspace_type_note
    VaultItemType.IDENTITY -> Res.string.workspace_type_identity
    VaultItemType.PASSPORT -> Res.string.workspace_type_passport
    VaultItemType.DRIVERS_LICENSE -> Res.string.workspace_type_driver
    VaultItemType.SSH_KEY -> Res.string.workspace_type_ssh
    VaultItemType.API_KEY -> Res.string.workspace_type_api
    VaultItemType.WIFI_CREDENTIAL -> Res.string.workspace_type_wifi
    VaultItemType.DATABASE_CREDENTIAL -> Res.string.workspace_type_database
    VaultItemType.SERVER_CREDENTIAL -> Res.string.workspace_type_server
    VaultItemType.LICENSE_KEY -> Res.string.workspace_type_license
    VaultItemType.RECOVERY_CODES -> Res.string.workspace_type_recovery
    VaultItemType.BANK_ACCOUNT -> Res.string.workspace_type_bank
    VaultItemType.ENCRYPTED_FILE -> Res.string.item_file
    VaultItemType.CERTIFICATE -> Res.string.item_certificate
    VaultItemType.CUSTOM_TEMPLATE -> Res.string.workspace_type_custom
}

// Keep the mapping exhaustive so new item types require an explicit field mapping.
@Suppress("CyclomaticComplexMethod")
internal fun VaultItemType.fields(): List<StringResource> = when (this) {
    VaultItemType.LOGIN -> listOf(Res.string.ui_username, Res.string.ui_password)
    VaultItemType.CREDIT_CARD -> listOf(Res.string.item_holder, Res.string.item_number, Res.string.item_cvv)
    VaultItemType.DEBIT_CARD -> listOf(Res.string.item_holder, Res.string.item_number, Res.string.item_cvv)
    VaultItemType.SECURE_NOTE -> listOf(Res.string.item_text)
    VaultItemType.IDENTITY -> listOf(Res.string.item_holder, Res.string.item_address, Res.string.ui_email)
    VaultItemType.PASSPORT -> listOf(Res.string.item_holder, Res.string.item_number, Res.string.item_country)
    VaultItemType.DRIVERS_LICENSE -> listOf(
        Res.string.item_holder, Res.string.item_number, Res.string.item_jurisdiction,
    )
    VaultItemType.SSH_KEY -> listOf(Res.string.item_public_key, Res.string.item_private_key, Res.string.item_passphrase)
    VaultItemType.API_KEY -> listOf(Res.string.item_service, Res.string.item_key, Res.string.item_endpoint)
    VaultItemType.WIFI_CREDENTIAL -> listOf(Res.string.item_ssid, Res.string.item_security, Res.string.ui_password)
    VaultItemType.DATABASE_CREDENTIAL -> listOf(
        Res.string.item_host, Res.string.item_database, Res.string.ui_username, Res.string.ui_password,
    )
    VaultItemType.SERVER_CREDENTIAL -> listOf(Res.string.item_host, Res.string.ui_username, Res.string.ui_password)
    VaultItemType.LICENSE_KEY -> listOf(Res.string.item_product, Res.string.item_key, Res.string.item_holder)
    VaultItemType.RECOVERY_CODES -> listOf(Res.string.item_service, Res.string.item_codes)
    VaultItemType.BANK_ACCOUNT -> listOf(
        Res.string.item_holder, Res.string.item_bank, Res.string.item_account, Res.string.item_iban,
    )
    VaultItemType.ENCRYPTED_FILE -> listOf()
    VaultItemType.CERTIFICATE -> listOf(Res.string.item_chain, Res.string.item_private_key, Res.string.item_issuer)
    VaultItemType.CUSTOM_TEMPLATE -> listOf(Res.string.item_template, Res.string.item_revision)
}

// Keep the mapping exhaustive so new item types require an explicit field mapping.
@Suppress("CyclomaticComplexMethod")
internal fun VaultItemType.payload(values: List<String>): ItemPayload {
    fun v(index: Int) = values[index].takeIf(String::isNotEmpty)?.let(SensitiveText::from)
    return when (this) {
        VaultItemType.LOGIN -> ItemPayload.Login(v(0), password = v(1), urls = emptyList())
        VaultItemType.CREDIT_CARD -> ItemPayload.CreditCard(CardDetails(v(0), v(1), null, null, v(2), null, null))
        VaultItemType.DEBIT_CARD -> ItemPayload.DebitCard(CardDetails(v(0), v(1), null, null, v(2), null, null))
        VaultItemType.SECURE_NOTE -> ItemPayload.SecureNote(SensitiveText.from(values[0]))
        VaultItemType.IDENTITY -> ItemPayload.Identity(v(0), v(1), v(2))
        VaultItemType.PASSPORT -> ItemPayload.Passport(v(0), v(1), v(2))
        VaultItemType.DRIVERS_LICENSE -> ItemPayload.DriversLicense(v(0), v(1), v(2), emptyList())
        VaultItemType.SSH_KEY -> ItemPayload.SshKey(v(0), v(1), passphrase = v(2))
        VaultItemType.API_KEY -> ItemPayload.ApiKey(v(0), v(1), v(2), emptyList())
        VaultItemType.WIFI_CREDENTIAL -> ItemPayload.WiFiCredential(v(0), v(1), password = v(2))
        VaultItemType.DATABASE_CREDENTIAL -> ItemPayload.DatabaseCredential(
            host = v(0), database = v(1), user = v(2), password = v(3),
        )
        VaultItemType.SERVER_CREDENTIAL -> ItemPayload.ServerCredential(host = v(0), user = v(1), password = v(2))
        VaultItemType.LICENSE_KEY -> ItemPayload.LicenseKey(v(0), v(1), v(2))
        VaultItemType.RECOVERY_CODES -> ItemPayload.RecoveryCodes(
            v(0), values[1].lines().filter(String::isNotBlank).map { RecoveryCode(SensitiveText.from(it), null) },
        )
        VaultItemType.BANK_ACCOUNT -> ItemPayload.BankAccount(v(0), v(1), v(2), iban = v(3))
        VaultItemType.ENCRYPTED_FILE -> error("Select an encrypted file source")
        VaultItemType.CERTIFICATE -> ItemPayload.Certificate(v(0), v(1), issuer = v(2))
        VaultItemType.CUSTOM_TEMPLATE -> error("Select a stored template revision")
    }
}

// Keep the mapping exhaustive so new item types require an explicit field mapping.
@Suppress("CyclomaticComplexMethod")
internal fun ItemPayload.displayValues(): List<String> = when (this) {
    is ItemPayload.Login -> listOf(username.displayText(), password.displayText())
    is ItemPayload.CreditCard -> listOf(card.holder.displayText(), card.number.displayText(), card.cvv.displayText())
    is ItemPayload.DebitCard -> listOf(card.holder.displayText(), card.number.displayText(), card.cvv.displayText())
    is ItemPayload.SecureNote -> listOf(text.toStringUnsafe())
    is ItemPayload.Identity -> listOf(fullName.displayText(), address.displayText(), email.displayText())
    is ItemPayload.Passport -> listOf(holder.displayText(), number.displayText(), country.displayText())
    is ItemPayload.DriversLicense -> listOf(holder.displayText(), number.displayText(), jurisdiction.displayText())
    is ItemPayload.SshKey -> listOf(publicKey.displayText(), privateKey.displayText(), passphrase.displayText())
    is ItemPayload.ApiKey -> listOf(service.displayText(), key.displayText(), endpoint.displayText())
    is ItemPayload.WiFiCredential -> listOf(ssid.displayText(), security.displayText(), password.displayText())
    is ItemPayload.DatabaseCredential -> listOf(
        host.displayText(), database.displayText(), user.displayText(), password.displayText(),
    )
    is ItemPayload.ServerCredential -> listOf(host.displayText(), user.displayText(), password.displayText())
    is ItemPayload.LicenseKey -> listOf(product.displayText(), license.displayText(), owner.displayText())
    is ItemPayload.RecoveryCodes -> listOf(
        service.displayText(), codes.joinToString("\n") { it.value.toStringUnsafe() },
    )
    is ItemPayload.BankAccount -> listOf(
        holder.displayText(), bank.displayText(), account.displayText(), iban.displayText(),
    )
    is ItemPayload.EncryptedFile -> listOf()
    is ItemPayload.Certificate -> listOf(chainPem.displayText(), privatePem.displayText(), issuer.displayText())
    is ItemPayload.CustomTemplate -> listOf(templateId, templateRevision)
}

private fun SensitiveText?.displayText() = this?.toStringUnsafe().orEmpty()

// Keep the positional import format above independent of the full editor projection.
internal fun VaultItemType.formFields(): List<PayloadField> {
    if (this == VaultItemType.ENCRYPTED_FILE || this == VaultItemType.CUSTOM_TEMPLATE) return emptyList()
    val empty = payload(List(fields().size) { "" })
    return try {
        empty.editableFields()
    } finally {
        empty.clear()
    }
}

internal fun VaultItemType.formPayload(
    edits: Map<String, String>,
    otp: com.passvault.core.otp.TotpService,
): ItemPayload {
    // A note is the only empty payload that owns a non-null secret.
    if (this == VaultItemType.SECURE_NOTE) return ItemPayload.SecureNote(SensitiveText.from(edits["text"].orEmpty()))
    return payload(List(fields().size) { "" }).withEditedFields(edits, otp)
}

internal val PayloadField.masked: Boolean
    get() = key in setOf(
        "password", "otp", "number", "cvv", "pin", "account", "iban", "privateKey", "privatePem",
        "hardwareRef", "passphrase", "key", "uri", "codes", "nationalId", "license",
    )

internal val PayloadField.range: IntRange?
    get() = when (key) {
        "port" -> 1..65535
        "month" -> 1..12
        "year" -> 1..9999
        "seats" -> 1..Int.MAX_VALUE
        else -> null
    }

internal fun PayloadField.valid(input: String): Boolean {
    val bounds = range ?: return true
    return input.isEmpty() || input.toIntOrNull()?.let { it in bounds } == true
}

internal fun PayloadField.formLabel(type: VaultItemType): StringResource = when (key) {
    "holder" -> if (type == VaultItemType.CREDIT_CARD || type == VaultItemType.DEBIT_CARD) {
        Res.string.typed_cardholder
    } else label
    "hidden" -> Res.string.typed_hidden
    "ssid" -> Res.string.typed_ssid
    "uri" -> Res.string.typed_uri
    "scopes" -> Res.string.typed_scopes
    else -> label
}

internal fun Long?.dateText(): String = this?.let {
    Instant.fromEpochMilliseconds(it).toString().substringBefore('T')
}.orEmpty()

internal fun Map<String, String>.formEdits(): Map<String, String> {
    val scopes = get("scopes") ?: return toMap()
    return this + ("scopes" to scopes.split(',', '،', '\n').joinToString("\n") { it.trim() })
}

internal fun List<PayloadField>.orderedFor(type: VaultItemType): List<PayloadField> {
    val order = when (type) {
        VaultItemType.WIFI_CREDENTIAL -> listOf("ssid", "security", "password", "identity", "hidden")
        VaultItemType.CERTIFICATE -> listOf("issuer", "serial", "chainPem", "privatePem", "hardwareRef")
        VaultItemType.SSH_KEY -> listOf("publicKey", "privateKey", "passphrase", "hardwareRef")
        VaultItemType.API_KEY -> listOf("service", "endpoint", "key", "scopes")
        VaultItemType.IDENTITY -> listOf("fullName", "email", "phone", "address", "nationalId")
        VaultItemType.PASSPORT -> listOf("holder", "country", "issued", "birthDate", "number")
        VaultItemType.DRIVERS_LICENSE -> listOf("holder", "jurisdiction", "classes", "number")
        VaultItemType.LICENSE_KEY -> listOf("product", "owner", "seats", "license")
        else -> emptyList()
    }
    return sortedBy { order.indexOf(it.key) }
}
