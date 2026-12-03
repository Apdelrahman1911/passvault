package com.passvault.feature.generator.ui

import com.passvault.core.crypto.LibsodiumCryptoEngine
import com.passvault.feature.generator.presentation.UsernameGenerator
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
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
    override fun toString() = "AliasState([REDACTED])"

    val valid: Boolean get() = when (mode) {
        AliasMode.Plus -> address.substringBefore('@').matches(mailboxPattern) &&
            address.contains('@') && address.substringAfter('@').matches(domainPattern)
        AliasMode.CatchAll -> address.matches(domainPattern)
        else -> true
    }
}

class UsernameAndRules(
    private val generator: UsernameGenerator = UsernameGenerator(LibsodiumCryptoEngine()),
    private val applyRule: (WebsiteRule) -> Unit,
) {
    var generating by mutableStateOf(false)
        private set
    var generationFailed by mutableStateOf(false)
        private set
    var alias by mutableStateOf(AliasState())
        private set
    var rule by mutableStateOf(WebsiteRule())
        private set
    private var saved by mutableStateOf(emptyMap<String, WebsiteRule>())
    private var applied by mutableStateOf<WebsiteRule?>(null)
    val isSaved get() = applied == rule

    fun clear() {
        alias = AliasState()
        rule = WebsiteRule()
        saved = emptyMap()
        applied = null
        generationFailed = false
    }

    fun syncApplied(value: WebsiteRule?) { applied = value }

    fun editAlias(value: AliasState) {
        generationFailed = false
        alias = value.copy(result = "")
    }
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

    suspend fun generate() {
        val input = alias
        if (!input.valid || generating) return
        generating = true
        generationFailed = false
        try {
            val result = when (input.mode) {
                AliasMode.Pronounceable -> generator.pronounceable()
                AliasMode.Random -> generator.alphanumeric(12)
                AliasMode.Plus -> input.address.substringBefore('@') + "+" +
                    generator.alphanumeric(12) + "@" + input.address.substringAfter('@')
                AliasMode.CatchAll -> generator.alphanumeric(12) + "@" + input.address
            }
            currentCoroutineContext().ensureActive()
            if (alias === input) alias = input.copy(result = result)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            if (alias === input) generationFailed = true
        } finally {
            generating = false
        }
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
    val scope = rememberCoroutineScope()
    Action(Res.string.exp_generate, alias.valid && !holder.generating) { scope.launch { holder.generate() } }
    if (holder.generationFailed) Text(stringResource(Res.string.alias_generation_failed))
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
