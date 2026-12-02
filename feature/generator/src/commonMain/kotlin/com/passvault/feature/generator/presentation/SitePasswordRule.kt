package com.passvault.feature.generator.presentation

import com.passvault.core.crypto.PasswordGenerationOptions

class SitePasswordRule(
    val minLength: Int,
    val maxLength: Int,
    private val required: List<String> = emptyList(),
    private val forbidden: String = "",
) {
    init {
        require(minLength in 8..128 && maxLength in minLength..128)
        require(required.all { it.isNotEmpty() })
    }

    fun apply(options: PasswordGenerationOptions): PasswordGenerationOptions = options.copy(
        length = options.length.coerceIn(minLength, maxLength),
        requiredSets = required.toList(),
        forbidden = forbidden,
    )
}

class SiteRuleRegistry(bundled: Map<String, SitePasswordRule>, overrides: Map<String, SitePasswordRule> = emptyMap()) {
    private val rules = bundled.mapKeys { it.key.lowercase() } + overrides.mapKeys { it.key.lowercase() }
    fun resolve(host: String): SitePasswordRule? = rules[host.lowercase()]
}
