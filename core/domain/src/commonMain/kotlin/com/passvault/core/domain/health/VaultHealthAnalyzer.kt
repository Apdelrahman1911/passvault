package com.passvault.core.domain.health

import com.passvault.core.domain.model.CredentialId
import com.passvault.core.domain.model.PasswordHealth
import com.passvault.core.domain.model.PasswordScore
import com.passvault.core.domain.model.PasswordStrengthEvaluator
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.domain.repository.BreachLookup
import com.passvault.core.domain.repository.CredentialHealthInput
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

const val DEFAULT_STALE_PASSWORD_DAYS = 365
private const val RECOMMENDED_MIN_PASSWORD_LENGTH = 12

enum class VaultHealthRemediation(val penalty: Int) {
    REPLACE_BREACHED(40),
    BREAK_REUSE(25),
    RENEW_EXPIRED(25),
    STRENGTHEN(20),
    SWITCH_TO_HTTPS(15),
    ENABLE_TWO_FACTOR(10),
    RENEW_WITHIN_WEEK(10),
    RENEW_WITHIN_MONTH(10),
    UPDATE_STALE(5),
    ADD_TITLE(5),
}

enum class VaultWeakPasswordReason {
    TOO_SHORT,
    NO_UPPERCASE,
    NO_LOWERCASE,
    NO_NUMBERS,
    NO_SYMBOLS,
    COMMON_OR_PREDICTABLE,
}

data class VaultHealthActionItem(
    val credential: CredentialId,
    val action: VaultHealthRemediation,
)

data class VaultWeakPasswordItem(
    val credentialId: CredentialId,
    val title: String,
    val username: String?,
    val reason: VaultWeakPasswordReason,
) {
    override fun toString() = "VaultWeakPasswordItem([REDACTED])"
}

data class VaultDuplicateItem(
    val credentialId: CredentialId,
    val title: String,
    val username: String?,
) {
    override fun toString() = "VaultDuplicateItem([REDACTED])"
}

data class VaultDuplicateGroup(
    val credentials: List<VaultDuplicateItem>,
) {
    val count: Int get() = credentials.size
    override fun toString() = "VaultDuplicateGroup([REDACTED])"
}

data class VaultOldPasswordItem(
    val credentialId: CredentialId,
    val title: String,
    val username: String?,
    val ageDays: Int,
) {
    override fun toString() = "VaultOldPasswordItem([REDACTED])"
}

data class VaultHealthDashboard(
    val overallScore: Int,
    val scoresByItem: Map<CredentialId, Int>,
    val actions: List<VaultHealthActionItem>,
)

data class VaultHealthReport(
    val weakPasswords: List<VaultWeakPasswordItem>,
    val duplicatePasswords: List<VaultDuplicateGroup>,
    val oldPasswords: List<VaultOldPasswordItem>,
    val overallScore: Int,
    val scoresByItem: Map<CredentialId, Int>,
    val actionItems: List<VaultHealthActionItem>,
    val breachCheckedCount: Int,
    val totalAnalyzed: Int,
    val healthByCredential: Map<CredentialId, PasswordHealth>,
) {
    override fun toString() = "VaultHealthReport([REDACTED])"
}

private data class ItemHealthEvaluation(
    val health: PasswordHealth,
    val weakItem: VaultWeakPasswordItem?,
    val oldItem: VaultOldPasswordItem?,
)

/**
 * Pure headless vault password-health analyzer shared by Desktop/Mobile UI and headless MCP.
 * Password buffers are never emitted into the returned report.
 */
