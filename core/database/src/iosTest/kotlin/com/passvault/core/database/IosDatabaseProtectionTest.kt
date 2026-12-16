@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.passvault.core.database

import platform.Foundation.NSFileManager
import platform.Foundation.NSFileProtectionComplete
import platform.Foundation.NSFileProtectionKey
import platform.Foundation.NSTemporaryDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class IosDatabaseProtectionTest {
    @Test
    fun `database and every sqlite sidecar retain complete protection`() {
        assertEquals(
            NSFileProtectionComplete,
            iosDatabaseProtectionAttributes()[NSFileProtectionKey],
        )
        assertEquals(listOf("-wal", "-shm", "-journal", ""), IOS_DATABASE_SUFFIXES)
    }

    @Test
    fun `canonical iOS directory path resolves symlinks without stripping private prefix`() {
        val fileManager = NSFileManager.defaultManager
        val root = NSTemporaryDirectory().trimEnd('/') + "/passvault-canonical-test"
        val realTarget = "$root/real-dir"
        val linkPath = "$root/link-dir"
        fileManager.removeItemAtPath(root, error = null)
        try {
            assertTrue(fileManager.createDirectoryAtPath(realTarget, true, null, null))
            assertTrue(fileManager.createSymbolicLinkAtPath(linkPath, realTarget, error = null))
            assertEquals(canonicalIosDirectoryPath(realTarget), canonicalIosDirectoryPath(linkPath))
        } finally {
            fileManager.removeItemAtPath(root, error = null)
        }
    }
}
