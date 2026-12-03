package com.passvault.desktop

import com.passvault.core.devtools.localapi.ApiProof
import com.passvault.core.domain.model.SessionId
import com.passvault.core.domain.model.VaultSessionState
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Signature
import java.util.Base64
import java.util.UUID
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class DesktopDeveloperToolsHostTest {
    private val key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    private val unlocked = VaultSessionState.Unlocked(SessionId("first"))
    private val states = MutableStateFlow<VaultSessionState>(VaultSessionState.Locked())

    @Test
    fun `startup and unlock leave the listener disabled and stale approvals are refused`() = runTest {
        val registration = LocalApiEnrollment(tlsContext(), key.public, "vault", emptyList())
        DesktopDeveloperToolsHost(states, backgroundScope).use { host ->
            assertNull(host.endpoint())
            var prompted = false
            assertNull(host.enable(unlocked, registration) { prompted = true; true })
            assertEquals(false, prompted)
            states.value = unlocked
            assertNull(host.endpoint())
            assertNull(host.enable(unlocked, registration) { false })
            assertNull(host.enable(unlocked, registration) {
                states.value = VaultSessionState.Locked()
                true
            })
            assertNull(host.endpoint())
        }
    }

    @Test
    fun `lock revokes a signed session and session replacement and shutdown close the socket`() = runTest {
        val tls = tlsContext()
        val registration = LocalApiEnrollment(tls, key.public, "vault", emptyList())
        states.value = unlocked
        DesktopDeveloperToolsHost(states, backgroundScope).use { host ->
            val first = assertNotNull(host.enable(unlocked, registration) { true })
            assertEquals("127.0.0.1", first.address.hostAddress)
            val client = HttpClient.newBuilder().sslContext(tls).build()
            val base = URI("https://127.0.0.1:${first.port}")
            val token = enroll(client, base)
            assertEquals(200, metadata(client, first, token))
            states.value = VaultSessionState.Locked()
            assertClosed(first)
            val secondSession = VaultSessionState.Unlocked(SessionId("second"))
            states.value = secondSession
            assertNull(host.endpoint())
            val second = assertNotNull(host.enable(secondSession, registration) { true })
            assertEquals(401, metadata(client, second, token))
            states.value = unlocked
            assertClosed(second)
            val third = assertNotNull(host.enable(unlocked, registration) { true })
            host.close()
            assertClosed(third)
            assertNull(host.enable(unlocked, registration) { true })
        }
    }

    private fun assertClosed(address: InetSocketAddress) {
        assertFailsWith<ConnectException> { Socket().use { it.connect(address, 1000) } }
    }

    private fun metadata(client: HttpClient, address: InetSocketAddress, token: String): Int {
        val path = "/v1/metadata"
        val body = """{"vaultId":"vault"}"""
        val nonce = UUID.randomUUID().toString().replace("-", "")
        val timestamp = java.time.Instant.now().epochSecond.toString()
        val message = ApiProof("desktop", "cli", token).message("POST", path, nonce, timestamp, body.toByteArray())
        val signature = Signature.getInstance("Ed25519").run {
            initSign(key.private)
            update(message)
            Base64.getUrlEncoder().withoutPadding().encodeToString(sign())
        }
        val request = HttpRequest.newBuilder(URI("https://127.0.0.1:${address.port}$path"))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer $token")
            .header("X-PV-Nonce", nonce)
            .header("X-PV-Time", timestamp)
            .header("X-PV-Proof", signature)
            .POST(HttpRequest.BodyPublishers.ofString(body)).build()
        return client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()
    }

    private fun enroll(client: HttpClient, base: URI): String {
        fun post(route: String, body: String): HttpResponse<String> {
            val request = HttpRequest.newBuilder(base.resolve(route))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build()
            return client.send(request, HttpResponse.BodyHandlers.ofString())
        }
        val response = post("/v1/challenges", """{"clientId":"cli"}""")
        assertEquals(200, response.statusCode())
        val challenge = Json.parseToJsonElement(response.body()).jsonObject
        val id = challenge.getValue("challengeId").jsonPrimitive.content
        val nonce = challenge.getValue("nonce").jsonPrimitive.content
        val bytes = java.io.ByteArrayOutputStream()
        java.io.DataOutputStream(bytes).use { out ->
            for (field in listOf("pv-session-v1", id, nonce, "cli", "desktop", "pv-api-v1")) {
                out.writeInt(field.length)
                out.writeBytes(field)
            }
        }
        val signer = Signature.getInstance("Ed25519")
        signer.initSign(key.private)
        signer.update(bytes.toByteArray())
        val signature = Base64.getUrlEncoder().withoutPadding().encodeToString(signer.sign())
        val body = """{"challengeId":"$id","clientId":"cli","signature":"$signature"}"""
        val session = post("/v1/sessions", body)
        assertEquals(200, session.statusCode())
        assertEquals(401, post("/v1/sessions", body).statusCode())
        return Json.parseToJsonElement(session.body()).jsonObject.getValue("token").jsonPrimitive.content
    }

    private fun tlsContext(): SSLContext {
        val km = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        km.init(store, password.toCharArray())
        val tm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tm.init(store)
        return SSLContext.getInstance("TLS").apply { init(km.keyManagers, tm.trustManagers, null) }
    }

    private companion object {
        val password = UUID.randomUUID().toString()
        val store: KeyStore by lazy {
            val dir = Files.createTempDirectory("pv-tls-fixture")
            val path = dir.resolve("test.p12")
            try {
                val tool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString()
                val process = ProcessBuilder(
                    tool, "-genkeypair", "-alias", "localhost", "-keyalg", "EC", "-dname", "CN=localhost",
                    "-ext", "SAN=IP:127.0.0.1", "-storetype", "PKCS12", "-keystore", path.toString(),
                    "-storepass", password,
                ).start()
                check(process.waitFor() == 0)
                KeyStore.getInstance(path.toFile(), password.toCharArray())
            } finally {
                Files.deleteIfExists(path)
                Files.delete(dir)
            }
        }
    }
}
