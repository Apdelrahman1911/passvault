package com.passvault.shared.navigation.adapters

import com.passvault.core.domain.item.ItemPayload
import com.passvault.core.domain.item.RecoveryCode
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.otp.StandardTotpService
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.time.Instant

class VaultItemControlsTest {
    @Test
    fun expirationDateIsStrictAndUsesUtc() {
        assertNull(dateValue("2026-02-29"))
        assertNull(dateValue("2026-1-01"))
        assertEquals(Instant.parse("2028-02-29T00:00:00Z").toEpochMilliseconds(), dateValue("2028-02-29"))
    }

    @Test
    fun loginPatchPreservesUneditedPasswordAndUrl() {
        val password = SensitiveText.from("sample")
        val link = SensitiveText.from("https://example.com/")
        val original = ItemPayload.Login(password = password, urls = listOf(link))
        val edited = assertIs<ItemPayload.Login>(
            original.withEditedFields(mapOf("username" to "new-user"), StandardTotpService()),
        )
        try {
            assertEquals("new-user", edited.username?.toStringUnsafe())
            assertSame(password, edited.password)
            assertSame(link, edited.urls.single())
        } finally {
            edited.clear()
        }
    }

    @Test
    fun editingRecoveryCodesPreservesUseTimestampForExistingCode() {
        val used = RecoveryCode(SensitiveText.from("first"), Instant.fromEpochMilliseconds(12))
        val original = ItemPayload.RecoveryCodes(codes = listOf(used))
        val edited = assertIs<ItemPayload.RecoveryCodes>(
            original.withEditedFields(mapOf("codes" to "second\nfirst"), StandardTotpService()),
        )
        try {
            assertEquals(used.usedAt, edited.codes.last().usedAt)
            assertNull(edited.codes.first().usedAt)
        } finally {
            edited.clear()
        }
    }
}
