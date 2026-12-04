package com.passvault.core.devtools

import com.passvault.core.devtools.devvault.DeveloperSecret
import com.passvault.core.devtools.devvault.Reminder
import com.passvault.core.devtools.devvault.certificateExpiry
import com.passvault.core.devtools.devvault.reminder
import com.passvault.core.devtools.localapi.ApiProof
import com.passvault.core.devtools.localapi.ApprovedOperation
import com.passvault.core.devtools.localapi.OperationScope
import com.passvault.core.devtools.localapi.LocalApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URI
import java.time.Duration
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Signature
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.UUID
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class LocalApiTest {
    private val key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()

    @Test
    fun signedLoopbackRequestRejectsReplayExpiryAndRateOverflow() {
        val tls = tlsContext()
        assertFailsWith<IllegalStateException> { LocalApi("broker").start("127.0.0.1", tls) }
        LocalApi("broker", enabled = true).use { api ->
            assertFailsWith<IllegalArgumentException> { api.start("0.0.0.0", tls) }
            val address = api.start("127.0.0.1", tls)
            api.register("client", key.public, "vault", listOf("item"))
            val client = HttpClient.newBuilder().sslContext(tls).build()
            val url = URI("https://127.0.0.1:${address.port}/v1/metadata")
            val token = enroll(client, url)
            val now = System.currentTimeMillis() / 1000
            fun request(
                path: String = url.path,
                body: String = """{"vaultId":"vault"}""",
                nonce: String = UUID.randomUUID().toString().replace("-", ""),
                time: Long = now,
                signingKey: java.security.PrivateKey = key.private,
            ): HttpResponse<String> {
                val proof = ApiProof("broker", "client", token)
                val msg = proof.message("POST", path, nonce, time.toString(), body.toByteArray())
                val signature = Signature.getInstance("Ed25519")
                signature.initSign(signingKey)
                signature.update(msg)
                val request = HttpRequest.newBuilder(url.resolve(path))
                    .header("Authorization", "Bearer $token")
                    .header("Content-Type", "application/json")
                    .header("X-PassVault-Nonce", nonce)
                    .header("X-PassVault-Timestamp", time.toString())
                    .header("X-PassVault-Signature", Base64.getUrlEncoder().encodeToString(signature.sign()))
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build()
                return client.send(request, HttpResponse.BodyHandlers.ofString())
            }
            val other = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
            assertEquals(401, request(signingKey = other.private).statusCode())
            val nonce = "12".repeat(16)
            assertEquals(200, request(nonce = nonce).statusCode())
            assertEquals(401, request(nonce = nonce).statusCode())
            assertEquals(401, request(time = now - 60).statusCode())
            val scope = OperationScope("client", "vault", "item", "run_with_secret", null)
            val unexpectedOutput = "private child output".toCharArray()
            api.registerOperation(ApprovedOperation(scope, { true }, { unexpectedOutput }))
            val params = """{"operationId":"${UUID.randomUUID()}"}"""
            val body = """{"vaultId":"vault","operation":"run_with_secret","itemId":"item","parameters":$params}"""
            val submitted = request("/v1/operations", body)
            assertEquals(202, submitted.statusCode())
            assertEquals(409, request("/v1/operations", body).statusCode())
            val id = Json.parseToJsonElement(submitted.body()).jsonObject.getValue("requestId").jsonPrimitive.content
            val query = """{"requestId":"$id"}"""
            val result = generateSequence { request("/v1/results", query) }.take(8).first { it.statusCode() != 202 }
            assertEquals("""{"status":"completed"}""", result.body())
            assertEquals(true, unexpectedOutput.all { it == '\u0000' })
            assertEquals(404, request("/v1/results", query).statusCode())
            assertEquals(true, (1..40).map { request().statusCode() }.contains(429))
            api.lock()
            assertFailsWith<IllegalStateException> { api.register("client", key.public, "vault", emptyList()) }
        }
    }

    @Test
    fun incompleteAuthenticatedBodyDoesNotBlockAnIndependentRequest() {
        val tls = tlsContext()
        LocalApi("broker", enabled = true).use { api ->
            val port = api.start("127.0.0.1", tls).port
            api.register("client", key.public, "vault", listOf("item"))
            val client = HttpClient.newBuilder().sslContext(tls).build()
            val url = URI("https://127.0.0.1:$port/v1/metadata")
            val token = enroll(client, url)
            val body = """{"vaultId":"vault"}"""
            val time = (System.currentTimeMillis() / 1000).toString()
            fun proof(nonce: String) = Signature.getInstance("Ed25519").run {
                initSign(key.private)
                update(ApiProof("broker", "client", token).message("POST", url.path, nonce, time, body.toByteArray()))
                Base64.getUrlEncoder().encodeToString(sign())
            }
            val stalledNonce = "11".repeat(16)
            (tls.socketFactory.createSocket("127.0.0.1", port) as SSLSocket).use { stalled ->
                stalled.startHandshake()
                val partialHeaders = listOf(
                    "POST /v1/metadata HTTP/1.1", "Host: 127.0.0.1:$port", "Content-Type: application/json",
                    "Authorization: Bearer $token", "Content-Length: ${body.length}", "X-PV-Time: $time",
                    "X-PV-Nonce: $stalledNonce", "X-PV-Proof: ${proof(stalledNonce)}", "", "{",
                ).joinToString("\r\n")
                stalled.outputStream.write(partialHeaders.toByteArray())
                stalled.outputStream.flush()
                val goodNonce = "22".repeat(16)
                val request = HttpRequest.newBuilder(url).timeout(Duration.ofSeconds(3))
                    .header("Authorization", "Bearer $token").header("Content-Type", "application/json")
                    .header("X-PV-Nonce", goodNonce).header("X-PV-Time", time)
                    .header("X-PV-Proof", proof(goodNonce)).POST(HttpRequest.BodyPublishers.ofString(body)).build()
                assertEquals(200, client.send(request, HttpResponse.BodyHandlers.ofString()).statusCode())
                api.lock()
                stalled.soTimeout = 3000
                assertEquals(-1, stalled.inputStream.read())
            }
        }
    }

    @Test
    fun certificateDeadlinesUseLeafNotAfterAndEarlierRotation() {
        val cert = store.getCertificate("localhost") as X509Certificate
        val pem = "-----BEGIN CERTIFICATE-----\n" + Base64.getEncoder().encodeToString(cert.encoded) +
            "\n-----END CERTIFICATE-----"
        val expiry = certificateExpiry(pem)
        assertEquals(cert.notAfter.toInstant().epochSecond, expiry)
        assertEquals(Reminder.OVERDUE, reminder(expiry, expiry))
        assertEquals(Reminder.CRITICAL_7D, reminder(expiry - 7 * 86400, expiry))
        assertEquals(Reminder.WARNING_30D, reminder(expiry - 30 * 86400, expiry))
        assertEquals(Reminder.OK, reminder(expiry - 31 * 86400, expiry))
        assertEquals(Reminder.OVERDUE, reminder(expiry - 31 * 86400, expiry, expiry - 32 * 86400))
    }

    @Test
    fun developerModelsRedactAllFields() {
        val chars = "fixture".toCharArray()
        val bytes = "fixture".toByteArray()
        val values = listOf(
            DeveloperSecret.ApiToken(chars, "fixture"), DeveloperSecret.Certificate("fixture"),
            DeveloperSecret.CloudCredential("fixture", "fixture", chars), DeveloperSecret.SshKey(bytes, bytes),
            DeveloperSecret.PgpKey(bytes, bytes), DeveloperSecret.DatabaseConnection("fixture", "fixture", chars),
            DeveloperSecret.EnvironmentProfile(mapOf("fixture" to "fixture")),
        )
        values.forEach { assertEquals("[redacted developer secret]", it.toString()) }
    }

    private fun enroll(client: HttpClient, base: URI): String {
        fun post(route: String, body: String): HttpResponse<String> {
            val request = HttpRequest.newBuilder(base.resolve(route))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build()
            return client.send(request, HttpResponse.BodyHandlers.ofString())
        }
        val response = post("/v1/challenges", """{"clientId":"client"}""")
        assertEquals(200, response.statusCode())
        val challenge = Json.parseToJsonElement(response.body()).jsonObject
        val id = challenge.getValue("challengeId").jsonPrimitive.content
        val nonce = challenge.getValue("nonce").jsonPrimitive.content
        val bytes = java.io.ByteArrayOutputStream()
        java.io.DataOutputStream(bytes).use { out ->
            for (field in listOf("pv-session-v1", id, nonce, "client", "broker", "pv-api-v1")) {
                out.writeInt(field.length)
                out.writeBytes(field)
            }
        }
        val signer = Signature.getInstance("Ed25519")
        signer.initSign(key.private)
        signer.update(bytes.toByteArray())
        val signature = Base64.getUrlEncoder().withoutPadding().encodeToString(signer.sign())
        val body = """{"challengeId":"$id","clientId":"client","signature":"$signature"}"""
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
