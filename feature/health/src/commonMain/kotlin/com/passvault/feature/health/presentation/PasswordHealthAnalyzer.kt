package com.passvault.feature.health.presentation

import com.passvault.core.domain.health.DEFAULT_STALE_PASSWORD_DAYS
import com.passvault.core.domain.health.VaultWeakPasswordReason
import com.passvault.core.domain.health.analyzeVaultHealth
import com.passvault.core.domain.repository.BreachLookup
import com.passvault.core.domain.repository.CredentialHealthInput
import kotlin.time.Instant

internal const val OLD_PASSWORD_DAYS = DEFAULT_STALE_PASSWORD_DAYS

internal suspend fun buildHealthAnalysis(
    credentials: List<CredentialHealthInput>,
    now: Instant,
    staleAfterDays: Int = OLD_PASSWORD_DAYS,
    breach: BreachLookup? = null,
): HealthViewModel.HealthAnalysis {
    val report = analyzeVaultHealth(credentials, now, staleAfterDays, breach)
    return HealthViewModel.HealthAnalysis(
        weakPasswords = report.weakPasswords.map {
            HealthViewModel.WeakPasswordItem(
                credentialId = it.credentialId,
                title = it.title,
                username = it.username,
                reason = it.reason.toUiReason(),
            )
        },
        duplicatePasswords = report.duplicatePasswords.map { group ->
            HealthViewModel.DuplicateGroup(
                credentials = group.credentials.map {
                    HealthViewModel.DuplicateItem(it.credentialId, it.title, it.username)
                },
            )
        },
        oldPasswords = report.oldPasswords.map {
            HealthViewModel.OldPasswordItem(it.credentialId, it.title, it.username, it.ageDays)
        },
        overallScore = report.overallScore,
        scoresByItem = report.scoresByItem,
        actionItems = report.actionItems.map { HealthActionItem(it.credential, it.action.toUiRemediation()) },
        breachCheckedCount = report.breachCheckedCount,
        totalAnalyzed = report.totalAnalyzed,
        healthByCredential = report.healthByCredential,
    )
}

private fun VaultWeakPasswordReason.toUiReason(): HealthViewModel.WeakPasswordReason = when (this) {
    VaultWeakPasswordReason.TOO_SHORT -> HealthViewModel.WeakPasswordReason.TOO_SHORT
    VaultWeakPasswordReason.NO_UPPERCASE -> HealthViewModel.WeakPasswordReason.NO_UPPERCASE
    VaultWeakPasswordReason.NO_LOWERCASE -> HealthViewModel.WeakPasswordReason.NO_LOWERCASE
    VaultWeakPasswordReason.NO_NUMBERS -> HealthViewModel.WeakPasswordReason.NO_NUMBERS
    VaultWeakPasswordReason.NO_SYMBOLS -> HealthViewModel.WeakPasswordReason.NO_SYMBOLS
    VaultWeakPasswordReason.COMMON_OR_PREDICTABLE -> HealthViewModel.WeakPasswordReason.COMMON_OR_PREDICTABLE
}