suspend fun analyzeVaultHealth(
    credentials: List<CredentialHealthInput>,
    now: Instant,
    staleAfterDays: Int = DEFAULT_STALE_PASSWORD_DAYS,
    breach: BreachLookup? = null,
): VaultHealthReport {
    require(staleAfterDays > 0)
    val context = currentCoroutineContext()
    val passwordCredentials = credentials.filter {
        context.ensureActive()
        it.password?.isNotEmpty() == true
    }
    val passwordGroups = groupCredentialsByPassword(passwordCredentials)
    val duplicateIds = passwordGroups
        .filter { it.size > 1 }
        .flatten()
        .mapTo(mutableSetOf(), CredentialHealthInput::id)
    val evaluations = credentials.associate { credential ->
        context.ensureActive()
        credential.id to evaluateHealth(credential, credential.id in duplicateIds, now, staleAfterDays)
    }
    val healthByCredential = evaluations.mapValues { it.value.health }
    val assessed = if (breach == null) {
        credentials
    } else {
        credentials.map { item ->
            context.ensureActive()
            item.copy(breached = item.password?.takeIf(SensitiveText::isNotEmpty)?.let { breach.present(it) })
        }
    }
    val dashboard = computeHealthDashboard(assessed, healthByCredential, now)
    return VaultHealthReport(
        weakPasswords = evaluations.values.mapNotNull { it.weakItem }.sortedBy { it.title.lowercase() },
        duplicatePasswords = duplicateGroups(passwordGroups),
        oldPasswords = evaluations.values.mapNotNull { it.oldItem }.sortedByDescending { it.ageDays },
        overallScore = dashboard.overallScore,
        scoresByItem = dashboard.scoresByItem,
        actionItems = dashboard.actions,
        breachCheckedCount = assessed.count { it.breached != null },
        totalAnalyzed = credentials.size,
        healthByCredential = healthByCredential,
    )
}

fun computeHealthDashboard(
    items: List<CredentialHealthInput>,
    health: Map<CredentialId, PasswordHealth>,
    now: Instant,
): VaultHealthDashboard {
    val actions = mutableListOf<VaultHealthActionItem>()
    val scores = items.associate { item ->
        val findings = itemFindings(item, health.getValue(item.id), now)
        findings.mapTo(actions) { VaultHealthActionItem(item.id, it) }
        item.id to (100 - findings.sumOf { it.penalty }).coerceAtLeast(0)
    }
    val order = compareByDescending<VaultHealthActionItem> { it.action.penalty }.thenBy { it.credential.value }
    val overall = if (scores.isEmpty()) 0 else scores.values.average().roundToInt()
    return VaultHealthDashboard(overall, scores, actions.sortedWith(order))
}

private fun itemFindings(
    item: CredentialHealthInput,
    password: PasswordHealth,
    now: Instant,
): List<VaultHealthRemediation> = buildList {
    if (item.title.isBlank()) add(VaultHealthRemediation.ADD_TITLE)
    if (password.isWeak) add(VaultHealthRemediation.STRENGTHEN)
    if (password.isDuplicate) add(VaultHealthRemediation.BREAK_REUSE)
    if (password.isOld) add(VaultHealthRemediation.UPDATE_STALE)
    if (item.breached == true) add(VaultHealthRemediation.REPLACE_BREACHED)
    if (item.insecureHttp == true) add(VaultHealthRemediation.SWITCH_TO_HTTPS)
    if (item.sensitiveAccountWithoutTwoFactor == true) add(VaultHealthRemediation.ENABLE_TWO_FACTOR)
    item.expiresAt?.let { expiry ->
        when {
            expiry <= now -> add(VaultHealthRemediation.RENEW_EXPIRED)
            expiry - now <= 7.days -> add(VaultHealthRemediation.RENEW_WITHIN_WEEK)
            expiry - now <= 30.days -> add(VaultHealthRemediation.RENEW_WITHIN_MONTH)
        }
    }
}

