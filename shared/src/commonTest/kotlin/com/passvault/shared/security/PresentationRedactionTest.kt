package com.passvault.shared.security

import com.passvault.feature.credential.presentation.CredentialViewModel.CredentialEffect
import com.passvault.feature.credential.presentation.CredentialViewModel.CredentialEvent
import com.passvault.feature.credential.presentation.CredentialViewModel.CredentialState
import com.passvault.feature.generator.ui.AliasState
import com.passvault.feature.settings.presentation.SettingsViewModel.SettingsEvent
import com.passvault.feature.settings.presentation.SettingsViewModel.SettingsState
import com.passvault.feature.vault.presentation.VaultViewModel.VaultState
import kotlin.test.Test
import kotlin.test.assertFalse

class PresentationRedactionTest {
    @Test
    fun sensitivePresentationValuesAreAbsentFromDiagnosticStrings() {
        val marker = "DO-NOT-PRINT"
        val objects = listOf(
            CredentialState(title = marker, password = marker, currentTotpCode = marker),
            CredentialEvent.OnPasswordChanged(marker),
            CredentialEvent.OnTotpQrScanned(marker),
            CredentialEvent.OnCustomFieldAdded(marker, marker, true),
            CredentialEffect.CopyToClipboard(marker),
            CredentialEffect.LaunchUrl(marker),
            SettingsState(currentPassword = marker, newPassword = marker, confirmPassword = marker),
            SettingsEvent.OnCurrentPasswordChanged(marker),
            SettingsEvent.OnNewPasswordChanged(marker),
            SettingsEvent.OnConfirmPasswordChanged(marker),
            VaultState(searchQuery = marker),
            AliasState(address = marker, result = marker),
        )
        objects.forEach { assertFalse(marker in it.toString()) }
    }
}
