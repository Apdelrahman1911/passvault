package com.passvault.core.domain.repository

import com.passvault.core.domain.model.CredentialId
import com.passvault.core.domain.model.CredentialType
import com.passvault.core.domain.model.PasswordHealth
import com.passvault.core.domain.model.SensitiveText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

class CredentialHealthInputTest {
    @Test
    fun healthEvidenceIsRedactedTogetherWithTheCredentials() {
        val time = Instant.fromEpochMilliseconds(12345)
        val secret = SensitiveText.from("private")
        try {
            val input = CredentialHealthInput(
                id = CredentialId("private-id"), type = CredentialType.Login, title = "private title",
                username = secret, email = null, password = secret, isFavorite = false, folderId = null,
                tagIds = emptySet(), createdAt = time, updatedAt = time, lastUsedAt = null,
                passwordHealth = PasswordHealth.UNKNOWN, passwordChangedAt = null, expiresAt = time,
                hasStoredTotp = true, insecureHttp = true,
            )
            assertEquals("CredentialHealthInput([REDACTED])", input.toString())
        } finally {
            secret.clear()
        }
    }
}
