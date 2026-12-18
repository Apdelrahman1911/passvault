package com.passvault.feature.credential.presentation

import app.cash.turbine.test
import com.passvault.core.crypto.SecurePasswordGenerator
import com.passvault.core.testing.TestData
import com.passvault.core.testing.fakes.FakeCredentialRepository
import com.passvault.core.testing.fakes.FakeCryptoEngine
import com.passvault.core.testing.fakes.FakeFolderRepository
import com.passvault.core.testing.fakes.FakeTagRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class CredentialTotpSaveTest {

    private lateinit var dispatcher: TestDispatcher
    private lateinit var repository: FakeCredentialRepository
    private lateinit var folderRepository: FakeFolderRepository

    @BeforeTest
    fun setUp() {
        dispatcher = StandardTestDispatcher()
        Dispatchers.setMain(dispatcher)
        repository = FakeCredentialRepository()
        folderRepository = FakeFolderRepository()
    }

    @AfterTest
    fun tearDown() {
        repository.reset()
        dispatcher.scheduler.runCurrent()
        Dispatchers.resetMain()
    }

    @Test
    fun `saving an edited credential auto-commits pending manual TOTP input and emits SaveCompleted`() =
        runTest(dispatcher) {
            val credential = TestData.credential(id = "totp-auto-commit").copy(isFavorite = true)
            repository.setupCredentials(credential)
            val viewModel = CredentialViewModel(
                credentialRepository = repository,
                folderRepository = folderRepository,
                tagRepository = FakeTagRepository(),
                passwordGenerator = SecurePasswordGenerator(FakeCryptoEngine()),
            )
            viewModel.loadCredential(credential.id, includeHistory = false, startTotpTicker = false)
            runCurrent()

            viewModel.onEvent(
                CredentialViewModel.CredentialEvent.OnTotpSetupInputChanged("JBSWY3DPEHPK3PXP"),
            )
            viewModel.effect.test {
                viewModel.onEvent(CredentialViewModel.CredentialEvent.OnSaveClick)
                runCurrent()
                assertEquals(
                    CredentialViewModel.CredentialEffect.SaveCompleted(credential.id),
                    awaitItem(),
                )
                cancelAndIgnoreRemainingEvents()
            }

            val stored = repository.getById(credential.id).getOrThrow()
            assertEquals("JBSWY3DPEHPK3PXP", stored?.totp?.secret?.toStringUnsafe())
            viewModel.clearForLock()
        }
}
