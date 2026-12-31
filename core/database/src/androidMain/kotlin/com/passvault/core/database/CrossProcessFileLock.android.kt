package com.passvault.core.database

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

private val androidFileLocks = ConcurrentHashMap<String, Mutex>()

internal actual suspend fun <T> withCrossProcessFileLock(
    lockFilePath: String,
    block: suspend () -> T,
): T = androidFileLocks.computeIfAbsent(lockFilePath) { Mutex() }.withLock { block() }
