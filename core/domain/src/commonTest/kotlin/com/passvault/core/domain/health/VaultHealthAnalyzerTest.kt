package com.passvault.core.domain.health

import com.passvault.core.domain.model.CredentialId
import com.passvault.core.domain.model.CredentialType
import com.passvault.core.domain.model.PasswordHealth
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.domain.repository.CredentialHealthInput
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

class VaultHealthAnalyzerTest {
    private val now = Instant.fromEpochMilliseconds(1_750_000_000_000L)

    @Test
    fun `analyzeVaultHealth detects weak reused stale and expiring items without leaking secrets`() = runTest {
        val weakDup1 = SensitiveText.from("short1")
        val weakDup2 = SensitiveText.from("short1")
        val strongOld = SensitiveText.from("S7r0ng!Un1qu3#PassPhrase2026")
        val inputs = listOf(
            healthInput("c1", "Weak One", weakDup1, now - 10.days).copy(insecureHttp = true),
            healthInput("c2", "Weak Two", weakDup2, now - 10.days).copy(sensitiveAccountWithoutTwoFactor = true),
            healthInput("c3", "Old Strong", strongOld, now - 400.days).copy(expiresAt = now - 1.days),
        )
        try {
            val report = analyzeVaultHealth(inputs, now)
            assertEquals(3, report.totalAnalyzed)
            assertEquals(2, report.weakPasswords.size)
            assertEquals(1, report.duplicatePasswords.size)
            assertEquals(2, report.duplicatePasswords.single().count)
            assertEquals(1, report.oldPasswords.size)
            assertEquals(400, report.oldPasswords.single().ageDays)
            assertTrue(report.actionItems.any { it.action == VaultHealthRemediation.SWITCH_TO_HTTPS })
            assertTrue(report.actionItems.any { it.action == VaultHealthRemediation.ENABLE_TWO_FACTOR })
            assertTrue(report.actionItems.any { it.action == VaultHealthRemediation.RENEW_EXPIRED })
            assertFalse(report.toString().contains("short1"))
            assertFalse(report.toString().contains("S7r0ng"))
        } finally {
            inputs.forEach { it.password?.clear() }
        }
    }

    private fun healthInput(
        id: String,
        title: String,
        password: SensitiveText,
        createdAt: Instant,
    ) = CredentialHealthInput(
        id = CredentialId(id),
        type = CredentialType.Login,
        title = title,
        username = null,
        email = null,
        password = password,
        isFavorite = false,
        folderId = null,
        tagIds = emptySet(),
        createdAt = createdAt,
        updatedAt = createdAt,
        lastUsedAt = null,
        passwordHealth = PasswordHealth.UNKNOWN,
        passwordChangedAt = createdAt,
    )
}
