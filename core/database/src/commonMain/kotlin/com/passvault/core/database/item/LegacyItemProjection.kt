package com.passvault.core.database.item

import com.passvault.core.domain.item.CardDetails
import com.passvault.core.domain.item.ItemPayload
import com.passvault.core.domain.item.RecoveryCode
import com.passvault.core.domain.item.VaultItem
import com.passvault.core.domain.model.Credential
import com.passvault.core.domain.model.CredentialType
import com.passvault.core.domain.model.CustomField
import com.passvault.core.domain.model.CustomFieldId
import com.passvault.core.domain.model.SensitiveText
import okio.ByteString.Companion.toByteString

/** Legacy data stays encrypted in its original columns. The projection owns the decrypted credential fields. */
internal fun Credential.projectLegacyItem(storageType: String): VaultItem {
    val fields = customFields.toMutableList()
    val used = fields.mapTo(mutableSetOf()) { it.id.value }
    fun preserve(label: String, value: SensitiveText?) {
        if (value == null) return
        var id = "legacy:$label"
        while (!used.add(id)) id += "_"
        fields += CustomField(CustomFieldId(id), label, value, true)
    }
    preserve("type", SensitiveText.from(storageType))
    if (type != CredentialType.Login) {
        preserve("username", username)
        preserve("email", email)
        preserve("password", password)
        urls.forEachIndexed { i, url -> preserve("urls[$i]", SensitiveText.from(url.value)) }
        totp?.let {
            preserve("totp.secret", it.secret)
            preserve("totp.issuer", it.issuer?.let(SensitiveText::from))
            preserve("totp.accountName", it.accountName?.let(SensitiveText::from))
            preserve("totp.algorithm", SensitiveText.from(it.algorithm.name))
            preserve("totp.period", SensitiveText.from(it.periodSeconds.toString()))
            preserve("totp.digits", SensitiveText.from(it.digits.toString()))
        }
    }
    recoveryCodes.forEachIndexed { i, value -> preserve("recoveryCodes[$i]", value) }
    apiKeys.forEachIndexed { i, value -> preserve("apiKeys[$i]", value) }
    licenseKeys.forEachIndexed { i, value -> preserve("licenseKeys[$i]", value) }
    passwordHistory.forEach { it.password.clear() }
    val item = VaultItem(
        id = id, revision = "", title = SensitiveText.from(title), body = legacyBody(), notes = notes,
        fields = fields, folder = folderId, tags = tagIds, attachments = attachments.map { it.id },
        favorite = isFavorite, createdAt = createdAt.toEpochMilliseconds(), updatedAt = updatedAt.toEpochMilliseconds(),
        lastUsedAt = lastUsedAt?.toEpochMilliseconds(), expiresAt = expiresAt?.toEpochMilliseconds(),
    )
    val encoded = ItemStateCodec.encode(item)
    return try {
        // Transient optimistic token only. The first persisted snapshot receives a random revision.
        item.copy(revision = encoded.toByteString().sha256().hex())
    } finally {
        encoded.fill(0)
    }
}

private fun Credential.legacyBody(): ItemPayload = when (val legacy = type) {
    CredentialType.Login -> ItemPayload.Login(
        username, email, password, urls.map { SensitiveText.from(it.value) }, totp,
    )
    CredentialType.SecureNote -> ItemPayload.SecureNote(notes ?: SensitiveText.from(""))
    CredentialType.ApiKey -> ItemPayload.ApiKey(key = apiKeys.firstOrNull(), scopes = emptyList())
    CredentialType.LicenseKey -> ItemPayload.LicenseKey(license = licenseKeys.firstOrNull())
    CredentialType.RecoveryCodes -> ItemPayload.RecoveryCodes(codes = recoveryCodes.map { RecoveryCode(it, null) })
    CredentialType.WiFiCredential -> ItemPayload.WiFiCredential(identity = username, password = password)
    CredentialType.Identity -> ItemPayload.Identity(email = email)
    CredentialType.PaymentCard -> ItemPayload.CreditCard(CardDetails(null, null, null, null, null, null, null))
    is CredentialType.Custom -> ItemPayload.CustomTemplate(legacy.id, "legacy")
}
