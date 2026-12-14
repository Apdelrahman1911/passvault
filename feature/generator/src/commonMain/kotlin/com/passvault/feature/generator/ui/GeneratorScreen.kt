package com.passvault.feature.generator.ui

import com.passvault.core.designsystem.components.dockAwareBottomPadding
import androidx.compose.ui.platform.testTag
import com.passvault.core.designsystem.generated.resources.Res
import com.passvault.core.designsystem.generated.resources.*
import com.passvault.core.designsystem.text.resolve
import org.jetbrains.compose.resources.stringResource

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.HealthAndSafety
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.passvault.feature.generator.presentation.GeneratorViewModel
import com.passvault.core.designsystem.components.EditorialPageHeader
import com.passvault.core.designsystem.platform.passVaultTopAppBarColors
import com.passvault.core.designsystem.platform.passVaultScrollableTopAppBarInsets
import com.passvault.core.designsystem.platform.scaffoldVerticalScroll
import com.passvault.core.designsystem.tokens.ComponentSpacing
import com.passvault.core.designsystem.tokens.Spacing
import com.passvault.core.domain.model.codePointLength
import com.passvault.feature.generator.ui.components.GeneratorOptionsPanel
import com.passvault.feature.generator.ui.components.PasswordDisplay
import com.passvault.feature.generator.ui.components.StrengthMeter

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GeneratorScreen(
    state: GeneratorViewModel.GeneratorState,
    onEvent: (GeneratorViewModel.GeneratorEvent) -> Unit,
    onNavigateBack: () -> Unit,
    onNavigateToHealth: () -> Unit,
    showBackButton: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val snackbarHostState = remember { SnackbarHostState() }
    val errorMessage = state.errorMessage?.resolve()
    val statusMessage = state.statusMessage?.resolve()
    LaunchedEffect(errorMessage, statusMessage) {
        when {
            errorMessage != null -> snackbarHostState.showSnackbar(
                message = errorMessage,
                withDismissAction = true,
                duration = SnackbarDuration.Long,
            )
            statusMessage != null -> snackbarHostState.showSnackbar(statusMessage)
            else -> return@LaunchedEffect
        }
        onEvent(GeneratorViewModel.GeneratorEvent.OnDismissMessage)
    }

    Scaffold(
        modifier = modifier,
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { paddingValues ->
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.TopCenter,
        ) {
            GeneratorContent(
                state = state,
                onEvent = onEvent,
                onNavigateBack = onNavigateBack,
                onNavigateToHealth = onNavigateToHealth,
                showBackButton = showBackButton,
                paddingValues = paddingValues,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GeneratorContent(
    state: GeneratorViewModel.GeneratorState,
    onEvent: (GeneratorViewModel.GeneratorEvent) -> Unit,
    onNavigateBack: () -> Unit,
    onNavigateToHealth: () -> Unit,
    showBackButton: Boolean,
    paddingValues: PaddingValues,
) {
    Column(
        modifier = Modifier
            .widthIn(max = 760.dp)
            .fillMaxWidth()
            .fillMaxHeight()
            .scaffoldVerticalScroll(rememberScrollState(), paddingValues)
            .imePadding()
            .padding(
                start = ComponentSpacing.screenHorizontal,
                end = ComponentSpacing.screenHorizontal,
                top = if (showBackButton) ComponentSpacing.screenVertical else 0.dp,
                bottom = dockAwareBottomPadding(),
            ),
    ) {
        if (showBackButton) GeneratorBackBar(onNavigateBack)
        EditorialPageHeader(
            eyebrow = stringResource(Res.string.ui_encrypted_vault),
            title = stringResource(Res.string.ui_password_generator),
        )
        Spacer(modifier = Modifier.height(Spacing.lg))
        val aliases = remember {
            UsernameAndRules { onEvent(GeneratorViewModel.GeneratorEvent.ApplyWebsiteRule(it)) }
        }
        DisposableEffect(aliases) { onDispose { aliases.clear() } }
        LaunchedEffect(state.websiteRule) { aliases.syncApplied(state.websiteRule) }
        val aliasMode = remember { androidx.compose.runtime.mutableStateOf(false) }
        GeneratorModeSelector(state.isPassphraseMode, onEvent, aliasMode.value) { aliasMode.value = it }
        if (aliasMode.value) {
            UsernameAndRulesSection(aliases)
            return@Column
        }
        PasswordModeContent(state, onEvent)
        PasswordHealthButton(onNavigateToHealth)
        Spacer(modifier = Modifier.height(16.dp))
    }
}

@Composable
private fun PasswordModeContent(
    state: GeneratorViewModel.GeneratorState,
    onEvent: (GeneratorViewModel.GeneratorEvent) -> Unit,
) {
    Spacer(modifier = Modifier.height(24.dp))
    PasswordDisplay(
        password = state.generatedPassword,
        isGenerating = state.isGenerating,
        onCopy = { onEvent(GeneratorViewModel.GeneratorEvent.OnCopyClick) },
        onRefresh = { onEvent(GeneratorViewModel.GeneratorEvent.OnGenerateClick) },
        modifier = Modifier.fillMaxWidth(),
    )
    Spacer(modifier = Modifier.height(16.dp))
    if (state.generatedPassword.isNotEmpty()) {
        StrengthMeter(
            strength = state.passwordStrength,
            passwordLength = state.generatedPassword.codePointLength(),
            modifier = Modifier.fillMaxWidth(),
        )
    }
    Spacer(modifier = Modifier.height(24.dp))
    UseGeneratedPasswordButton(
        enabled = state.generatedPassword.isNotEmpty(),
        onClick = { onEvent(GeneratorViewModel.GeneratorEvent.OnUseClick) },
    )
    Spacer(modifier = Modifier.height(32.dp))
    if (!state.isPassphraseMode && state.websiteRule != null) {
        Text(stringResource(Res.string.exp_rules) + " · " + state.websiteRule.domain)
        Action(Res.string.exp_clear_rule) { onEvent(GeneratorViewModel.GeneratorEvent.ApplyWebsiteRule(null)) }
    } else GeneratorOptionsPanel(
        state = state,
        onEvent = onEvent,
        modifier = Modifier.fillMaxWidth(),
    )
    Spacer(modifier = Modifier.height(16.dp))
}

@Composable
private fun PasswordHealthButton(onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        modifier = Modifier.testTag("generator.health").fillMaxWidth(),
    ) {
        Icon(
            imageVector = Icons.Default.HealthAndSafety,
            contentDescription = null,
        )
        Spacer(modifier = Modifier.width(Spacing.sm))
        Text(stringResource(Res.string.ui_open_password_health))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GeneratorBackBar(onNavigateBack: () -> Unit) {
    TopAppBar(
        title = {},
        windowInsets = passVaultScrollableTopAppBarInsets(),
        navigationIcon = {
            IconButton(modifier = Modifier.testTag("nav.back"), onClick = onNavigateBack) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = stringResource(Res.string.ui_go_back),
                )
            }
        },
        colors = passVaultTopAppBarColors(),
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GeneratorModeSelector(
    isPassphraseMode: Boolean,
    onEvent: (GeneratorViewModel.GeneratorEvent) -> Unit,
    aliasMode: Boolean,
    selectAlias: (Boolean) -> Unit,
) {
    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
        SegmentedButton(
            modifier = Modifier.testTag("generator.mode.password"),
            selected = !aliasMode && !isPassphraseMode,
            onClick = {
                selectAlias(false)
                if (isPassphraseMode) {
                    onEvent(GeneratorViewModel.GeneratorEvent.OnPassphraseModeChanged)
                }
            },
            shape = SegmentedButtonDefaults.itemShape(index = 0, count = 3),
            icon = {},
        ) {
            SegmentLabel(stringResource(Res.string.ui_password))
        }
        SegmentedButton(
            modifier = Modifier.testTag("generator.mode.passphrase"),
            selected = !aliasMode && isPassphraseMode,
            onClick = {
                selectAlias(false)
                if (!isPassphraseMode) {
                    onEvent(GeneratorViewModel.GeneratorEvent.OnPassphraseModeChanged)
                }
            },
            shape = SegmentedButtonDefaults.itemShape(index = 1, count = 3),
            icon = {},
        ) {
            SegmentLabel(stringResource(Res.string.ui_passphrase))
        }
        SegmentedButton(
            selected = aliasMode,
            onClick = { selectAlias(true) },
            shape = SegmentedButtonDefaults.itemShape(index = 2, count = 3),
            icon = {},
            modifier = Modifier.testTag("generator.mode.username"),
        ) { SegmentLabel(stringResource(Res.string.exp_username)) }
    }
}

/** Centered segment label; selection is shown by the filled segment rather than a check glyph. */
@Composable
private fun SegmentLabel(text: String) {
    Text(text, textAlign = TextAlign.Center, style = MaterialTheme.typography.labelLarge)
}

@Composable
private fun UseGeneratedPasswordButton(
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Button(
        onClick = onClick,
        modifier = Modifier.testTag("generator.use")
            .fillMaxWidth()
            .heightIn(min = 56.dp),
        shape = MaterialTheme.shapes.large,
        enabled = enabled,
    ) {
        Icon(
            imageVector = Icons.Default.Check,
            contentDescription = null,
            modifier = Modifier.size(24.dp),
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = stringResource(Res.string.ui_use_this_password),
            style = MaterialTheme.typography.titleMedium,
        )
    }
}
