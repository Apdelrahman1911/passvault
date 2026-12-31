package com.passvault.feature.health.presentation

import com.passvault.core.domain.health.VaultHealthRemediation
import com.passvault.core.domain.health.computeHealthDashboard
import com.passvault.core.domain.model.CredentialId
import com.passvault.core.domain.model.PasswordHealth
import com.passvault.core.domain.repository.CredentialHealthInput
import kotlin.time.Instant

enum class HealthBreachSource { NONE, ONLINE_PREFIX_LOOKUP, OFFLINE_FILE }

data class VaultHealthSummary(val vaultName: String, val score: Int, val itemsAnalyzed: Int) {
    override fun toString() = "VaultHealthSummary([REDACTED])"
}

enum class HealthRemediation(val penalty: Int) {
    REPLACE_BREACHED(40), BREAK_REUSE(25), RENEW_EXPIRED(25), STRENGTHEN(20),
    SWITCH_TO_HTTPS(15), ENABLE_TWO_FACTOR(10), RENEW_WITHIN_WEEK(10),
    RENEW_WITHIN_MONTH(10), UPDATE_STALE(5), ADD_TITLE(5),
}

data class HealthActionItem(val credential: CredentialId, val action: HealthRemediation)

internal class DashboardScores(
    val overall: Int,
    val byItem: Map<CredentialId, Int>,
    val actions: List<HealthActionItem>,
)

internal fun healthDashboard(
    items: List<CredentialHealthInput>,
    health: Map<CredentialId, PasswordHealth>,
    now: Instant,
): DashboardScores {
    val computed = computeHealthDashboard(items, health, now)
    return DashboardScores(
        overall = computed.overallScore,
        byItem = computed.scoresByItem,
        actions = computed.actions.map { HealthActionItem(it.credential, it.action.toUiRemediation()) },
    )
}

internal fun VaultHealthRemediation.toUiRemediation(): HealthRemediation = when (this) {
    VaultHealthRemediation.REPLACE_BREACHED -> HealthRemediation.REPLACE_BREACHED
    VaultHealthRemediation.BREAK_REUSE -> HealthRemediation.BREAK_REUSE
    VaultHealthRemediation.RENEW_EXPIRED -> HealthRemediation.RENEW_EXPIRED
    VaultHealthRemediation.STRENGTHEN -> HealthRemediation.STRENGTHEN
    VaultHealthRemediation.SWITCH_TO_HTTPS -> HealthRemediation.SWITCH_TO_HTTPS
    VaultHealthRemediation.ENABLE_TWO_FACTOR -> HealthRemediation.ENABLE_TWO_FACTOR
    VaultHealthRemediation.RENEW_WITHIN_WEEK -> HealthRemediation.RENEW_WITHIN_WEEK
    VaultHealthRemediation.RENEW_WITHIN_MONTH -> HealthRemediation.RENEW_WITHIN_MONTH
    VaultHealthRemediation.UPDATE_STALE -> HealthRemediation.UPDATE_STALE
    VaultHealthRemediation.ADD_TITLE -> HealthRemediation.ADD_TITLE
}
