package com.passvault.desktop.provider

import com.passvault.core.domain.model.SessionId
import com.passvault.core.domain.model.VaultSessionState
import com.passvault.desktop.quickaccess.QuickAccessController
import com.passvault.provider.Candidate
import com.passvault.provider.ProviderContext
import com.passvault.provider.Target
import com.ionspin.kotlin.crypto.LibsodiumInitializer
import kotlinx.coroutines.test.runTest
import kotlin.test.assertContentEquals
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.RandomAccessFile
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.Channels
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import com.sun.jna.Platform
import com.sun.security.auth.module.NTSystem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class DesktopProviderBrokerTest {
    @Test
    fun opensAndSealsExtensionTransportVectorsAndClosesOnReplay() = runTest {
        LibsodiumInitializer.initialize()
        val keys = ByteArray(96) { it.toByte() }
        val session = NativeSession(keys, ByteArray(32))
        val status = """{"verb":"status"}""".encodeToByteArray()
        val request = NativeFrame("0", "JVfWOKSl1WjciENb884X3ZJshwqjB6wFMnDQjMyT7ttF")
        assertContentEquals(status, session.open(request))
        assertEquals(NativeFrame("0", "nnDWGTk6Frz1Gxs5QakrbbCERKB48u/Tqa/kt+ecmIRj"), session.seal(status))
        assertFailsWith<IllegalArgumentException> { session.open(request) }
        assertContentEquals(ByteArray(96), keys)
        assertFailsWith<IllegalStateException> { session.seal(status) }
    }

    @Test
    fun lockedQuickAccessOnlyRestoresTheVaultWindow() {
        val events = mutableListOf<String>()
        var session: VaultSessionState.Unlocked? = null
        val controller = QuickAccessController(
            { events.add("restore") },
            { session },
            { true },
            { events.add("search") },
        )
        controller.open()
        assertEquals(listOf("restore"), events)
        session = VaultSessionState.Unlocked(SessionId("s"))
        controller.open()
        assertEquals(listOf("restore", "restore", "search"), events)
    }

    @Test
    fun quickAccessRequiresNativeFocusAndTheOriginalSession() {
        val unlocked = VaultSessionState.Unlocked(SessionId("first"))
        var session = unlocked
        val events = mutableListOf<String>()
        javax.swing.SwingUtilities.invokeAndWait {
            val unfocused = QuickAccessController({}, { session }, { false }, { events.add("search") })
            unfocused.open()
            unfocused.cancel()
            val switched = QuickAccessController(
                { session = VaultSessionState.Unlocked(SessionId("second")) },
                { session }, { true }, { events.add("search") },
            )
            switched.open()
        }
        assertEquals(emptyList(), events)
    }

    @Test
    fun providerDiagnosticsRedactVaultMetadataAndHandles() {
        val target = Target("private-origin", false)
        val context = ProviderContext(target, "private-client", "private-document", "private-session")
        val candidate = Candidate("private-handle", "private-title", "private-user", true)
        assertEquals("Target([REDACTED])", target.toString())
        assertEquals("ProviderContext([REDACTED])", context.toString())
        assertEquals("Candidate([REDACTED])", candidate.toString())
    }

    @Test
    fun gapImmediatelyClosesSession() {
        val session = NativeSession(ByteArray(96), ByteArray(32))
        assertFailsWith<IllegalArgumentException> { session.open(NativeFrame("1", "")) }
        assertFailsWith<IllegalStateException> { session.open(NativeFrame("0", "")) }
    }

    @Test
    fun rejectsOversizeBeforeReadingBody() {
        val header = ByteBuffer.allocate(4).order(ByteOrder.nativeOrder()).putInt(65537).array()
        assertFailsWith<IllegalArgumentException> { NativeEnvelope.read(ByteArrayInputStream(header)) }
        assertFailsWith<IllegalArgumentException> { NativeEnvelope.write(ByteArrayOutputStream(), "é".repeat(32769)) }
    }

    @Test
    fun receivesLauncherFramesOnPrivateEndpoint() {
        if ("unix" !in java.nio.file.FileSystems.getDefault().supportedFileAttributeViews()) return
        val dir = Files.createTempDirectory("pv-ipc").toRealPath()
        try {
            val socket = dir.resolve("broker.sock")
            DesktopProviderBroker.bind(dir).use { broker ->
                assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(socket)))
                SocketChannel.open(StandardProtocolFamily.UNIX).use {
                    it.connect(UnixDomainSocketAddress.of(socket))
                    NativeEnvelope.write(Channels.newOutputStream(it), """{"type":"noise"}""")
                    broker.serveOne { peer, epoch ->
                        assertEquals(0L, epoch)
                        assertEquals("""{"type":"noise"}""", NativeEnvelope.read(peer.input))
                    }
                }
            }
        } finally {
            Files.delete(dir)
        }
    }

    @Test
    fun `native inbox detects disconnect while reading and writing independently`() {
        if (Platform.isWindows()) return
        val directory = Files.createTempDirectory("pv-inbox").toRealPath()
        val worker = Executors.newSingleThreadExecutor()
        try {
            DesktopProviderBroker.bind(directory).use { broker ->
                val served = worker.submit {
                    broker.serveOne { peer, _ ->
                        BrowserInbox(peer).use { inbox ->
                            NativeEnvelope.write(peer.output, inbox.read())
                            assertFailsWith<EOFException> { inbox.read() }
                        }
                    }
                }
                SocketChannel.open(UnixDomainSocketAddress.of(directory.resolve("broker.sock"))).use { client ->
                    val message = """{"type":"noise"}"""
                    NativeEnvelope.write(Channels.newOutputStream(client), message)
                    assertEquals(message, NativeEnvelope.read(Channels.newInputStream(client)))
                }
                served.get(5, TimeUnit.SECONDS)
            }
        } finally {
            worker.shutdownNow()
            Files.delete(directory)
        }
    }

    @Test
    fun `Windows accepts framed requests on the launcher named pipe`() {
        if (!Platform.isWindows()) return
        val pipeName = "\\\\.\\pipe\\passvault-native-messaging-${NTSystem().userSID}"
        val frame = ByteArrayOutputStream().also { NativeEnvelope.write(it, """{"type":"noise"}""") }.toByteArray()
        val executor = Executors.newSingleThreadExecutor()
        try {
            DesktopProviderBroker.bind(Path.of(System.getProperty("user.home"))).use { broker ->
                val served = executor.submit {
                    broker.serveOne { peer, _ ->
                        val request = NativeEnvelope.read(peer.input)
                        assertEquals("""{"type":"noise"}""", request)
                        NativeEnvelope.write(peer.output, request)
                        assertEquals(request, NativeEnvelope.read(peer.input))
                    }
                }
                RandomAccessFile(pipeName, "rw").use { relay ->
                    relay.write(frame)
                    val reply = ByteArray(frame.size)
                    relay.readFully(reply)
                    assertContentEquals(frame, reply)
                    relay.write(frame)
                }
                served.get(5, TimeUnit.SECONDS)
            }
        } finally {
            executor.shutdownNow()
        }
    }

}
