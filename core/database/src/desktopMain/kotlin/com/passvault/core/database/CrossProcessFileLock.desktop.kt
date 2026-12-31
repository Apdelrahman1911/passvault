package com.passvault.core.database

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.util.concurrent.ConcurrentHashMap

private val inProcessLocks = ConcurrentHashMap<String, Mutex>()

internal actual suspend fun <T> withCrossProcessFileLock(
    lockFilePath: String,
    block: suspend () -> T,
): T {
    val path = Path.of(lockFilePath).toAbsolutePath().normalize()
    val mutex = inProcessLocks.computeIfAbsent(path.toString()) { Mutex() }
    return mutex.withLock {
        val channel = withContext(Dispatchers.IO) { openAndLockChannel(path) }
        try {
            block()
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                runCatching { channel.second.release() }
                runCatching { channel.first.close() }
            }
        }
    }
}

private fun openAndLockChannel(path: Path): Pair<FileChannel, java.nio.channels.FileLock> {
    val parent = requireNotNull(path.parent) { "Lock file must have a parent directory" }
    check(!Files.isSymbolicLink(parent)) { "Lock parent directory must not be a symbolic link" }
    Files.createDirectories(parent)
    check(Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) {
        "Lock parent path must be a real directory"
    }
    check(!Files.isSymbolicLink(path)) { "Lock file must not be a symbolic link" }
    val channel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE)
    var locked = false
    try {
        check(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            "Lock file must be a regular file"
        }
        Files.getFileAttributeView(path, PosixFileAttributeView::class.java)?.setPermissions(
            setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
        )
        val lock = channel.lock()
        locked = true
        return channel to lock
    } finally {
        if (!locked) runCatching { channel.close() }
    }
}
