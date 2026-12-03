@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.passvault.shared.platform

import kotlinx.coroutines.test.runTest
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileProtectionComplete
import platform.Foundation.NSFileProtectionKey
import platform.Foundation.NSURL
import platform.Foundation.NSURLIsExcludedFromBackupKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class IosBackupFileStoreTest {
    @Test
    fun `export staging protects directory and file before writing`() = runTest {
        val fileManager = NSFileManager.defaultManager
        val protectedPaths = mutableListOf<String>()
        val output = IosBackupFileStore(fileManager) { path ->
            protectIosBackupPath(fileManager, path)
            protectedPaths += path
        }
            .create("protection-test.pvault")
            .getOrThrow()
        try {
            output.sink.write(byteArrayOf(1, 2, 3), 3)

            assertEquals(
                listOf(output.file.path.substringBeforeLast('/'), output.file.path),
                protectedPaths,
            )
            for (path in protectedPaths) {
                val flags = NSURL.fileURLWithPath(path)
                    .resourceValuesForKeys(listOf(NSURLIsExcludedFromBackupKey), error = null)
                assertEquals(true, flags?.get(NSURLIsExcludedFromBackupKey))
            }
            assertTrue(fileManager.fileExistsAtPath(output.file.path))
            assertEquals(NSFileProtectionComplete, iosBackupProtectionAttributes()[NSFileProtectionKey])
        } finally {
            output.sink.abort()
        }
    }

    @Test
    fun `protection failure prevents export file creation`() = runTest {
        val fileManager = NSFileManager.defaultManager
        val output = IosBackupFileStore(fileManager) { error("protection unavailable") }
            .create("protection-failure.pvault")
            .getOrThrow()
        try {
            assertTrue(output.sink.runCatching { write(byteArrayOf(1), 1) }.isFailure)
            assertFalse(fileManager.fileExistsAtPath(output.file.path))
        } finally {
            output.sink.abort()
        }
    }
}
