package com.passvault.desktop.provider

import com.passvault.core.database.attachment.AttachmentLifecycleManager
import com.passvault.core.database.attachment.DatabaseOnlyAttachmentLifecycleManager
import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.passvault.core.database.VaultDatabase
import com.passvault.core.domain.model.CredentialId
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.domain.provider.RevocationGenerationTracker
import com.passvault.core.security.ClipboardService
import java.util.UUID
import java.util.Base64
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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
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
            val clipboard = RecordingClipboard()
            val passkeys = DesktopPasskeys({ app.koin.get() }, RevocationGenerationTracker())
            val requests = DesktopRequests(
                app.koin.get(), clipboard, { 30 }, { true }, { _, _ -> null }, { passkeys }, { true },
            )
            verifyBrowserSelection(requests, binding, clipboard)
            verifyPasskeys(requests, binding)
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
            verifyPagination(requests, requireNotNull(sessions.open()), repository)
        } finally {
            secret.clear()
            app.koin.get<CoroutineScope>().cancel()
            app.close()
            database.close()
        }
    }
    private suspend fun verifyBrowserSelection(
        requests: DesktopRequests, binding: DesktopBrokerSessions.Binding, clipboard: RecordingClipboard,
    ) {
        val reply = requests.dispatch(request("list"), binding).jsonObject
        val item = reply.getValue("items").jsonArray.single().jsonObject
        val handle = item.getValue("handle").jsonPrimitive.content
        val copy = request("copySecret", ""","handle":"$handle"""")
        val result = requests.dispatch(copy, binding).jsonObject
        assertEquals(setOf("copied", "clearAfterSeconds"), result.keys)
        assertEquals("true", result.getValue("copied").jsonPrimitive.content)
        assertEquals("first-password" to 30_000L, clipboard.write)
        assertFailsWith<IllegalArgumentException> { requests.dispatch(copy, binding) }
        val refresh = requests.dispatch(request("list"), binding).jsonObject
        val next = refresh.getValue("items").jsonArray.single().jsonObject
        assertEquals(item["selectionId"], next["selectionId"])
        val fresh = next.getValue("handle").jsonPrimitive.content
        val copyArguments = ""","handle":"$fresh","fields":["password"],"action":"copy""""
        val legacyCopy = request("fill", copyArguments)
        assertFailsWith<IllegalArgumentException> { requests.dispatch(legacyCopy, binding) }
        val fill = request("fill", ""","handle":"$fresh","fields":["password"],"action":"fill"""")
        val filled = requests.dispatch(fill, binding).jsonObject
        assertEquals("first-password", filled.getValue("password").jsonPrimitive.content)
    }

    private suspend fun verifyPasskeys(requests: DesktopRequests, binding: DesktopBrokerSessions.Binding) {
        val options = """{"challenge":"AAAAAAAAAAAAAAAAAAAAAA","rp":{"id":"example.com"},"user":{"id":"AQ"},
            "pubKeyCredParams":[{"alg":-7,"type":"public-key"}]}""".trimIndent()
        val create = ceremony("passkeyCreate", 4, options)
        val registered = requests.dispatch(create, binding).jsonObject
        assertEquals("4", registered.getValue("requestId").jsonPrimitive.content)
        val list = request("passkeyList", ""","rpId":"example.com"""")
        val listed = requests.dispatch(list, binding).jsonObject
        assertEquals(setOf("name"), listed.getValue("items").jsonArray.single().jsonObject.keys)
        assertFailsWith<IllegalArgumentException> { requests.dispatch(create, binding) }
        val get = ceremony(
            "passkeyGet", 5, """{"rpId":"example.com","challenge":"AQAAAAAAAAAAAAAAAAAAAA"}""",
        )
        val assertion = requests.dispatch(get, binding).jsonObject
        val response = Json.parseToJsonElement(assertion.getValue("responseJson").jsonPrimitive.content).jsonObject
        val fields = response.getValue("response").jsonObject
        val clientData = Base64.getUrlDecoder().decode(fields.getValue("clientDataJSON").jsonPrimitive.content)
        assertEquals("https://example.com", Json.parseToJsonElement(clientData.decodeToString())
            .jsonObject.getValue("origin").jsonPrimitive.content)
        assertFailsWith<IllegalArgumentException> {
            requests.dispatch(ceremony("passkeyGet", 6, """{"rpId":"other.com","challenge":"AQ"}"""), binding)
        }
    }

    private fun ceremony(verb: String, id: Int, details: String): JsonObject = JsonObject(
        request(verb) + buildJsonObject {
            put("rpId", "example.com")
            put("requestId", id)
            put("requestDetailsJson", details)
        },
    )

    private suspend fun verifyPagination(
        requests: DesktopRequests, binding: DesktopBrokerSessions.Binding, repository: CredentialRepository,
    ) {
        val id = repository.getAllSummaries().getOrThrow().single().id
        val existing = requireNotNull(repository.getById(id).getOrThrow())
        try {
            repeat(23) { index ->
                val newId = CredentialId(UUID.randomUUID().toString())
                repository.save(existing.copy(id = newId, title = "Matches $index")).getOrThrow()
            }
        } finally {
            existing.clearSensitiveValues()
        }
        val found = mutableSetOf<String>()
        var cursor: String? = null
        do {
            val extra = buildJsonObject {
                put("searchQuery", "Matches")
                put("limit", 10)
                put("cursor", cursor)
            }
            val page = requests.dispatch(JsonObject(request("list") + extra), binding).jsonObject
            page.getValue("items").jsonArray.forEach {
                check(found.add(it.jsonObject.getValue("selectionId").jsonPrimitive.content))
            }
            cursor = (page["nextCursor"] as? kotlinx.serialization.json.JsonPrimitive)
                ?.takeIf { it.isString }?.content
        } while (cursor != null)
        assertEquals(23, found.size)
    }

    private fun request(verb: String, extra: String = ""): JsonObject = Json.parseToJsonElement(
        """{"id":"${UUID.randomUUID()}","verb":"$verb",
           "context":{"origin":"https://example.com","frameId":0,"tabId":1,"documentToken":"doc"}$extra}""",
    ).jsonObject

    private class RecordingClipboard : ClipboardService {
        var write: Pair<String, Long>? = null
        override suspend fun copySensitive(text: String, timeoutMs: Long) { write = text to timeoutMs }
        override suspend fun copy(text: String) = Unit
        override suspend fun clear() { write = null }
        override suspend fun containsSensitive() = write != null
    }
}
