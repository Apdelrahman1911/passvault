package com.passvault.core.passkeys

private class PublicSuffixList(
    val exact: Set<String>,
    val wildcards: Set<String>,
    val exceptions: Set<String>,
)

private val publicSuffixList by lazy {
    val exact = HashSet<String>()
    val wildcards = HashSet<String>()
    val exceptions = HashSet<String>()
    requireNotNull(CeremonyValidator::class.java.getResourceAsStream("/com/passvault/core/passkeys/suffixes.txt"))
        .bufferedReader().useLines { lines ->
            lines.forEach { raw ->
                val rule = raw.trim().lowercase()
                when {
                    rule.isEmpty() || rule.startsWith("//") -> Unit
                    rule.startsWith("!") -> exceptions.add(rule.substring(1))
                    rule.startsWith("*.") -> wildcards.add(rule.substring(2))
                    else -> exact.add(rule)
                }
            }
        }
    PublicSuffixList(exact, wildcards, exceptions)
}

internal actual fun isPublicSuffix(domain: String): Boolean = registrableDomain(domain) == null

internal actual fun registrableDomain(domain: String): String? {
    val labels = domain.lowercase().split('.')
    val valid = labels.size >= 2 && labels.none(String::isEmpty)
    val suffixLabels = if (valid) publicSuffixLabelCount(labels) else 0
    return if (valid && labels.size > suffixLabels) {
        labels.subList(labels.size - suffixLabels - 1, labels.size).joinToString(".")
    } else {
        null
    }
}

private fun publicSuffixLabelCount(labels: List<String>): Int {
    val rules = publicSuffixList
    var matchedLabels = 1
    for (index in labels.indices) {
        val candidate = labels.subList(index, labels.size).joinToString(".")
        val candidateCount = labels.size - index
        if (candidate in rules.exceptions) {
            return (candidateCount - 1).coerceAtLeast(1)
        }
        val wildcardMatch = index + 1 < labels.size &&
            labels.subList(index + 1, labels.size).joinToString(".") in rules.wildcards
        val exactOrParentMatch = candidate in rules.exact || candidate in rules.wildcards
        if (exactOrParentMatch || wildcardMatch) {
            matchedLabels = maxOf(matchedLabels, candidateCount)
        }
    }
    return matchedLabels
}
