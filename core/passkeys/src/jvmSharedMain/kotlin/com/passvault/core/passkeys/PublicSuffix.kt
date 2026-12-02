package com.passvault.core.passkeys

private val suffixRules by lazy {
    requireNotNull(CeremonyValidator::class.java.getResourceAsStream("/com/passvault/core/passkeys/suffixes.txt"))
        .bufferedReader().use { it.readLines().toHashSet() }
}

internal actual fun isPublicSuffix(domain: String): Boolean {
    if ("!$domain" in suffixRules) return false
    return domain in suffixRules || "*.${domain.substringAfter('.')}" in suffixRules
}
