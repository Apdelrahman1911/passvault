package com.passvault.shared.navigation.adapters

import com.passvault.core.domain.item.ItemPayload
import com.passvault.core.domain.item.VaultItemType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class VaultItemFieldsTest {
    @Test
    fun ordinaryFormsPreserveTheirFieldOrderAndDiscriminator() {
        val special = setOf(VaultItemType.CUSTOM_TEMPLATE, VaultItemType.ENCRYPTED_FILE)
        assertEquals(18, VaultItemType.entries.map { it.label }.distinct().size)
        for (type in VaultItemType.entries.filterNot { it in special }) {
            val values = type.fields().indices.map { "fixture-$it" }
            val body = type.payload(values)
            try {
                assertEquals(type, body.type)
                assertEquals(values, body.displayValues())
            } finally {
                body.clear()
            }
        }
    }

    @Test
    fun fileAndTemplateCreationRequireTheirRealSources() {
        assertFailsWith<IllegalStateException> { VaultItemType.ENCRYPTED_FILE.payload(emptyList()) }
        assertFailsWith<IllegalStateException> { VaultItemType.CUSTOM_TEMPLATE.payload(listOf("id", "revision")) }
    }

    @Test
    fun recoveryCodesPreserveLeadingZeroesAndLineBoundaries() {
        val body = VaultItemType.RECOVERY_CODES
            .payload(listOf("service", "001122\n\n003344")) as ItemPayload.RecoveryCodes
        try {
            assertEquals(listOf("001122", "003344"), body.codes.map { it.value.toStringUnsafe() })
        } finally {
            body.clear()
        }
    }
}
