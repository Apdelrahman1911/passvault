package com.passvault.core.database

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private val iosLocksGuard = Mutex()
private val iosFileLocks = mutableMapOf<String, Mutex>()

internal actual suspend fun <T> withCrossProcessFileLock(
    lockFilePath: String,
    block: suspend () -> T,
): T {
    val mutex = iosLocksGuard.withLock { iosFileLocks.getOrPut(lockFilePath) { Mutex() } }
    return mutex.withLock { block() }
}
