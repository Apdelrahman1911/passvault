package com.passvault.core.domain.item

import com.passvault.core.domain.model.SensitiveText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class VaultItemTypeTest {
    @Test
    fun stableTypeIdsAndRedaction() {
        val secret = SensitiveText.from("sensitive fixture")
        try {
            val card = CardDetails(secret, secret, 3, 2030, secret, null, null)
            val bodies = listOf(
                ItemPayload.Login(password = secret, urls = emptyList()), ItemPayload.CreditCard(card),
                ItemPayload.DebitCard(card), ItemPayload.SecureNote(secret), ItemPayload.Identity(fullName = secret),
                ItemPayload.Passport(number = secret),
                ItemPayload.DriversLicense(number = secret, classes = listOf(secret)),
                ItemPayload.SshKey(privateKey = secret), ItemPayload.ApiKey(key = secret, scopes = listOf(secret)),
                ItemPayload.WiFiCredential(password = secret), ItemPayload.DatabaseCredential(password = secret),
                ItemPayload.ServerCredential(password = secret), ItemPayload.LicenseKey(license = secret),
                ItemPayload.RecoveryCodes(codes = listOf(RecoveryCode(secret, null))),
                ItemPayload.BankAccount(iban = secret),
                ItemPayload.EncryptedFile(emptyList()), ItemPayload.Certificate(privatePem = secret),
                ItemPayload.CustomTemplate("sensitive fixture", "rev"),
            )
            bodies.forEachIndexed { index, body ->
                assertEquals(index + 1, body.type.wireId)
                assertEquals(body.type, VaultItemType.fromWireId(index + 1))
                assertEquals("ItemPayload([REDACTED])", body.toString())
            }
            assertNull(VaultItemType.fromWireId(19))
        } finally {
            secret.clear()
        }
    }

    @Test
    fun rejectsInvalidPortsAndMixedPrivateKeySources() {
        assertFailsWith<IllegalArgumentException> { ItemPayload.DatabaseCredential(port = 65536) }
        val secret = SensitiveText.from("private")
        try {
            assertFailsWith<IllegalArgumentException> { ItemPayload.SshKey(privateKey = secret, hardwareRef = secret) }
        } finally {
            secret.clear()
        }
    }
}
