package com.passvault.desktop.provider

import com.passvault.core.crypto.PasswordGenerator
import com.passvault.core.crypto.PasswordGenerationOptions
import com.passvault.core.security.ClipboardService
import com.passvault.desktop.DesktopDialogText
import com.passvault.provider.Candidate
import com.passvault.provider.CandidatePage
import com.passvault.provider.CandidateQuery
import com.passvault.provider.ProviderContext
import com.passvault.provider.ProviderPort
import com.passvault.provider.RequestedField
import com.passvault.provider.Resolved
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

class DesktopRequestsTest {
    @Test
    fun `native copy returns timing only and asks for approval in Arabic`() = runTest {
        val port = CopyPort()
        val clipboard = RecordingClipboard()
        val binding = assertNotNull(DesktopBrokerSessions(port).open())
        val requests = copyRequests(clipboard) { prompt ->
            assertTrue("نسخ كلمة المرور" in prompt)
            assertTrue("\u2066https://example.com\u2069" in prompt)
            assertTrue("\u206618f83c40-bd31-4318-b280-28347f1bb342\u2069" in prompt)
            true
        }
        val reply = requests.dispatch(copyRequest, binding).jsonObject
        assertEquals(setOf("copied", "clearAfterSeconds"), reply.keys)
        assertFalse("fixture-secret" in reply.toString())
        assertEquals("fixture-secret" to 12_000L, clipboard.lastCopy)
        assertTrue(port.releasedSecret.all { it == '\u0000' })
    }

    @Test
    fun `locking during native consent prevents password resolution`() = runTest {
        val port = CopyPort()
        val clipboard = RecordingClipboard()
        val binding = assertNotNull(DesktopBrokerSessions(port).open())
        val requests = copyRequests(clipboard) {
            port.generation = null
            true
        }
        assertFailsWith<IllegalStateException> { requests.dispatch(copyRequest, binding) }
        assertEquals(false, port.resolved)
        assertEquals(null, clipboard.lastCopy)
    }

    private fun copyRequests(clipboard: ClipboardService, approve: (String) -> Boolean) =
        DesktopRequests(
            object : PasswordGenerator {
                override suspend fun generate(options: PasswordGenerationOptions): Result<String> =
                    error("Unused password generator")
            },
            clipboard, { 12 }, approve, { _, _ -> null },
            dialogText = { DesktopDialogText(Locale.forLanguageTag("ar")) },
        )

    private class RecordingClipboard : ClipboardService {
        var lastCopy: Pair<String, Long>? = null
        override suspend fun copySensitive(text: String, timeoutMs: Long) { lastCopy = text to timeoutMs }
        override suspend fun copy(text: String) = Unit
        override suspend fun clear() { lastCopy = null }
        override suspend fun containsSensitive() = lastCopy != null
    }

    private class CopyPort : ProviderPort {
        var generation: String? = "unlocked"
        val releasedSecret = "fixture-secret".toCharArray()
        var resolved = false

        override suspend fun session() = generation
        override suspend fun vaultId() = "main"
        override suspend fun candidates(context: ProviderContext, fields: Set<RequestedField>) = emptyList<Candidate>()
        override suspend fun page(context: ProviderContext, fields: Set<RequestedField>, query: CandidateQuery) =
            CandidatePage(emptyList(), null)

        override suspend fun resolve(
            context: ProviderContext, handle: String, fields: Set<RequestedField>,
        ): Resolved {
            check(!resolved && fields == setOf(RequestedField.PASSWORD) && handle == "test-handle")
            resolved = true
            return Resolved(mapOf(RequestedField.PASSWORD to releasedSecret), null)
        }

        override suspend fun propose(
            context: ProviderContext, username: CharArray, password: CharArray, selected: String?,
        ): String? = null

        override suspend fun commit(context: ProviderContext, handle: String) = Unit

        override fun revoke(client: String?) = Unit
    }

    private companion object {
        val copyRequest = Json.parseToJsonElement(
            """{"id":"18f83c40-bd31-4318-b280-28347f1bb342","verb":"copySecret","handle":"test-handle",
                "context":{"origin":"https://example.com","frameId":0,"tabId":1,"documentToken":"doc"}}""",
        ).jsonObject
    }
}
