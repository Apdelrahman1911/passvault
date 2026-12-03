package com.passvault.desktop.provider

import com.passvault.core.database.attachment.AttachmentLifecycleManager
import com.passvault.core.database.attachment.DatabaseOnlyAttachmentLifecycleManager
import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.passvault.core.database.VaultDatabase
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.domain.repository.CredentialRepository
import com.passvault.core.domain.repository.VaultRepository
import com.passvault.desktop.di.desktopModule
import com.passvault.provider.ProviderContext
import com.passvault.provider.ProviderPort
import com.passvault.provider.RequestedField
import com.passvault.provider.Target
import com.passvault.shared.di.AppModule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class ProviderRepositoryIntegrationTest {
    @Test
    fun realRepositoryBindsReleaseChecksRevisionAndRevokesOnLock(): Unit = runBlocking {
        val database = Room.inMemoryDatabaseBuilder<VaultDatabase>().setDriver(BundledSQLiteDriver()).build()
        val app = koinApplication {
            modules(AppModule.getAllModules(desktopModule))
            modules(module {
                single<VaultDatabase> { database }
                single<AttachmentLifecycleManager> { DatabaseOnlyAttachmentLifecycleManager }
            })
        }
        val secret = SensitiveText.from("Local-Test-Password-1984!")
        try {
            val vault = app.koin.get<VaultRepository>()
            val sessions = app.koin.get<DesktopBrokerSessions>()
            assertNull(sessions.open())
            vault.create(secret).getOrThrow()
            vault.unlock(secret).getOrThrow()
            val binding = requireNotNull(sessions.open())
            assertEquals(true, binding.isCurrent())
            assertEquals("DesktopBrokerSessions.Binding([REDACTED])", binding.toString())
            val port = app.koin.get<ProviderPort>()
            val target = Target("https://example.com", false)
            val context = ProviderContext(target, "client", "tab", requireNotNull(port.session()))
            val user = "test".toCharArray()
            val password = "first-password".toCharArray()
            val created = requireNotNull(port.propose(context, user, password, null))
            port.commit(context, created)
            assertNull(port.propose(context, user, password, null))
            val requests = DesktopRequests(port, app.koin.get(), { true })
            verifyBrowserSelection(requests, context)
            val fields = setOf(RequestedField.PASSWORD)
            val first = port.candidates(context, fields).single()
            port.resolve(context, first.handle, fields).use { result ->
                assertEquals("first-password", result.values.getValue(RequestedField.PASSWORD).concatToString())
            }
            assertFailsWith<IllegalArgumentException> { port.resolve(context, first.handle, fields) }
            val second = port.candidates(context, fields).single()
            val update = requireNotNull(port.propose(context, user, "changed".toCharArray(), second.handle))
            val repository = app.koin.get<CredentialRepository>()
            repository.updateFavorite(repository.getAllSummaries().getOrThrow().single().id, true).getOrThrow()
            assertFailsWith<IllegalStateException> { port.commit(context, update) }
            val stale = port.candidates(context, fields).single()
            vault.lock().getOrThrow()
            assertNull(sessions.open())
            assertEquals(false, binding.isCurrent())
            vault.unlock(secret).getOrThrow()
            assertEquals(false, binding.isCurrent())
            assertFailsWith<RuntimeException> { port.resolve(context, stale.handle, fields) }
        } finally {
            secret.clear()
            app.koin.get<CoroutineScope>().cancel()
            app.close()
            database.close()
        }
    }
    private suspend fun verifyBrowserSelection(requests: DesktopRequests, context: ProviderContext) {
        val document = """{"origin":"https://example.com","frameId":0,"tabId":1,"documentToken":"doc"}"""
        fun request(verb: String, extra: String = "") = Json.parseToJsonElement(
            """{"id":"ec28323d-07f5-4161-be4a-ac9429310210","verb":"$verb","context":$document$extra}""",
        ).jsonObject
        val reply = requests.dispatch(request("list"), "browser", context.generation).jsonObject
        val handle = reply.getValue("items").jsonArray.single().jsonObject.getValue("handle").jsonPrimitive.content
        val selection = request("fill", ""","handle":"$handle","fields":["password"],"action":"fill"""")
        val result = requests.dispatch(selection, "browser", context.generation).jsonObject
        assertEquals(setOf("password"), result.keys)
        assertEquals("first-password", result.getValue("password").jsonPrimitive.content)
        assertFailsWith<IllegalArgumentException> { requests.dispatch(selection, "browser", context.generation) }
    }

}
