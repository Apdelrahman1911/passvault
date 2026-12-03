package com.passvault.feature.health.presentation

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import com.passvault.core.domain.model.PasswordHealth
import com.passvault.core.domain.model.PasswordScore
import com.passvault.core.domain.model.PasswordStrengthEvaluator
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.domain.repository.CredentialHealthInput
import com.passvault.core.domain.repository.BreachLookup
import kotlin.time.Instant

internal const val OLD_PASSWORD_DAYS = 365
private const val RECOMMENDED_MIN_PASSWORD_LENGTH = 12

private data class CredentialHealthEvaluation(
    val health: PasswordHealth,
    val weakItem: HealthViewModel.WeakPasswordItem?,
    val oldItem: HealthViewModel.OldPasswordItem?,
)

internal suspend fun buildHealthAnalysis(
    credentials: List<CredentialHealthInput>,
    now: Instant,
    staleAfterDays: Int = OLD_PASSWORD_DAYS,
    breach: BreachLookup? = null,
): HealthViewModel.HealthAnalysis {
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
    val assessed = if (breach == null) credentials else credentials.map { item ->
        context.ensureActive()
        item.copy(breached = item.password?.takeIf(SensitiveText::isNotEmpty)?.let { breach.present(it) })
    }
    val dashboard = healthDashboard(assessed, healthByCredential, now)
    return HealthViewModel.HealthAnalysis(
        weakPasswords = evaluations.values.mapNotNull { it.weakItem }.sortedByTitle(),
        duplicatePasswords = duplicateGroups(passwordGroups),
        oldPasswords = evaluations.values.mapNotNull { it.oldItem }.sortedByDescending { it.ageDays },
        overallScore = dashboard.overall,
        scoresByItem = dashboard.byItem,
        actionItems = dashboard.actions,
        breachCheckedCount = assessed.count { it.breached != null },
        totalAnalyzed = credentials.size,
        healthByCredential = healthByCredential,
    )
}

/**
 * SensitiveText deliberately has one redacted hash code for every value. Sort
 * with short-lived, wipeable character copies rather than retaining one extra
 * plaintext buffer for every credential throughout the operation.
 */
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
): CredentialHealthEvaluation {
    val password = credential.password
    val score = password?.takeIf(SensitiveText::isNotEmpty)?.let(::calculatePasswordScore)
        ?: PasswordScore.UNKNOWN
    val ageDays = password?.takeIf(SensitiveText::isNotEmpty)?.let {
        passwordAgeDays(now, credential.passwordChangedAt ?: credential.createdAt)
    }
    val isWeak = score == PasswordScore.VERY_WEAK || score == PasswordScore.WEAK
    val isOld = ageDays?.let { it >= staleAfterDays } == true
    val maskedUsername = credential.username?.mask() ?: credential.email?.mask()
    return CredentialHealthEvaluation(
        health = PasswordHealth(score, isDuplicate, isWeak, isOld, ageDays),
        weakItem = if (isWeak) credential.weakItem(maskedUsername, requireNotNull(password)) else null,
        oldItem = if (isOld) credential.oldItem(maskedUsername, requireNotNull(ageDays)) else null,
    )
}

private fun passwordAgeDays(now: Instant, changedAt: Instant): Int =
    (now - changedAt).inWholeDays
        .coerceIn(0L, Int.MAX_VALUE.toLong())
        .toInt()

private fun calculatePasswordScore(password: SensitiveText): PasswordScore =
    password.withExposed { characters -> PasswordStrengthEvaluator.score(characters) }

private fun CredentialHealthInput.weakItem(
    maskedUsername: String?,
    password: SensitiveText,
) = HealthViewModel.WeakPasswordItem(
    credentialId = id,
    title = title,
    username = maskedUsername,
    reason = determineWeakness(password),
)

private fun CredentialHealthInput.oldItem(
    maskedUsername: String?,
    ageDays: Int,
) = HealthViewModel.OldPasswordItem(
    credentialId = id,
    title = title,
    username = maskedUsername,
    ageDays = ageDays,
)

private fun determineWeakness(password: SensitiveText): HealthViewModel.WeakPasswordReason {
    return password.withExposed { chars ->
        when {
            password.length < RECOMMENDED_MIN_PASSWORD_LENGTH -> HealthViewModel.WeakPasswordReason.TOO_SHORT
            chars.none(Char::isLowerCase) -> HealthViewModel.WeakPasswordReason.NO_LOWERCASE
            chars.none(Char::isUpperCase) -> HealthViewModel.WeakPasswordReason.NO_UPPERCASE
            chars.none(Char::isDigit) -> HealthViewModel.WeakPasswordReason.NO_NUMBERS
            chars.none { !it.isLetterOrDigit() } -> HealthViewModel.WeakPasswordReason.NO_SYMBOLS
            else -> HealthViewModel.WeakPasswordReason.COMMON_OR_PREDICTABLE
        }
    }
}

private fun duplicateGroups(
    groups: Collection<List<CredentialHealthInput>>,
): List<HealthViewModel.DuplicateGroup> = groups
    .filter { it.size > 1 }
    .map { group ->
        HealthViewModel.DuplicateGroup(
            credentials = group.map { credential ->
                HealthViewModel.DuplicateItem(
                    credentialId = credential.id,
                    title = credential.title,
                    username = credential.username?.mask() ?: credential.email?.mask(),
                )
            }.sortedBy { it.title.lowercase() },
        )
    }
    .sortedByDescending { it.credentials.size }

private fun List<HealthViewModel.WeakPasswordItem>.sortedByTitle() =
    sortedBy { it.title.lowercase() }
