package com.passvault.cli

import com.passvault.core.devtools.env.FieldRef
import com.passvault.core.devtools.localapi.ApprovedOperation
import com.passvault.core.devtools.localapi.LocalApi
import com.passvault.core.devtools.localapi.OperationScope
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.util.ServiceLoader
import java.util.UUID
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class LocalApiSessionProviderTest {
    @Test
    fun discoversProviderAndRequiresExplicitActivation() {
        assertIs<LocalApiSessionProvider>(ServiceLoader.load(CliSessionProvider::class.java).single())
        val disabled = LocalApiSessionProvider { name ->
            assertEquals("PASSVAULT_CLI_ENABLED", name)
            "true"
        }
        assertNull(disabled.connect())
        val errors = ByteArrayOutputStream()
        assertEquals(3, PassVaultCli(disabled.connect(), errors = PrintStream(errors)).execute(listOf("list")))
        assertContains(errors.toString(), "enable its Local API")
    }

    @Test
    fun rejectsNonLoopbackConfigurationWithoutEchoingIt() {
        val canary = "secret.invalid"
        val provider = LocalApiSessionProvider {
            when (it) {
                "PASSVAULT_CLI_ENABLED", "PASSVAULT_CLI_PORT" -> "1"
                "PASSVAULT_CLI_HOST" -> canary
                else -> error("Unexpected configuration access")
            }
        }
        val failure = assertFailsWith<BrokerUnavailable> { provider.connect() }
        assertFalse(canary in failure.stackTraceToString() + provider)
        assertNull(failure.cause)
    }

    @Test
    fun readsOnlyApprovedFieldsOverAuthenticatedTlsAndFailsClosedAfterLock() {
        val dir = Files.createTempDirectory("pv-cli")
        val storePath = dir.resolve("tls.p12")
        val cert = dir.resolve("broker.cer")
        val keyFile = Files.createTempFile(dir, "client", ".der")
        val password = UUID.randomUUID().toString()
        val value = "synthetic-private-field"
        try {
            val keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString()
            val process = ProcessBuilder(
                keytool, "-genkeypair", "-alias", "broker", "-keyalg", "EC", "-dname", "CN=broker",
                "-ext", "SAN=IP:127.0.0.1", "-storetype", "PKCS12", "-keystore", storePath.toString(),
                "-storepass", password,
            ).start()
            assertEquals(0, process.waitFor())
            val store = KeyStore.getInstance(storePath.toFile(), password.toCharArray())
            val km = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            km.init(store, password.toCharArray())
            val tls = SSLContext.getInstance("TLS").apply { init(km.keyManagers, null, null) }
            Files.write(cert, store.getCertificate("broker").encoded)
            val client = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
            Files.write(keyFile, client.private.encoded)
            LocalApi("broker", enabled = true).use { api ->
                val port = api.start("127.0.0.1", tls).port
                api.register("client", client.public, "vault", listOf("item"))
                val scope = OperationScope("client", "vault", "item", "read_field", "password")
                api.registerOperation(ApprovedOperation(scope, { true }, { value.toCharArray() }))
                val settings = mapOf(
                    "ENABLED" to "1", "PORT" to port.toString(), "BROKER" to "broker", "CLIENT" to "client",
                    "VAULT" to "vault", "KEY" to keyFile.toString(), "CERT" to cert.toString(),
                )
                val provider = LocalApiSessionProvider { settings[it.removePrefix("PASSVAULT_CLI_")] }
                val session = assertNotNull(provider.connect())
                assertEquals(listOf("item"), session.list(null, null))
                val ref = FieldRef("vault", "item", "password")
                assertEquals(value, session.resolve(ref).concatToString())
                val denied = assertFailsWith<IllegalStateException> { session.resolve(ref.copy(field = "api_token")) }
                assertFalse(value in denied.stackTraceToString() + session + provider)
                (session as AutoCloseable).close()
                assertFailsWith<IllegalStateException> { session.list(null, null) }
                val active = assertNotNull(provider.connect())
                api.lock()
                assertFailsWith<BrokerUnavailable> { active.list(null, null) }
                val stopped = assertFailsWith<BrokerUnavailable> { provider.connect() }
                assertEquals(BROKER_HELP, stopped.message)
                assertNull(stopped.cause)
            }
        } finally {
            listOf(keyFile, cert, storePath, dir).forEach(Files::deleteIfExists)
        }
    }
}
