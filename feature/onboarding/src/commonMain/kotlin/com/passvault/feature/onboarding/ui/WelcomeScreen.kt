package com.passvault.feature.onboarding.ui

import com.passvault.core.designsystem.theme.onEditorialSurface
import com.passvault.core.designsystem.theme.editorialSurface
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.EnhancedEncryption
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Security
import io.github.nativra.ui.button.AdaptiveButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.passvault.core.designsystem.components.EditorialIconTile
import com.passvault.core.designsystem.components.EditorialPanel
import com.passvault.core.designsystem.generated.resources.*
import com.passvault.core.designsystem.tokens.Breakpoints
import com.passvault.core.designsystem.tokens.ComponentSpacing
import com.passvault.core.designsystem.tokens.Spacing
import com.passvault.feature.onboarding.presentation.OnboardingViewModel
import org.jetbrains.compose.resources.stringResource

@Composable
fun WelcomeScreen(
    onEvent: (OnboardingViewModel.OnboardingEvent) -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val expanded = maxWidth >= Breakpoints.expandedMin
            val horizontalScreenPadding = if (expanded) ComponentSpacing.screenHorizontal else Spacing.smMd
            val scrollState = rememberScrollState()
            val viewportHeight = maxHeight

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(scrollState),
            ) {
                // Minimum height equals the viewport so short layouts sit optically centred instead of
                // pinning to the top with an empty lower half; taller content still scrolls normally.
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = viewportHeight)
                        .windowInsetsPadding(WindowInsets.safeDrawing)
                        .padding(horizontal = horizontalScreenPadding),
                    contentAlignment = if (expanded) Alignment.Center else Alignment.TopCenter,
                ) {
                    if (expanded) {
                        // Equal-height hero and details cards via intrinsic sizing.
                        Row(
                            modifier = Modifier
                                .widthIn(max = ComponentSpacing.contentMaxWidth)
                                .fillMaxWidth()
                                .height(IntrinsicSize.Min)
                                .padding(vertical = Spacing.lg),
                            horizontalArrangement = Arrangement.spacedBy(Spacing.lg),
                        ) {
                            WelcomeHero(Modifier.weight(1.12f).fillMaxHeight())
                            WelcomeDetails(
                                onEvent = onEvent,
                                modifier = Modifier.weight(0.88f).fillMaxHeight(),
                            )
                        }
                    } else {
                        Column(
                            modifier = Modifier
                                .widthIn(max = 640.dp)
                                .fillMaxWidth()
                                .padding(top = Spacing.sm, bottom = Spacing.md),
                            verticalArrangement = Arrangement.spacedBy(Spacing.sm),
                        ) {
                            WelcomeHero(compact = true)
                            WelcomeDetails(onEvent = onEvent, compact = true)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun WelcomeHero(
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = if (compact) 184.dp else 380.dp),
        color = MaterialTheme.colorScheme.editorialSurface,
        contentColor = MaterialTheme.colorScheme.onEditorialSurface,
        shape = MaterialTheme.shapes.extraLarge,
    ) {
        Column(
            modifier = Modifier.padding(if (compact) Spacing.md else Spacing.xl),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Surface(
                modifier = Modifier.size(if (compact) 48.dp else 58.dp),
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.onEditorialSurface,
                contentColor = MaterialTheme.colorScheme.editorialSurface,
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Default.Lock,
                        contentDescription = null,
                        modifier = Modifier.size(if (compact) 24.dp else 28.dp),
                    )
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(if (compact) Spacing.xs else Spacing.smMd)) {
                Text(
                    text = stringResource(Res.string.ui_passvault),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onEditorialSurface.copy(alpha = 0.68f),
                )
                Text(
                    text = stringResource(Res.string.ui_welcome_to_passvault),
                    style = if (compact) {
                        MaterialTheme.typography.headlineMedium
                    } else {
                        MaterialTheme.typography.displaySmall
                    },
                    modifier = Modifier.semantics { heading() },
                )
                Text(
                    text = stringResource(
                        Res.string.ui_a_calm_local_first_password_manager_for_credentials_no,
                    ),
                    style = if (compact) {
                        MaterialTheme.typography.bodyMedium
                    } else {
                        MaterialTheme.typography.bodyLarge
                    },
                    color = MaterialTheme.colorScheme.onEditorialSurface.copy(alpha = 0.76f),
                )
            }
        }
    }
}

@Composable
private fun WelcomeDetails(
    onEvent: (OnboardingViewModel.OnboardingEvent) -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    WelcomeDetailsContent(onEvent, modifier, compact)
}

@Composable
private fun WelcomeDetailsContent(
    onEvent: (OnboardingViewModel.OnboardingEvent) -> Unit,
    modifier: Modifier,
    compact: Boolean,
) {
    EditorialPanel(
        modifier = modifier.fillMaxWidth(),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        contentPadding = androidx.compose.foundation.layout.PaddingValues(
            if (compact) Spacing.md else Spacing.xl,
        ),
        verticalArrangement = Arrangement.spacedBy(
            if (compact) Spacing.sm else Spacing.md,
            if (compact) Alignment.Top else Alignment.CenterVertically,
        ),
    ) {
        FeatureItem(
            icon = Icons.Default.EnhancedEncryption,
            title = stringResource(Res.string.ui_encrypted_vault),
            description = stringResource(
                Res.string.ui_vault_records_are_authenticated_and_encrypted_before_t,
            ),
            compact = compact,
        )
        FeatureItem(
            icon = Icons.Default.Security,
            title = stringResource(Res.string.ui_master_password_protection),
            description = stringResource(
                Res.string.ui_your_master_password_is_used_to_unlock_the_vault_key_a,
            ),
            compact = compact,
        )
        FeatureItem(
            icon = Icons.Default.Archive,
            title = stringResource(Res.string.ui_encrypted_backups),
            description = stringResource(
                Res.string.ui_create_an_independent_encrypted_backup_before_moving_d,
            ),
            compact = compact,
        )
        AdaptiveButton(
            onClick = { onEvent(OnboardingViewModel.OnboardingEvent.OnGetStartedClick) },
            modifier = Modifier.testTag("onboard.next")
                .fillMaxWidth()
                .heightIn(min = 56.dp),
            shape = MaterialTheme.shapes.large,
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(Res.string.ui_get_started),
                    style = MaterialTheme.typography.titleMedium,
                )
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

@Composable
private fun FeatureItem(
    icon: ImageVector,
    title: String,
    description: String,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = if (compact) Spacing.xs else Spacing.sm),
        horizontalArrangement = Arrangement.spacedBy(Spacing.md),
        verticalAlignment = Alignment.Top,
    ) {
        EditorialIconTile(
            icon = icon,
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(Spacing.xs),
        ) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(
                description,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
