package com.passvault.feature.credential.presentation

import com.passvault.core.crypto.SecurePasswordGenerator
import com.passvault.core.domain.model.CredentialType
import com.passvault.core.domain.model.PasswordHistoryEntry
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.testing.TestData
import com.passvault.core.testing.fakes.FakeCredentialRepository
import com.passvault.core.testing.fakes.FakeCryptoEngine
import com.passvault.core.testing.fakes.FakeFolderRepository
import com.passvault.core.testing.fakes.FakeTagRepository
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain

@OptIn(ExperimentalCoroutinesApi::class)
class CredentialOrganizationTest {

    private lateinit var dispatcher: TestDispatcher
    private lateinit var repository: FakeCredentialRepository
    private val tags = FakeTagRepository()

    @BeforeTest
    fun setUp() {
        dispatcher = StandardTestDispatcher()
        Dispatchers.setMain(dispatcher)
        repository = FakeCredentialRepository()
    }

    @AfterTest
    fun tearDown() {
        repository.reset()
        dispatcher.scheduler.runCurrent()
        Dispatchers.resetMain()
    }

    @Test
    fun `available tags can be assigned and removed`() = runTest(dispatcher) {
        val tag = TestData.tag()
        tags.setupTags(tag)
        val vm = createViewModel()
        vm.createNewCredential(CredentialType.Login)
        runCurrent()
        assertEquals(listOf(tag), vm.state.value.availableTags)
        vm.onEvent(CredentialViewModel.CredentialEvent.OnTitleChanged("Tagged"))
        vm.onEvent(CredentialViewModel.CredentialEvent.OnTagsChanged(listOf(tag.id.value)))
        vm.onEvent(CredentialViewModel.CredentialEvent.OnSaveClick)
        runCurrent()
        val saved = repository.getAllCredentials().single()
        assertEquals(setOf(tag.id), saved.tagIds)
        vm.loadCredential(saved.id)
        runCurrent()
        vm.onEvent(CredentialViewModel.CredentialEvent.OnTagsChanged(emptyList()))
        vm.onEvent(CredentialViewModel.CredentialEvent.OnSaveClick)
        runCurrent()
        assertTrue(repository.getAllCredentials().single().tagIds.isEmpty())
    }

    @Test
    fun `clearing the viewer wipes its history copy and preserves the stored entry`() = runTest(dispatcher) {
        val entry = PasswordHistoryEntry(SensitiveText.from("old-secret"), TestData.now)
        val credential = TestData.credential().copy(passwordHistory = listOf(entry))
        repository.setupCredentials(credential)
        val viewModel = createViewModel()
        viewModel.loadCredential(credential.id)
        runCurrent()
        val state = viewModel.state.value
        val previous = state.passwordHistory.single().password
        assertEquals("old-secret", previous.toStringUnsafe())
        viewModel.clearForLock()
        assertTrue(viewModel.state.value.passwordHistory.isEmpty())
        assertTrue(previous.withExposed { chars -> chars.all { it == '\u0000' } })
        val stored = repository.getAllCredentials().single()
        assertEquals("old-secret", stored.passwordHistory.single().password.toStringUnsafe())
    }

    private fun createViewModel() = CredentialViewModel(
        credentialRepository = repository,
        folderRepository = FakeFolderRepository(),
        passwordGenerator = SecurePasswordGenerator(FakeCryptoEngine()),
        tagRepository = tags,
    )
}
