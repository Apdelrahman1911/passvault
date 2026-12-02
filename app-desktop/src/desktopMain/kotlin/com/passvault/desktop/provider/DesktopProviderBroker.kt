package com.passvault.desktop.provider

import java.io.Closeable
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

/** Listening endpoint for the native-messaging launcher. Each accepted connection starts unauthenticated. */
internal class DesktopProviderBroker private constructor(
    private val server: ServerSocketChannel,
    private val socketPath: Path,
) : Closeable {
    private val clients = mutableSetOf<SocketChannel>()
    private var epoch = 0L

    fun serveOne(serve: (SocketChannel, Long) -> Unit) {
        server.accept().use { client ->
            val sessionEpoch = synchronized(this) {
                check(server.isOpen)
                clients.add(client)
                epoch
            }
            try {
                serve(client, sessionEpoch)
            } finally {
                synchronized(this) { clients.remove(client) }
            }
        }
    }

    @Synchronized
    fun revoke() {
        epoch++
        clients.forEach { it.close() }
        clients.clear()
    }

    @Synchronized
    override fun close() {
        if (server.isOpen) {
            server.close()
            revoke()
            Files.deleteIfExists(socketPath)
        }
    }

    companion object {
        private val dirMode = PosixFilePermissions.fromString("rwx------")
        private val socketMode = PosixFilePermissions.fromString("rw-------")

        private fun reclaimSocket(path: Path, uid: Long) {
            if (Files.exists(path, NOFOLLOW_LINKS)) {
                val mode = Files.getAttribute(path, "unix:mode", NOFOLLOW_LINKS) as Int
                require(mode and 0xf000 == 0xc000)
                require((Files.getAttribute(path, "unix:uid", NOFOLLOW_LINKS) as Number).toLong() == uid)
                val key = Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes::class.java).fileKey()
                try {
                    SocketChannel.open(UnixDomainSocketAddress.of(path)).use { error("Provider already running") }
                } catch (_: java.net.ConnectException) {
                    val current = Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes::class.java)
                    require(key != null && current.fileKey() == key)
                    Files.delete(path)
                }
            }
        }

        fun bind(directory: Path): DesktopProviderBroker {
            require(directory.isAbsolute && directory == directory.normalize())
            val uid = com.sun.security.auth.module.UnixSystem().uid
            for (ancestor in generateSequence(directory.parent) { it.parent }) {
                require(Files.isDirectory(ancestor, NOFOLLOW_LINKS))
                val owner = (Files.getAttribute(ancestor, "unix:uid", NOFOLLOW_LINKS) as Number).toLong()
                val mode = Files.getAttribute(ancestor, "unix:mode", NOFOLLOW_LINKS) as Int
                require(owner == 0L || owner == uid)
                require(mode and 0x12 == 0 || mode and 0x200 != 0)
            }
            if (!Files.exists(directory, NOFOLLOW_LINKS)) {
                Files.createDirectory(directory, PosixFilePermissions.asFileAttribute(dirMode))
            }
            require(directory.toRealPath() == directory)
            require(Files.getPosixFilePermissions(directory, NOFOLLOW_LINKS) == dirMode)
            require((Files.getAttribute(directory, "unix:uid", NOFOLLOW_LINKS) as Number).toLong() == uid)
            val path = directory.resolve("broker.sock")
            reclaimSocket(path, uid)
            val server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
            try {
                server.bind(UnixDomainSocketAddress.of(path))
                try {
                    Files.setPosixFilePermissions(path, socketMode)
                } catch (failure: java.io.IOException) {
                    Files.deleteIfExists(path)
                    throw failure
                }
                return DesktopProviderBroker(server, path)
            } catch (failure: java.io.IOException) {
                server.close()
                throw failure
            }
        }
    }
}
