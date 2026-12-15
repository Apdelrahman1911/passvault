package com.passvault.shared.navigation.adapters

import com.passvault.core.domain.item.VaultItemType
import com.passvault.core.otp.StandardTotpService
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TypedFormTest {
    @Test
    fun ordinaryTypedFormsRoundTripEveryEditableField() {
        val special = setOf(VaultItemType.LOGIN, VaultItemType.ENCRYPTED_FILE, VaultItemType.CUSTOM_TEMPLATE)
        for (type in VaultItemType.entries.filterNot { it in special }) {
            val fields = type.formFields()
            val values = fields.associate {
                it.key to when (it.key) {
                    "month", "year", "seats", "port" -> "12"
                    "hidden" -> "true"
                    "hardwareRef" -> ""
                    "codes", "scopes", "classes" -> "001\n002"
                    else -> "sample-${it.key}"
                }
            }
            val payload = type.formPayload(values, StandardTotpService())
            try {
                assertEquals(type, payload.type)
                assertEquals(values, payload.editableFields().associate { it.key to it.value })
            } finally {
                payload.clear()
            }
        }
    }

    @Test
    fun maskingSeparatesNetworkAndNoteTextFromPasswordsAndKeys() {
        val wifi = VaultItemType.WIFI_CREDENTIAL.formFields()
        assertEquals(listOf("password"), wifi.filter { it.masked }.map { it.key })
        assertFalse(VaultItemType.SECURE_NOTE.formFields().single().masked)
        val card = VaultItemType.DEBIT_CARD.formFields()
        assertEquals(listOf("number", "cvv", "pin"), card.filter { it.masked }.map { it.key })
        val ssh = VaultItemType.SSH_KEY.formFields()
        assertFalse(ssh.single { it.key == "publicKey" }.masked)
        assertTrue(ssh.single { it.key == "privateKey" }.masked)
    }

    @Test
    fun portIsOptionalAndBoundedOnBothConnectionForms() {
        for (type in listOf(VaultItemType.DATABASE_CREDENTIAL, VaultItemType.SERVER_CREDENTIAL)) {
            val port = type.formFields().single { it.key == "port" }
            listOf("", "1", "65535").forEach { assertTrue(port.valid(it)) }
            listOf("0", "-1", "65536", "abc", "99999999999").forEach { assertFalse(port.valid(it)) }
        }
    }
}
