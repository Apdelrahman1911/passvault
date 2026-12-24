package com.passvault.core.devtools.ssh

import jdk.net.ExtendedSocketOptions
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Windows supplies a separate logon-SID-protected pipe adapter at the desktop composition root. */
interface AgentTransport : AutoCloseable {
    fun serve()
}

class UnixAgentSocket(path: Path, private val newConnection: () -> (ByteArray) -> ByteArray) : AgentTransport {
    constructor(path: Path, agent: SshAgent) : this(path, agent::connection)

    private val socket = path.toAbsolutePath().normalize()
    private val listener = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
    private val timer = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "passvault-ssh-agent-timer").apply { isDaemon = true }
    }
    @Volatile private var client: SocketChannel? = null

    init {
        var ready = false
        try {
            val parent = socket.parent
            require(parent.toRealPath() == parent)
            val permissions = Files.getPosixFilePermissions(parent, NOFOLLOW_LINKS)
            require(permissions == PosixFilePermissions.fromString("rwx------"))
            val lookup = parent.fileSystem.userPrincipalLookupService
            val owner = lookup.lookupPrincipalByName(System.getProperty("user.name"))
            require(Files.getOwner(parent, NOFOLLOW_LINKS) == owner)
            listener.bind(UnixDomainSocketAddress.of(socket))
            Files.setPosixFilePermissions(socket, PosixFilePermissions.fromString("rw-------"))
            ready = true
        } finally {
            if (!ready) {
                listener.close()
                timer.shutdownNow()
            }
        }
    }

    override fun serve() {
        while (listener.isOpen) {
            try {
                listener.accept().use { channel ->
                    client = channel
                    val peer = channel.getOption(ExtendedSocketOptions.SO_PEERCRED)
                    if (listener.isOpen && peer.user() == Files.getOwner(socket.parent)) exchange(channel)
                }
            } catch (_: IOException) {
                if (!listener.isOpen) return
            } finally {
                client = null
            }
        }
    }

    private fun exchange(channel: SocketChannel) {
        val input = DataInputStream(Channels.newInputStream(channel))
        val output = DataOutputStream(Channels.newOutputStream(channel))
        val handle = newConnection()
        while (channel.isOpen) {
            val deadline = timer.schedule({ channel.close() }, 30, TimeUnit.SECONDS)
            try {
                val length = input.readInt()
                if (length !in 1..MAX_FRAME) return
                output.field(handle(ByteArray(length).also(input::readFully)))
                output.flush()
            } catch (_: EOFException) {
                return
            } finally {
                deadline.cancel(false)
            }
        }
    }

    @Synchronized
    override fun close() {
        if (listener.isOpen) {
            listener.close()
            client?.close()
            timer.shutdownNow()
            Files.deleteIfExists(socket)
        }
    }
}

/**
 * Native Windows integration owns first-instance creation, the current logon SID DACL and peer token checks.
 * The provider opens a fresh protocol connection only after authenticating the local pipe client.
 */
fun interface WindowsAgentPipeProvider {
    fun openPrivatePipe(name: String, newConnection: () -> (ByteArray) -> ByteArray): AgentTransport
}

fun openWindowsAgentPipe(agent: SshAgent, provider: WindowsAgentPipeProvider): AgentTransport =
    provider.openPrivatePipe("""\\.\pipe\passvault-ssh-agent""", agent::connection)
