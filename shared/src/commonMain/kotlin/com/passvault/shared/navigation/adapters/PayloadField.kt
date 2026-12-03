package com.passvault.shared.navigation.adapters

import com.passvault.core.designsystem.generated.resources.*
import com.passvault.core.domain.item.CardDetails
import com.passvault.core.domain.item.ItemPayload
import com.passvault.core.domain.item.RecoveryCode
import com.passvault.core.domain.model.CredentialId
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.domain.model.TotpConfiguration
import com.passvault.core.otp.TotpParseResult
import com.passvault.core.otp.TotpService
import com.passvault.shared.di.exportSecret
import org.jetbrains.compose.resources.StringResource

internal data class PayloadField(val key: String, val label: StringResource, val value: String) {
    override fun toString() = "PayloadField([REDACTED])"
}

internal fun ItemPayload.editableFields(): List<PayloadField> {
    val editor = PayloadEditor()
    editor.applyTo(this)
    return editor.fields
}

@Suppress("TooGenericExceptionCaught") // Ownership of allocated secrets transfers only after a complete edit.
internal fun ItemPayload.withEditedFields(values: Map<String, String>, otp: TotpService): ItemPayload {
    val editor = PayloadEditor(values, otp)
    return try {
        editor.applyTo(this)
    } catch (failure: Exception) {
        editor.clear()
        throw failure
    }
}

