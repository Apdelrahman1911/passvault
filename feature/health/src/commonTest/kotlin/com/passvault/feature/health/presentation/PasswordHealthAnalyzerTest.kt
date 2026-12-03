package com.passvault.feature.health.presentation

import kotlinx.coroutines.test.runTest
import com.passvault.core.domain.model.CredentialId
import com.passvault.core.domain.model.CredentialType
import com.passvault.core.domain.model.PasswordHealth
import com.passvault.core.domain.model.PasswordScore
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.domain.repository.CredentialHealthInput
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

class PasswordHealthAnalyzerTest {

    @Test
    fun titleFindingAffectsOnlyTheIncompleteItem() = runTest {
        val complete = healthInput("complete", "unique").copy(password = null)
        val incomplete = complete.copy(id = CredentialId("unnamed"), title = "")
        val analysis = buildHealthAnalysis(listOf(complete, incomplete), TEST_NOW)
        assertEquals(mapOf(complete.id to 100, incomplete.id to 95), analysis.scoresByItem)
        assertEquals(98, analysis.overallScore)
        assertEquals(listOf(HealthActionItem(incomplete.id, HealthRemediation.ADD_TITLE)), analysis.actionItems)
    }

    @Test
    fun scoreAggregatesAndPrioritizesObservedIssues() = runTest {
        val item = healthInput("account", "password").copy(
            breached = true, insecureHttp = true, sensitiveAccountWithoutTwoFactor = true, expiresAt = TEST_NOW,
        )
        try {
            val analysis = buildHealthAnalysis(listOf(item), TEST_NOW)
            assertEquals(0, analysis.overallScore)
            assertEquals(HealthRemediation.REPLACE_BREACHED, analysis.actionItems.first().action)
            assertEquals(5, analysis.actionItems.size)
        } finally {
            item.password?.clear()
        }
    }

    @Test
    fun `predictable password is scored through the buffer-native evaluator`() = runTest {
        val credential = healthInput("predictable", "Summer2024!!")

        try {
            val analysis = buildHealthAnalysis(listOf(credential), TEST_NOW)

            assertEquals(PasswordScore.VERY_WEAK, analysis.healthByCredential.getValue(credential.id).score)
            assertEquals(listOf(credential.id), analysis.weakPasswords.map { it.credentialId })
        } finally {
            credential.password?.clear()
        }
    }

    @Test
    fun `duplicate scan groups equal passwords without a plaintext hash`() = runTest {
        val credentials = listOf(
            healthInput("different-a", "Fir!River-4812"),
            healthInput("duplicate-c", "Shared!Secret-9274"),
            healthInput("different-b", "Sun!Harbor-6831"),
            healthInput("duplicate-a", "Shared!Secret-9274"),
            healthInput("duplicate-b", "Shared!Secret-9274"),
        )

        try {
            val analysis = buildHealthAnalysis(credentials, TEST_NOW)

            assertEquals(1, analysis.duplicatePasswords.size)
            assertEquals(
                setOf("duplicate-a", "duplicate-b", "duplicate-c"),
                analysis.duplicatePasswords.single().credentials
                    .map { it.credentialId.value }
                    .toSet(),
            )
        } finally {
            credentials.forEach { it.password?.clear() }
        }
    }
}

internal fun healthInput(id: String, password: String): CredentialHealthInput = CredentialHealthInput(
    id = CredentialId(id),
    type = CredentialType.Login,
    title = id,
    username = null,
    email = null,
    password = SensitiveText.from(password),
    isFavorite = false,
    folderId = null,
    tagIds = emptySet(),
    createdAt = TEST_NOW,
    updatedAt = TEST_NOW,
    lastUsedAt = null,
    passwordHealth = PasswordHealth.UNKNOWN,
    passwordChangedAt = TEST_NOW,
)

internal val TEST_NOW = Instant.fromEpochSeconds(1_800_000_000L)
