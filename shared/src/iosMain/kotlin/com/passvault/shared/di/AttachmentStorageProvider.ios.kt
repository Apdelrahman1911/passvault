@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.passvault.shared.di

import com.passvault.core.database.attachment.AttachmentBlobStore
import com.passvault.core.database.attachment.LocalAttachmentBlobStore
import kotlinx.cinterop.toKString
import platform.Foundation.NSApplicationSupportDirectory
import platform.Foundation.NSFileProtectionComplete
import platform.Foundation.NSFileProtectionKey
import platform.Foundation.NSFileSystemFreeSize
import platform.Foundation.NSFileManager
import platform.Foundation.NSNumber
import platform.Foundation.NSURL
import platform.Foundation.NSURLIsExcludedFromBackupKey
import platform.Foundation.NSUserDomainMask
import platform.posix.free
import platform.posix.realpath

actual fun createAttachmentBlobStore(context: Any): AttachmentBlobStore =
    createSlotAttachmentBlobStore(context, LEGACY_VAULT_HANDLE)

internal actual fun createSlotAttachmentBlobStore(context: Any, handle: String): AttachmentBlobStore {
    val relativePath = if (handle == LEGACY_VAULT_HANDLE) "attachments" else "vault-$handle/attachments"
    val root = protectedIosDirectory(relativePath)
    return LocalAttachmentBlobStore(
        rootPath = root,
        availableBytesProvider = {
            val attributes = NSFileManager.defaultManager.attributesOfFileSystemForPath(root, error = null)
            (attributes?.get(NSFileSystemFreeSize) as? NSNumber)?.longLongValue
        },
    )
}

internal fun protectedIosDirectory(relativePath: String): String {
    val fileManager = NSFileManager.defaultManager
    val rawApplicationSupport = fileManager.URLForDirectory(
        directory = NSApplicationSupportDirectory,
        inDomain = NSUserDomainMask,
        appropriateForURL = null,
        create = true,
        error = null,
    )?.path ?: error("The iOS Application Support directory is unavailable")
    val resolvedPointer = realpath(rawApplicationSupport, null)
        ?: error("The iOS Application Support directory could not be canonicalized")
    val applicationSupport = try {
        resolvedPointer.toKString()
    } finally {
        free(resolvedPointer)
    }
    val root = "$applicationSupport/PassVault/$relativePath"
    val attributes = mapOf<Any?, Any?>(NSFileProtectionKey to NSFileProtectionComplete)
    check(
        fileManager.createDirectoryAtPath(
            path = root,
            withIntermediateDirectories = true,
            attributes = attributes,
            error = null,
        ),
    ) { "The iOS attachment directory could not be created" }
    check(fileManager.setAttributes(attributes, ofItemAtPath = root, error = null)) {
        "The iOS attachment directory could not be protected"
    }
    val url = NSURL.fileURLWithPath(root)
    check(url.setResourceValue(true, forKey = NSURLIsExcludedFromBackupKey, error = null)) {
        "The iOS attachment directory could not be excluded from device backups"
    }
    return root
}
