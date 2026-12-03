package com.passvault.feature.health.presentation

import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.CoroutineDispatcher
import kotlin.coroutines.CoroutineContext
import com.passvault.core.designsystem.generated.resources.Res
import com.passvault.core.designsystem.generated.resources.error_health_scan
import com.passvault.core.designsystem.generated.resources.error_health_scan_locked
import com.passvault.core.designsystem.text.uiText
import app.cash.turbine.test
import com.passvault.core.domain.model.CredentialId
import com.passvault.core.domain.model.PasswordHealth
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.domain.model.TotpConfiguration
import com.passvault.core.domain.repository.CredentialHealthInput
import com.passvault.core.domain.repository.CredentialRepository
import com.passvault.core.testing.TestData
import com.passvault.core.testing.fakes.FakeCredentialRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class HealthViewModelSensitiveCleanupTest {
    private val dispatcher = StandardTestDispatcher()

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @AfterTest
    fun tearDown() {
        dispatcher.scheduler.runCurrent()
        Dispatchers.resetMain()
    }

    @Test
    fun additionalDashboardFindingsCountAsWarnings() {
        val id = CredentialId("sample")
        val findings = listOf(
            HealthRemediation.REPLACE_BREACHED,
            HealthRemediation.RENEW_EXPIRED,
            HealthRemediation.SWITCH_TO_HTTPS,
            HealthRemediation.ENABLE_TWO_FACTOR,
        ).map { HealthActionItem(id, it) }
        val state = HealthViewModel.HealthState(actionItems = findings)
        assertTrue(state.hasIssues)
        assertEquals(findings.size, state.warningIssues)
    }

    @Test
    fun ordinaryRefreshNeverReusesConsentFromAnOnlineScan() = runTest(dispatcher) {
        val repository = FakeCredentialRepository().apply { setupCredentials(TestData.loginCredential()) }
        var requests = 0
        val viewModel = HealthViewModel(repository, analysisDispatcher = dispatcher, breachSource = {
            requests++
            false
        })
        viewModel.onEvent(HealthViewModel.HealthEvent.OnRefreshScan)
        advanceUntilIdle()
        assertEquals(0, requests)
        viewModel.onEvent(HealthViewModel.HealthEvent.OnCheckBreaches)
        advanceUntilIdle()
        assertEquals(1, requests)
        viewModel.onEvent(HealthViewModel.HealthEvent.OnRefreshScan)
        advanceUntilIdle()
        assertEquals(1, requests)
    }

    @Test
    fun `lock during dispatched analysis wipes caller inputs`() = runTest(dispatcher) {
        val queued = mutableListOf<Runnable>()
        val analysis = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                queued += block
            }
        }
        val repository = FakeCredentialRepository()
        repository.setupCredentials(TestData.loginCredential())
        lateinit var viewModel: HealthViewModel
        var onAnalysisDispatcher = false
        var analysisStarted = false
        val clock = object : Clock {
            override fun now(): Instant {
                assertTrue(onAnalysisDispatcher)
                analysisStarted = true
                viewModel.clearForLock()
                return Instant.fromEpochSeconds(0)
            }
        }
        viewModel = HealthViewModel(repository, clock, analysis)
        viewModel.onEvent(HealthViewModel.HealthEvent.OnRefreshScan)
        runCurrent()
        val input = repository.getLastHealthInputsForTest().single()
        assertTrue(viewModel.state.value.isLoading)
        assertFalse(analysisStarted)
        onAnalysisDispatcher = true
        queued.single().run()
        onAnalysisDispatcher = false
        assertTrue(analysisStarted)
        runCurrent()
        assertHealthInputCleared(input)
        assertNull(viewModel.state.value.lastScanAt)
    }

    @Test
    fun `locked and storage failures use distinct messages`() = runTest(dispatcher) {
        val repository = FakeCredentialRepository()
        val viewModel = HealthViewModel(repository, analysisDispatcher = dispatcher)
        repository.setupCredentials(TestData.loginCredential())
        viewModel.onEvent(HealthViewModel.HealthEvent.OnRefreshScan)
        advanceUntilIdle()
        assertTrue(viewModel.state.value.credentials.isNotEmpty())
        for ((message, resource) in listOf(
            "Vault not unlocked" to Res.string.error_health_scan_locked,
            "Database is locked" to Res.string.error_health_scan,
            "Decode failed" to Res.string.error_health_scan,
        )) {
            repository.setShouldFail(IllegalStateException(message))
            viewModel.onEvent(HealthViewModel.HealthEvent.OnRefreshScan)
            runCurrent()
            assertEquals(uiText(resource), viewModel.state.value.errorMessage)
            assertTrue(viewModel.state.value.credentials.isEmpty())
            assertTrue(viewModel.state.value.actionItems.isEmpty())
            assertNull(viewModel.state.value.lastScanAt)
        }
    }

    @Test
    fun `completed health scan clears every secret in its minimal repository input`() = runTest(dispatcher) {
        val repository = FakeCredentialRepository()
        val source = TestData.loginCredential().copy(
            totp = TotpConfiguration(secret = SensitiveText.from("JBSWY3DPEHPK3PXP")),
        )
        repository.setupCredentials(source)
        val viewModel = HealthViewModel(repository, analysisDispatcher = dispatcher)

        viewModel.onEvent(HealthViewModel.HealthEvent.OnRefreshScan)
        advanceUntilIdle()

        val scannedCredential = repository.getLastHealthInputsForTest().single()
        val exposedValues = listOfNotNull(
            scannedCredential.username?.expose(),
            scannedCredential.email?.expose(),
            scannedCredential.password?.expose(),
        )
        try {
            assertTrue(exposedValues.all { value -> value.all { it == '\u0000' } })
        } finally {
            exposedValues.forEach { it.fill('\u0000') }
            source.password?.clear()
            source.username?.clear()
            source.totp?.clear()
            repository.reset()
        }
    }

    @Test
    fun `health inputs are cleared before persistence suspends and remain clear after cancellation`() =
        runTest(dispatcher) {
            val backingRepository = FakeCredentialRepository()
            val source = TestData.loginCredential(password = "weak")
            backingRepository.setupCredentials(source)
            val updateStarted = CompletableDeferred<Unit>()
            val updateCancelled = CompletableDeferred<Unit>()
            val repository = object : CredentialRepository by backingRepository {
                override suspend fun updateHealth(id: CredentialId, health: PasswordHealth): Result<Unit> {
                    updateStarted.complete(Unit)
                    try {
                        awaitCancellation()
                    } finally {
                        updateCancelled.complete(Unit)
                    }
                }
            }
            val viewModel = HealthViewModel(repository, analysisDispatcher = dispatcher)

            try {
                viewModel.onEvent(HealthViewModel.HealthEvent.OnRefreshScan)
                runCurrent()
                assertTrue(updateStarted.isCompleted)
                assertFalse(viewModel.state.value.isLoading)
                assertEquals(1, viewModel.state.value.totalAnalyzed)
                assertTrue(viewModel.state.value.lastScanAt != null)

                val scannedCredential = backingRepository.getLastHealthInputsForTest().single()
                assertHealthInputCleared(scannedCredential)

                viewModel.clearForLock()
                runCurrent()
                assertHealthInputCleared(scannedCredential)
                assertTrue(updateCancelled.isCompleted)
                assertNull(viewModel.state.value.lastScanAt)
                assertTrue(viewModel.state.value.credentials.isEmpty())
            } finally {
                viewModel.clearForLock()
                source.password?.clear()
                source.username?.clear()
                backingRepository.reset()
            }
        }

    @Test
    fun `cancellation after repository success still clears the returned health inputs`() = runTest(dispatcher) {
        val backingRepository = FakeCredentialRepository()
        val source = TestData.loginCredential(password = "weak")
        backingRepository.setupCredentials(source)
        val returnedInputs = CompletableDeferred<List<CredentialHealthInput>>()
        val repository = object : CredentialRepository by backingRepository {
            override suspend fun getCredentialsForHealthAnalysis(): Result<List<CredentialHealthInput>> {
                val result = backingRepository.getCredentialsForHealthAnalysis()
                returnedInputs.complete(result.getOrThrow())
                currentCoroutineContext().cancel()
                return result
            }
        }
        val viewModel = HealthViewModel(repository, analysisDispatcher = dispatcher)

        try {
            viewModel.onEvent(HealthViewModel.HealthEvent.OnRefreshScan)
            runCurrent()

            assertHealthInputCleared(returnedInputs.await().single())
        } finally {
            viewModel.clearForLock()
            source.password?.clear()
            source.username?.clear()
            backingRepository.reset()
        }
    }

    @Test
    fun `weakness reasons count supplementary characters as single characters`() = runTest(dispatcher) {
        val repository = FakeCredentialRepository()
        val source = TestData.loginCredential().copy(
            password = SensitiveText.from("🔐".repeat(6)),
        )
        repository.setupCredentials(source)
        source.password?.clear()
        val viewModel = HealthViewModel(repository, analysisDispatcher = dispatcher)

        viewModel.onEvent(HealthViewModel.HealthEvent.OnRefreshScan)
        advanceUntilIdle()

        assertEquals(
            HealthViewModel.WeakPasswordReason.TOO_SHORT,
            viewModel.state.value.weakPasswords.single().reason,
        )
        repository.reset()
    }

    @Test
    fun `navigation effects are not replayed to a later collector`() = runTest(dispatcher) {
        val viewModel = HealthViewModel(FakeCredentialRepository())

        viewModel.onEvent(
            HealthViewModel.HealthEvent.OnCredentialClick(CredentialId("credential-id")),
        )

        viewModel.effect.test {
            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `back closes duplicate dialog before navigating`() = runTest(dispatcher) {
        val viewModel = HealthViewModel(FakeCredentialRepository())
        val group = HealthViewModel.DuplicateGroup(
            credentials = listOf(
                HealthViewModel.DuplicateItem(
                    credentialId = CredentialId("credential-id"),
                    title = "Example",
                    username = null,
                ),
            ),
        )

        viewModel.effect.test {
            viewModel.onEvent(HealthViewModel.HealthEvent.OnFixDuplicateClick(group))
            viewModel.onEvent(HealthViewModel.HealthEvent.OnBackClick)
            assertNull(viewModel.state.value.showingDuplicateGroup)
            expectNoEvents()

            viewModel.onEvent(HealthViewModel.HealthEvent.OnBackClick)
            assertEquals(HealthViewModel.HealthEffect.NavigateBack, awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `dismissing a copy result preserves a scan persistence error`() = runTest(dispatcher) {
        val backingRepository = FakeCredentialRepository()
        val source = TestData.loginCredential(password = "weak")
        backingRepository.setupCredentials(source)
        source.password?.clear()
        source.username?.clear()
        val repository = object : CredentialRepository by backingRepository {
            override suspend fun updateHealth(id: CredentialId, health: PasswordHealth): Result<Unit> =
                Result.failure(IllegalStateException("Persistence failed"))
        }
        val viewModel = HealthViewModel(repository, analysisDispatcher = dispatcher)

        viewModel.onEvent(HealthViewModel.HealthEvent.OnRefreshScan)
        advanceUntilIdle()
        assertTrue(viewModel.state.value.errorMessage != null)

        viewModel.onEvent(HealthViewModel.HealthEvent.OnCopySummaryResult(succeeded = false))
        assertTrue(viewModel.state.value.transientMessage != null)
        viewModel.onEvent(HealthViewModel.HealthEvent.OnDismissMessage)

        assertNull(viewModel.state.value.transientMessage)
        assertTrue(viewModel.state.value.errorMessage != null)
        backingRepository.reset()
    }
}

private fun assertHealthInputCleared(input: CredentialHealthInput) {
    val exposedValues = listOfNotNull(
        input.username?.expose(),
        input.email?.expose(),
        input.password?.expose(),
    )
    try {
        assertTrue(exposedValues.all { value -> value.all { it == '\u0000' } })
    } finally {
        exposedValues.forEach { it.fill('\u0000') }
    }
}
