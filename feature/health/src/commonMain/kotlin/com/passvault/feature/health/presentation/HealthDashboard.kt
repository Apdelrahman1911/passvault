package com.passvault.feature.health.presentation

import com.passvault.core.domain.model.CredentialId
import com.passvault.core.domain.model.PasswordHealth
import com.passvault.core.domain.repository.CredentialHealthInput
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.days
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
    val actions = mutableListOf<HealthActionItem>()
    val scores = items.associate { item ->
        val findings = buildList {
            if (item.title.isBlank()) add(HealthRemediation.ADD_TITLE)
            val password = health.getValue(item.id)
            if (password.isWeak) add(HealthRemediation.STRENGTHEN)
            if (password.isDuplicate) add(HealthRemediation.BREAK_REUSE)
            if (password.isOld) add(HealthRemediation.UPDATE_STALE)
            if (item.breached == true) add(HealthRemediation.REPLACE_BREACHED)
            if (item.insecureHttp == true) add(HealthRemediation.SWITCH_TO_HTTPS)
            if (item.sensitiveAccountWithoutTwoFactor == true) add(HealthRemediation.ENABLE_TWO_FACTOR)
            item.expiresAt?.let { expiry ->
                when {
                    expiry <= now -> add(HealthRemediation.RENEW_EXPIRED)
                    expiry - now <= 7.days -> add(HealthRemediation.RENEW_WITHIN_WEEK)
                    expiry - now <= 30.days -> add(HealthRemediation.RENEW_WITHIN_MONTH)
                }
            }
        }
        findings.mapTo(actions) { HealthActionItem(item.id, it) }
        item.id to (100 - findings.sumOf { it.penalty }).coerceAtLeast(0)
    }
    val order = compareByDescending<HealthActionItem> { it.action.penalty }.thenBy { it.credential.value }
    val overall = if (scores.isEmpty()) 0 else scores.values.average().roundToInt()
    return DashboardScores(overall, scores, actions.sortedWith(order))
}
