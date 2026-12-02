package com.passvault.desktop.provider

import java.math.BigInteger
import java.nio.file.Files
import java.net.UnixDomainSocketAddress
import java.nio.channels.SocketChannel
import java.nio.channels.Channels
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.security.KeyFactory
import java.security.KeyPair
import java.security.spec.NamedParameterSpec
import java.security.spec.XECPrivateKeySpec
import java.security.spec.XECPublicKeySpec
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Captured from nativeProtocol.ts with deterministic static/ephemeral seeds 1, 2, 3, and 4. */
class NoiseResponderTest {
    private val first = bytes("Xf7dO2vUf2+ijuFdlp1bsOpTd01Ii9r53xxuASSz7yI=")
    private val second = bytes(
        "rAGyIJ6GNU+4UyN7XeD0+rE8f8v0M6YcAZNpYX/s8QuF6YfzNFYcSUKmGrLM5NIXZShR" +
            "XOkKRMyYLTOeqAmFUrATjhDFc3HJjIBhpdtYIa9QlwSOLCEqDzRkUO/k4rdF",
    )
    private val third = bytes(
        "w+YVvoQoG/DicyNw/6K+zYEQVI4NVAuwHeZINNgSaPNVl/H6Xv8/4HkRtK6LuC1aVBx4kVVYGMlFwCMrtIhm3Q==",
    )
    private val pin = "pOCSkrZRwni5dyxWn1+puxPZBrRqtoyd+dwrRAn4ogk="

    @Test
    fun matchesBrowserTranscriptComparisonPeerAndApproval() {
        for (previous in listOf(null, pin)) {
            responder(previous).use {
                assertContentEquals(second, it.respond(first))
                assertEquals(pin, it.finishHandshake(third))
                assertEquals("excuse item remind swarm confirm hat", it.words())
                assertEquals(48, it.approve().size)
                it.acceptApproval(bytes("xhxb6OnIuvF1NaDZSVWeX8bFDFKDRPlpGv1NvqUqOjnXNbBWoaoJc/HIKo9GdS4M")).close()
            }
        }
    }

    @Test
    fun changedPeerClosesHandshake() {
        responder("different").use {
            it.respond(first)
            assertFailsWith<IllegalArgumentException> { it.finishHandshake(third) }
            assertFailsWith<IllegalStateException> { it.approve() }
        }
    }

    @Test
    fun nativeRelayPairsAndReconnectsOnUnixSocket() {
        if ("unix" !in java.nio.file.FileSystems.getDefault().supportedFileAttributeViews()) return
        val dir = Files.createTempDirectory("pv-handshake").toRealPath()
        val executor = Executors.newScheduledThreadPool(2)
        val profile = BrowserRegistration("firefox", "vault@example.org")
        val window = PairingWindow()
        var saved: String? = null
        var comparisons = 0
        val trust = object : BrowserTrust {
            override fun currentPin(registration: BrowserRegistration) = saved
            override fun compare(registration: BrowserRegistration, words: String): Boolean {
                comparisons++
                return words == "excuse item remind swarm confirm hat"
            }
            override fun confirmPin(
                registration: BrowserRegistration, previous: String?, authenticated: String,
            ): Boolean {
                saved = authenticated
                return true
            }
        }
        val identity = pair(2, "zo060cy2M+x7cMF4FKXHbs0CloUFDTRHRboFhw5YfVk=")
        val connection = NativeConnection(profile, identity, window, executor, trust, ::responder)
        try {
            DesktopProviderBroker.bind(dir).use { broker ->
                window.start(profile)
                repeat(2) {
                    val finished = executor.submit {
                        broker.serveOne { peer, _ -> connection.authenticate(peer).close() }
                    }
                    SocketChannel.open(UnixDomainSocketAddress.of(dir.resolve("broker.sock"))).use(::exchange)
                    finished.get(5, TimeUnit.SECONDS)
                }
            }
            assertEquals(pin, saved)
            assertEquals(1, comparisons)
        } finally {
            executor.shutdownNow()
            Files.delete(dir)
        }
    }

    private fun exchange(socket: SocketChannel) {
        val input = Channels.newInputStream(socket)
        val output = Channels.newOutputStream(socket)
        fun send(type: String, encoded: String) =
            NativeEnvelope.write(output, """{"data":"$encoded","type":"$type"}""")
        val encoder = Base64.getEncoder()
        send("noise", encoder.encodeToString(first))
        assertEquals("""{"type":"noise","data":"${encoder.encodeToString(second)}"}""", NativeEnvelope.read(input))
        send("noise", encoder.encodeToString(third))
        val approval = NativeEnvelope.read(input)
        kotlin.test.assertTrue(approval.startsWith("""{"type":"approval","data":"""))
        send("approval", "xhxb6OnIuvF1NaDZSVWeX8bFDFKDRPlpGv1NvqUqOjnXNbBWoaoJc/HIKo9GdS4M")
    }

    private fun responder(pin: String?) = NoiseResponder(
        pair(2, "zo060cy2M+x7cMF4FKXHbs0CloUFDTRHRboFhw5YfVk="), "firefox", "vault@example.org", pin,
        pair(4, "rAGyIJ6GNU+4UyN7XeD0+rE8f8v0M6YcAZNpYX/s8Qs="),
    )

    private fun pair(seed: Byte, public: String): KeyPair {
        val factory = KeyFactory.getInstance("X25519")
        val params = NamedParameterSpec.X25519
        return KeyPair(
            factory.generatePublic(XECPublicKeySpec(params, BigInteger(1, bytes(public).reversedArray()))),
            factory.generatePrivate(XECPrivateKeySpec(params, ByteArray(32) { seed })),
        )
    }

    private fun bytes(value: String) = Base64.getDecoder().decode(value)
}