/** One traversal defines both the editable projection and its inverse. */
private class PayloadEditor(
    private val edits: Map<String, String>? = null,
    private val otpService: TotpService? = null,
) {
    val fields = mutableListOf<PayloadField>()
    private val allocated = mutableListOf<SensitiveText>()

    fun clear() = allocated.forEach(SensitiveText::clear)

    private fun field(key: String, label: StringResource, current: String?): String? {
        if (edits == null) fields += PayloadField(key, label, current.orEmpty())
        return edits?.get(key)?.takeIf { it != current.orEmpty() }
    }

    private fun newSecret(value: String) = SensitiveText.from(value).also { allocated += it }

    private fun secret(key: String, label: StringResource, value: SensitiveText?): SensitiveText? {
        val edit = field(key, label, value?.toStringUnsafe()) ?: return value
        return edit.takeIf(String::isNotEmpty)?.let(::newSecret)
    }

    private fun required(key: String, label: StringResource, value: SensitiveText) =
        field(key, label, value.toStringUnsafe())?.let(::newSecret) ?: value

    private fun strings(key: String, label: StringResource, value: List<SensitiveText>): List<SensitiveText> {
        val edit = field(key, label, value.joinToString("\n") { it.toStringUnsafe() }) ?: return value
        return edit.lines().filter(String::isNotEmpty).map(::newSecret)
    }

    private fun number(key: String, label: StringResource, value: Int?): Int? {
        val edit = field(key, label, value?.toString()) ?: return value
        return edit.takeIf(String::isNotEmpty)?.toInt()
    }

    private fun flag(key: String, label: StringResource, value: Boolean?): Boolean? {
        val edit = field(key, label, value?.toString()) ?: return value
        return edit.takeIf(String::isNotEmpty)?.toBooleanStrict()
    }

    private fun credential(key: String, label: StringResource, value: CredentialId?): CredentialId? {
        val edit = field(key, label, value?.value) ?: return value
        return edit.takeIf(String::isNotEmpty)?.let(::CredentialId)
    }

    private fun otp(key: String, label: StringResource, value: TotpConfiguration?): TotpConfiguration? {
        val edit = field(key, label, value?.exportSecret()) ?: return value
        return edit.takeIf(String::isNotEmpty)?.let {
            val parsed = requireNotNull(otpService).parse(it) as? TotpParseResult.Success
            requireNotNull(parsed).configuration.also { config -> allocated += config.secret }
        }
    }

    private fun codes(key: String, label: StringResource, value: List<RecoveryCode>): List<RecoveryCode> {
        val edit = field(key, label, value.joinToString("\n") { it.value.toStringUnsafe() }) ?: return value
        val existing = value.toMutableList()
        return edit.lines().filter(String::isNotEmpty).map { code ->
            val index = existing.indexOfFirst { it.value.toStringUnsafe() == code }
            if (index >= 0) existing.removeAt(index) else RecoveryCode(newSecret(code), null)
        }
    }

    @Suppress("CyclomaticComplexMethod", "LongMethod")
    fun applyTo(body: ItemPayload): ItemPayload = when (body) {
        is ItemPayload.Login -> ItemPayload.Login(
            secret("username", Res.string.ui_username, body.username),
            secret("email", Res.string.ui_email, body.email),
            secret("password", Res.string.ui_password, body.password),
            strings("urls", Res.string.item_urls, body.urls),
            otp("otp", Res.string.item_otp_uri, body.otp),
        )
        is ItemPayload.CreditCard -> ItemPayload.CreditCard(card(body.card))
        is ItemPayload.DebitCard -> ItemPayload.DebitCard(card(body.card))
        is ItemPayload.SecureNote -> ItemPayload.SecureNote(
            required("text", Res.string.item_text, body.text),
        )
        is ItemPayload.Identity -> ItemPayload.Identity(
            secret("fullName", Res.string.item_holder, body.fullName),
            secret("address", Res.string.item_address, body.address),
            secret("email", Res.string.ui_email, body.email),
            secret("phone", Res.string.item_phone, body.phone),
            secret("nationalId", Res.string.item_national_id, body.nationalId),
        )
        is ItemPayload.Passport -> ItemPayload.Passport(
            secret("holder", Res.string.item_holder, body.holder),
            secret("number", Res.string.item_number, body.number),
            secret("country", Res.string.item_country, body.country),
            secret("issued", Res.string.item_issued, body.issued),
            secret("birthDate", Res.string.item_birth_date, body.birthDate),
        )
        is ItemPayload.DriversLicense -> ItemPayload.DriversLicense(
            secret("holder", Res.string.item_holder, body.holder),
            secret("number", Res.string.item_number, body.number),
            secret("jurisdiction", Res.string.item_jurisdiction, body.jurisdiction),
            strings("classes", Res.string.item_license_classes, body.classes),
        )
        is ItemPayload.SshKey -> ItemPayload.SshKey(
            secret("publicKey", Res.string.item_public_key, body.publicKey),
            secret("privateKey", Res.string.item_private_key, body.privateKey),
            secret("hardwareRef", Res.string.item_hardware_ref, body.hardwareRef),
            secret("passphrase", Res.string.item_passphrase, body.passphrase),
        )
        is ItemPayload.ApiKey -> ItemPayload.ApiKey(
            secret("service", Res.string.item_service, body.service),
            secret("key", Res.string.item_key, body.key),
            secret("endpoint", Res.string.item_endpoint, body.endpoint),
            strings("scopes", Res.string.item_scopes, body.scopes),
        )
        is ItemPayload.WiFiCredential -> ItemPayload.WiFiCredential(
            secret("ssid", Res.string.item_ssid, body.ssid),
            secret("security", Res.string.item_security, body.security),
            secret("identity", Res.string.workspace_type_identity, body.identity),
            secret("password", Res.string.ui_password, body.password),
            flag("hidden", Res.string.item_hidden_network, body.hidden),
        )
        is ItemPayload.DatabaseCredential -> ItemPayload.DatabaseCredential(
            secret("engine", Res.string.item_engine, body.engine),
            secret("host", Res.string.item_host, body.host),
            number("port", Res.string.item_port, body.port),
            secret("database", Res.string.item_database, body.database),
            secret("user", Res.string.ui_username, body.user),
            secret("password", Res.string.ui_password, body.password),
            secret("uri", Res.string.ui_website_url, body.uri),
        )
        is ItemPayload.ServerCredential -> ItemPayload.ServerCredential(
            secret("host", Res.string.item_host, body.host),
            number("port", Res.string.item_port, body.port),
            secret("protocol", Res.string.item_protocol, body.protocol),
            secret("user", Res.string.ui_username, body.user),
            secret("password", Res.string.ui_password, body.password),
            credential("sshItem", Res.string.item_ssh_ref, body.sshItem),
        )
        is ItemPayload.LicenseKey -> ItemPayload.LicenseKey(
            secret("product", Res.string.item_product, body.product),
            secret("license", Res.string.item_key, body.license),
            secret("owner", Res.string.item_holder, body.owner),
            number("seats", Res.string.item_seats, body.seats),
        )
        is ItemPayload.RecoveryCodes -> ItemPayload.RecoveryCodes(
            secret("service", Res.string.item_service, body.service),
            codes("codes", Res.string.item_codes, body.codes),
        )
        is ItemPayload.BankAccount -> ItemPayload.BankAccount(
            secret("holder", Res.string.item_holder, body.holder),
            secret("bank", Res.string.item_bank, body.bank),
            secret("account", Res.string.item_account, body.account),
            secret("routing", Res.string.item_routing, body.routing),
            secret("iban", Res.string.item_iban, body.iban),
            secret("bic", Res.string.item_bic, body.bic),
        )
        is ItemPayload.EncryptedFile -> body
        is ItemPayload.Certificate -> ItemPayload.Certificate(
            secret("chainPem", Res.string.item_chain, body.chainPem),
            secret("privatePem", Res.string.item_private_key, body.privatePem),
            secret("hardwareRef", Res.string.item_hardware_ref, body.hardwareRef),
            secret("issuer", Res.string.item_issuer, body.issuer),
            secret("serial", Res.string.item_serial, body.serial),
        )
        is ItemPayload.CustomTemplate -> body
    }

    private fun card(card: CardDetails) = CardDetails(
        secret("holder", Res.string.item_holder, card.holder),
        secret("number", Res.string.item_number, card.number),
        number("month", Res.string.item_card_month, card.month),
        number("year", Res.string.item_card_year, card.year),
        secret("cvv", Res.string.item_cvv, card.cvv),
        secret("pin", Res.string.item_pin, card.pin),
        secret("issuer", Res.string.item_issuer, card.issuer),
    )
}
