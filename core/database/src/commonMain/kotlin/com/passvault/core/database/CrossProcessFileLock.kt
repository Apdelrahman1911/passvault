package com.passvault.core.database

/**
 * Coordinates cross-process access to app-private files (such as attachment storage and
 * the multi-vault catalog) using an OS file lock on Desktop and an in-process mutex elsewhere.
 */
internal expect suspend fun <T> withCrossProcessFileLock(
    lockFilePath: String,
    block: suspend () -> T,
): T
