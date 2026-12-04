package com.passvault.feature.health.presentation

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.passvault.core.designsystem.generated.resources.Res
import com.passvault.core.designsystem.generated.resources.*
import com.passvault.core.designsystem.text.UiText
import com.passvault.core.designsystem.text.uiText
import com.passvault.core.domain.model.CredentialId
import com.passvault.core.domain.model.CredentialSummary
import com.passvault.core.domain.model.PasswordHealth
import com.passvault.core.domain.repository.CredentialRepository
import com.passvault.core.domain.repository.CredentialHealthInput
import com.passvault.core.security.EntrySensitiveStateOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import org.jetbrains.compose.resources.StringResource
import com.passvault.core.domain.repository.BreachLookup
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Performs a local-only password health scan.
 *
 * Password values never leave the process. Mutable buffers owned by the scan
 * are cleared as soon as analysis finishes; this does not claim that a managed
 * runtime can erase copies made below this boundary. Without an explicit
 * privacy-preserving breach service, this feature reports only strength,
 * duplicate use, and local password age.
 */
class HealthViewModel(
    private val credentialRepository: CredentialRepository,
    private val clock: Clock = Clock.System,
    private val analysisDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val breachSource: BreachLookup? = null,
    private val offlinePicker: (suspend () -> BreachLookup?)? = null,
    private val compareVaultHealth: (suspend () -> List<VaultHealthSummary>)? = null,
) : ViewModel(), EntrySensitiveStateOwner {

    private val _state = MutableStateFlow(
        HealthState(canCheckBreaches = breachSource != null, canCheckOffline = offlinePicker != null),
    )
    val state: StateFlow<HealthState> = _state.asStateFlow()

    private val _effect = MutableSharedFlow<HealthEffect>(extraBufferCapacity = 1)
    val effect: Flow<HealthEffect> = _effect.asSharedFlow()

    private var scanJob: Job? = null

    override fun onCleared() {
        clearForLock()
        super.onCleared()
    }

    fun onEvent(event: HealthEvent) {
        when (event) {
            is HealthEvent.Scan -> onScanEvent(event)
            is HealthEvent.OnTabChanged -> _state.update { it.copy(selectedTab = event.tab) }
            is HealthEvent.OnCredentialClick ->
                _effect.tryEmit(HealthEffect.NavigateToCredential(event.credentialId))
            is HealthEvent.OnFixWeakPasswordClick ->
                _effect.tryEmit(HealthEffect.NavigateToEditCredential(event.credentialId))
            is HealthEvent.OnFixOldPasswordClick ->
                _effect.tryEmit(HealthEffect.NavigateToEditCredential(event.credentialId))
            is HealthEvent.OnFixDuplicateClick ->
                _state.update { it.copy(showingDuplicateGroup = event.group) }
            HealthEvent.OnDismissDuplicateGroup ->
                _state.update { it.copy(showingDuplicateGroup = null) }
            HealthEvent.OnReviewIssues -> selectFirstIssueTab()
            HealthEvent.OnCopySummary -> copyHealthSummary()
            is HealthEvent.OnCopySummaryResult -> updateCopyResult(event.succeeded)
            HealthEvent.OnBackClick -> navigateBack()
            HealthEvent.OnDismissMessage ->
                _state.update { it.copy(transientMessage = null) }
        }
    }

    private fun onScanEvent(event: HealthEvent.Scan) {
        when (event) {
            HealthEvent.OnCheckBreaches -> loadHealthData(breachSource)
            HealthEvent.OnCheckOffline -> offlinePicker?.let { loadHealthData(pickOffline = it) }
            HealthEvent.OnRefreshScan -> loadHealthData()
        }
    }

    private fun navigateBack() {
        if (_state.value.showingDuplicateGroup != null) {
            _state.update { it.copy(showingDuplicateGroup = null) }
        } else {
            _effect.tryEmit(HealthEffect.NavigateBack)
        }
    }

    private fun updateCopyResult(succeeded: Boolean) {
        _state.update {
            it.copy(
                transientMessage = if (succeeded) {
                    uiText(Res.string.message_health_summary_copied)
                } else {
                    uiText(Res.string.error_health_summary_copy)
                },
            )
        }
    }

    @Suppress("TooGenericExceptionCaught") // Map repository failures to localized errors after handling cancellation.
    private fun loadHealthData(
        breach: BreachLookup? = null,
        pickOffline: (suspend () -> BreachLookup?)? = null,
    ) {
        scanJob?.cancel()
        _state.update {
            it.copy(
                isLoading = true,
                errorMessage = null,
                transientMessage = null,
                showingDuplicateGroup = null,
            )
        }
        scanJob = viewModelScope.launch {
            var credentials = emptyList<CredentialHealthInput>()
            try {
                val source = if (pickOffline == null) breach else pickOffline() ?: run {
                    currentCoroutineContext().ensureActive()
                    _state.update { it.copy(isLoading = false) }
                    return@launch
                }
                currentCoroutineContext().ensureActive()
                credentials = credentialRepository.getCredentialsForHealthAnalysis().getOrThrow()
                currentCoroutineContext().ensureActive()
                val (analysis, summaries, previousHealth) = analyzeForDisplay(credentials, source)
                credentials.forEach(CredentialHealthInput::clearSensitiveHealthValues)
                credentials = emptyList()
                val provenance = when {
                    pickOffline != null -> HealthBreachSource.OFFLINE_FILE
                    breach != null -> HealthBreachSource.ONLINE_PREFIX_LOOKUP
                    else -> HealthBreachSource.NONE
                }
                currentCoroutineContext().ensureActive()
                _state.update {
                    it.withAnalysis(analysis, summaries, clock.now()).copy(breachSource = provenance)
                }
                if (compareVaultHealth != null) launch { loadVaultComparison(compareVaultHealth) }
                // The repository ties score updates to the Job that obtained the analysis inputs.
                yield()
                if (persistChangedHealth(previousHealth, analysis.healthByCredential)) {
                    _state.update { it.copy(errorMessage = uiText(Res.string.error_health_save)) }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                showScanError(error.scanErrorMessage())
            } finally {
                credentials.forEach(CredentialHealthInput::clearSensitiveHealthValues)
            }
        }
    }

    private suspend fun analyzeForDisplay(
        credentials: List<CredentialHealthInput>,
        source: BreachLookup?,
    ): ScanPresentation = withContext(analysisDispatcher) {
        val analysis = buildHealthAnalysis(credentials, clock.now(), breach = source)
        val summaries = credentials.map { credential ->
            currentCoroutineContext().ensureActive()
            credential.toHealthSummary(analysis.healthByCredential.getValue(credential.id))
        }
        ScanPresentation(analysis, summaries, credentials.associate { it.id to it.passwordHealth })
    }

    private data class ScanPresentation(
        val analysis: HealthAnalysis,
        val summaries: List<CredentialSummary.Decrypted>,
        val previousHealth: Map<CredentialId, PasswordHealth>,
    )

    internal suspend fun analyzePasswordHealth(credentials: List<CredentialHealthInput>): HealthAnalysis =
        buildHealthAnalysis(credentials, clock.now())

    @Suppress("TooGenericExceptionCaught") // Report storage failures without invalidating the published scan.
    private suspend fun persistChangedHealth(
        previousHealth: Map<CredentialId, PasswordHealth>,
        healthByCredential: Map<CredentialId, PasswordHealth>,
    ): Boolean {
        var failed = false
        val changes = healthByCredential.asSequence().filter { (id, health) ->
            previousHealth[id] != health
        }
        for (batch in changes.chunked(HEALTH_WRITE_BATCH_SIZE)) {
            for ((id, health) in batch) {
                currentCoroutineContext().ensureActive()
                try {
                    credentialRepository.updateHealth(id, health).getOrThrow()
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    failed = true
                }
            }
            yield()
        }
        return failed
    }

    @Suppress("TooGenericExceptionCaught") // Comparison is optional and can fail independently of the active scan.
    private suspend fun loadVaultComparison(compare: suspend () -> List<VaultHealthSummary>) {
        val summaries = try {
            withContext(analysisDispatcher) { compare() }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            emptyList()
        }
        currentCoroutineContext().ensureActive()
        _state.update { it.copy(vaultComparison = summaries) }
    }

    private fun showScanError(message: StringResource) {
        _state.update {
            val state = if (message == Res.string.error_health_scan_locked) {
                HealthState(canCheckBreaches = it.canCheckBreaches, canCheckOffline = it.canCheckOffline)
            } else it
            state.copy(isLoading = false, errorMessage = uiText(message))
        }
    }

    private fun selectFirstIssueTab() {
        val nextTab = when {
            _state.value.weakPasswords.isNotEmpty() -> HealthTab.WEAK_PASSWORDS
            _state.value.duplicatePasswords.isNotEmpty() -> HealthTab.DUPLICATES
            _state.value.oldPasswords.isNotEmpty() -> HealthTab.OLD_PASSWORDS
            else -> {
                _state.value.actionItems.firstOrNull()?.let {
                    _effect.tryEmit(HealthEffect.NavigateToCredential(it.credential))
                }
                HealthTab.OVERVIEW
            }
        }
        _state.update { it.copy(selectedTab = nextTab) }
    }

    private fun copyHealthSummary() {
        val current = _state.value
        if (current.isLoading || current.lastScanAt == null) return
        val report = uiText(
            Res.string.health_summary_report,
            current.lastScanAt.toString(),
            current.totalAnalyzed,
            current.overallScore,
            current.weakPasswords.size,
            current.duplicatePasswords.size,
            OLD_PASSWORD_DAYS,
            current.oldPasswords.size,
        )
        _effect.tryEmit(HealthEffect.CopySummary(report))
    }

    override fun clearForLock() {
        scanJob?.cancel()
        scanJob = null
        _state.value = HealthState(canCheckBreaches = breachSource != null, canCheckOffline = offlinePicker != null)
    }

    data class HealthState(
        val selectedTab: HealthTab = HealthTab.OVERVIEW,
        val isLoading: Boolean = false,
        val credentials: List<CredentialSummary.Decrypted> = emptyList(),
        val canCheckBreaches: Boolean = false,
        val canCheckOffline: Boolean = false,
        val overallScore: Int = 0,
        val breachCheckedCount: Int = 0,
        val actionItems: List<HealthActionItem> = emptyList(),
        val scoresByItem: Map<CredentialId, Int> = emptyMap(),
        val totalAnalyzed: Int = 0,
        val lastScanAt: Instant? = null,
        val weakPasswords: List<WeakPasswordItem> = emptyList(),
        val duplicatePasswords: List<DuplicateGroup> = emptyList(),
        val oldPasswords: List<OldPasswordItem> = emptyList(),
        val showingDuplicateGroup: DuplicateGroup? = null,
        val errorMessage: UiText? = null,
        val transientMessage: UiText? = null,
        val breachSource: HealthBreachSource = HealthBreachSource.NONE,
        val vaultComparison: List<VaultHealthSummary> = emptyList(),
    ) {
        override fun toString() = "HealthState([REDACTED])"

        val criticalIssues: Int get() = weakPasswords.size
        val warningIssues: Int get() = duplicatePasswords.size + oldPasswords.size + actionItems.count {
            when (it.action) {
                HealthRemediation.STRENGTHEN, HealthRemediation.BREAK_REUSE, HealthRemediation.UPDATE_STALE -> false
                else -> true
            }
        }
        val hasIssues: Boolean get() = criticalIssues > 0 || warningIssues > 0
        val scoreRating: ScoreRating get() = when {
            totalAnalyzed == 0 -> ScoreRating.NOT_SCANNED
            overallScore >= 80 -> ScoreRating.EXCELLENT
            overallScore >= 60 -> ScoreRating.GOOD
            overallScore >= 40 -> ScoreRating.FAIR
            else -> ScoreRating.POOR
        }
    }

    sealed interface HealthEvent {
        data class OnTabChanged(val tab: HealthTab) : HealthEvent
        data class OnCredentialClick(val credentialId: CredentialId) : HealthEvent
        data class OnFixWeakPasswordClick(val credentialId: CredentialId) : HealthEvent
        data class OnFixDuplicateClick(val group: DuplicateGroup) : HealthEvent
        data class OnFixOldPasswordClick(val credentialId: CredentialId) : HealthEvent
        data class OnCopySummaryResult(val succeeded: Boolean) : HealthEvent
        data object OnDismissDuplicateGroup : HealthEvent
        sealed interface Scan : HealthEvent
        data object OnCheckBreaches : Scan
        data object OnCheckOffline : Scan
        data object OnRefreshScan : Scan
        data object OnReviewIssues : HealthEvent
        data object OnCopySummary : HealthEvent
        data object OnBackClick : HealthEvent
        data object OnDismissMessage : HealthEvent
    }

    sealed interface HealthEffect {
        data object NavigateBack : HealthEffect
        data class NavigateToCredential(val credentialId: CredentialId) : HealthEffect
        data class NavigateToEditCredential(val credentialId: CredentialId) : HealthEffect
        data class CopySummary(val report: UiText) : HealthEffect
    }

    data class HealthAnalysis(
        val weakPasswords: List<WeakPasswordItem>,
        val duplicatePasswords: List<DuplicateGroup>,
        val oldPasswords: List<OldPasswordItem>,
        val overallScore: Int,
        val totalAnalyzed: Int,
        val healthByCredential: Map<CredentialId, PasswordHealth>,
        val breachCheckedCount: Int = 0,
        val actionItems: List<HealthActionItem> = emptyList(),
        val scoresByItem: Map<CredentialId, Int> = emptyMap(),
    ) {
        override fun toString() = "HealthAnalysis([REDACTED])"
    }

    data class WeakPasswordItem(
        val credentialId: CredentialId,
        val title: String,
        val username: String?,
        val reason: WeakPasswordReason,
    ) {
        override fun toString() = "WeakPasswordItem([REDACTED])"
    }

    data class DuplicateGroup(
        val credentials: List<DuplicateItem>,
    ) {
        override fun toString() = "DuplicateGroup([REDACTED])"

        val count: Int get() = credentials.size
    }

    data class DuplicateItem(
        val credentialId: CredentialId,
        val title: String,
        val username: String?,
    ) {
        override fun toString() = "DuplicateItem([REDACTED])"
    }

    data class OldPasswordItem(
        val credentialId: CredentialId,
        val title: String,
        val username: String?,
        val ageDays: Int,
    ) {
        override fun toString() = "OldPasswordItem([REDACTED])"
    }

    enum class HealthTab(val displayName: UiText) {
        OVERVIEW(uiText(Res.string.health_tab_overview)),
        WEAK_PASSWORDS(uiText(Res.string.health_tab_weak)),
        DUPLICATES(uiText(Res.string.health_tab_duplicates)),
        OLD_PASSWORDS(uiText(Res.string.health_tab_old)),
    }

    enum class WeakPasswordReason(val displayName: UiText) {
        TOO_SHORT(uiText(Res.string.health_reason_too_short)),
        NO_UPPERCASE(uiText(Res.string.health_reason_no_uppercase)),
        NO_LOWERCASE(uiText(Res.string.health_reason_no_lowercase)),
        NO_NUMBERS(uiText(Res.string.health_reason_no_numbers)),
        NO_SYMBOLS(uiText(Res.string.health_reason_no_symbols)),
        COMMON_OR_PREDICTABLE(uiText(Res.string.health_reason_predictable)),
    }

    enum class ScoreRating(val displayName: UiText, val description: UiText) {
        NOT_SCANNED(
            uiText(Res.string.health_rating_not_scanned),
            uiText(Res.string.health_rating_not_scanned_description),
        ),
        EXCELLENT(
            uiText(Res.string.health_rating_excellent),
            uiText(Res.string.health_rating_excellent_description),
        ),
        GOOD(
            uiText(Res.string.health_rating_good),
            uiText(Res.string.health_rating_good_description),
        ),
        FAIR(
            uiText(Res.string.health_rating_fair),
            uiText(Res.string.health_rating_fair_description),
        ),
        POOR(
            uiText(Res.string.health_rating_poor),
            uiText(Res.string.health_rating_poor_description),
        ),
    }

}

private const val HEALTH_WRITE_BATCH_SIZE = 32

private fun Throwable.scanErrorMessage(): StringResource {
    val locked = generateSequence(this) { it.cause }.any {
        it.message?.lowercase() in setOf("vault not unlocked", "vault is locked", "vault locked")
    }
    return if (locked) Res.string.error_health_scan_locked else Res.string.error_health_scan
}
