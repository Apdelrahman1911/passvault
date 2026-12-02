package com.passvault.feature.generator.ui

import com.passvault.feature.generator.presentation.WebsiteRule
import com.passvault.feature.generator.presentation.domainPattern
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.passvault.core.designsystem.generated.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

enum class AliasMode(val title: StringResource) {
    Pronounceable(Res.string.exp_pronounce), Random(Res.string.exp_random),
    Plus(Res.string.exp_plus), CatchAll(Res.string.exp_catchall),
}

private val mailboxPattern = Regex("""[A-Za-z0-9_-]+(?:\.[A-Za-z0-9_-]+)*""")

data class AliasState(
    val mode: AliasMode = AliasMode.Pronounceable,
    val address: String = "",
    val result: String = "",
) {
    val valid: Boolean get() = when (mode) {
        AliasMode.Plus -> address.substringBefore('@').matches(mailboxPattern) &&
            address.contains('@') && address.substringAfter('@').matches(domainPattern)
        AliasMode.CatchAll -> address.matches(domainPattern)
        else -> true
    }
}

class UsernameAndRules(private val applyRule: (WebsiteRule) -> Unit) {
    var alias by mutableStateOf(AliasState())
        private set
    var rule by mutableStateOf(WebsiteRule())
        private set
    private var saved by mutableStateOf(emptyMap<String, WebsiteRule>())
    private var applied by mutableStateOf<WebsiteRule?>(null)
    val isSaved get() = applied == rule

    fun syncApplied(value: WebsiteRule?) { applied = value }

    fun editAlias(value: AliasState) { alias = value.copy(result = "") }
    fun editRule(value: WebsiteRule) {
        rule = if (value.domain == rule.domain) value else saved[value.domain.lowercase()] ?: value
    }
    fun save() {
        if (rule.valid) {
            saved = saved + (rule.domain.lowercase() to rule)
            applied = rule
            applyRule(rule)
        }
    }

    fun generate() {
        if (!alias.valid) return
        val tag = buildString { repeat(12) { append("abcdefghijklmnopqrstuvwxyz0123456789".random()) } }
        val result = when (alias.mode) {
            AliasMode.Pronounceable -> buildString {
                repeat(5) { append("bcdfghjklmnprstvwz".random()); append("aeiou".random()) }
            }
            AliasMode.Random -> tag
            AliasMode.Plus -> alias.address.substringBefore('@') + "+" + tag + "@" + alias.address.substringAfter('@')
            AliasMode.CatchAll -> tag + "@" + alias.address
        }
        alias = alias.copy(result = result)
    }
}

@Composable
fun UsernameAndRulesSection(holder: UsernameAndRules) {
    val alias = holder.alias
    Choice(alias.mode, AliasMode.entries, { stringResource(it.title) }) { holder.editAlias(alias.copy(mode = it)) }
    if (alias.mode == AliasMode.Plus || alias.mode == AliasMode.CatchAll) {
        Field(if (alias.mode == AliasMode.Plus) Res.string.exp_mailbox else Res.string.exp_domain, alias.address) {
            holder.editAlias(alias.copy(address = it))
        }
    }
    Action(Res.string.exp_generate, alias.valid, holder::generate)
    if (alias.result.isNotEmpty()) androidx.compose.foundation.text.selection.SelectionContainer { Text(alias.result) }
    Text(stringResource(Res.string.exp_rules), style = MaterialTheme.typography.titleMedium)
    val rule = holder.rule
    Field(Res.string.exp_domain, rule.domain) { holder.editRule(rule.copy(domain = it)) }
    Field(Res.string.exp_min, rule.minimum) { holder.editRule(rule.copy(minimum = it)) }
    Field(Res.string.exp_max, rule.maximum) { holder.editRule(rule.copy(maximum = it)) }
    Field(Res.string.exp_required, rule.required) { holder.editRule(rule.copy(required = it)) }
    Field(Res.string.exp_forbidden, rule.forbidden) { holder.editRule(rule.copy(forbidden = it)) }
    Action(Res.string.exp_save, rule.valid && !holder.isSaved, holder::save)
    if (holder.isSaved) Text(stringResource(Res.string.exp_saved))
}

@Composable
private fun Field(title: StringResource, value: String, change: (String) -> Unit) {
    OutlinedTextField(value, change, label = { Text(stringResource(title)) }, singleLine = true)
}