private suspend fun groupCredentialsByPassword(
    credentials: List<CredentialHealthInput>,
): List<List<CredentialHealthInput>> {
    val context = currentCoroutineContext()
    val sorted = credentials.sortedWith { left, right ->
        context.ensureActive()
        requireNotNull(left.password).withExposed { leftCharacters ->
            requireNotNull(right.password).withExposed { rightCharacters ->
                comparePasswordCharacters(leftCharacters, rightCharacters)
            }
        }
    }
    val groups = mutableListOf<MutableList<CredentialHealthInput>>()
    var previousPassword: SensitiveText? = null
    sorted.forEach { credential ->
        context.ensureActive()
        val password = requireNotNull(credential.password)
        if (previousPassword != password) {
            groups += mutableListOf(credential)
        } else {
            groups.last() += credential
        }
        previousPassword = password
    }
    return groups
}

private fun comparePasswordCharacters(left: CharArray, right: CharArray): Int {
    val commonSize = minOf(left.size, right.size)
    var comparison = 0
    var index = 0
    while (index < commonSize && comparison == 0) {
        comparison = left[index].compareTo(right[index])
        index++
    }
    if (comparison == 0) comparison = left.size.compareTo(right.size)
    return comparison
}

private fun evaluateHealth(
    credential: CredentialHealthInput,
    isDuplicate: Boolean,
    now: Instant,
    staleAfterDays: Int,
): ItemHealthEvaluation {
    val password = credential.password
    val score = password?.takeIf(SensitiveText::isNotEmpty)?.let(::calculatePasswordScore)
        ?: PasswordScore.UNKNOWN
    val ageDays = password?.takeIf(SensitiveText::isNotEmpty)?.let {
        passwordAgeDays(now, credential.passwordChangedAt ?: credential.createdAt)
    }
    val isWeak = score == PasswordScore.VERY_WEAK || score == PasswordScore.WEAK
    val isOld = ageDays?.let { it >= staleAfterDays } == true
    val maskedUsername = credential.username?.mask() ?: credential.email?.mask()
    return ItemHealthEvaluation(
        health = PasswordHealth(score, isDuplicate, isWeak, isOld, ageDays),
        weakItem = if (isWeak) {
            VaultWeakPasswordItem(
                credentialId = credential.id,
                title = credential.title,
                username = maskedUsername,
                reason = determineWeakness(requireNotNull(password)),
            )
        } else {
            null
        },
        oldItem = if (isOld) {
            VaultOldPasswordItem(
                credentialId = credential.id,
                title = credential.title,
                username = maskedUsername,
                ageDays = requireNotNull(ageDays),
            )
        } else {
            null
        },
    )
}

private fun passwordAgeDays(now: Instant, changedAt: Instant): Int =
    (now - changedAt).inWholeDays
        .coerceIn(0L, Int.MAX_VALUE.toLong())
        .toInt()

private fun calculatePasswordScore(password: SensitiveText): PasswordScore =
    password.withExposed { characters -> PasswordStrengthEvaluator.score(characters) }

private fun determineWeakness(password: SensitiveText): VaultWeakPasswordReason =
    password.withExposed { chars ->
        when {
            password.length < RECOMMENDED_MIN_PASSWORD_LENGTH -> VaultWeakPasswordReason.TOO_SHORT
            chars.none(Char::isLowerCase) -> VaultWeakPasswordReason.NO_LOWERCASE
            chars.none(Char::isUpperCase) -> VaultWeakPasswordReason.NO_UPPERCASE
            chars.none(Char::isDigit) -> VaultWeakPasswordReason.NO_NUMBERS
            chars.none { !it.isLetterOrDigit() } -> VaultWeakPasswordReason.NO_SYMBOLS
            else -> VaultWeakPasswordReason.COMMON_OR_PREDICTABLE
        }
    }

private fun duplicateGroups(
    groups: Collection<List<CredentialHealthInput>>,
): List<VaultDuplicateGroup> = groups
    .filter { it.size > 1 }
    .map { group ->
        VaultDuplicateGroup(
            credentials = group.map { credential ->
                VaultDuplicateItem(
                    credentialId = credential.id,
                    title = credential.title,
                    username = credential.username?.mask() ?: credential.email?.mask(),
                )
            }.sortedBy { it.title.lowercase() },
        )
    }
    .sortedByDescending { it.credentials.size }
