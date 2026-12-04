package com.passvault.core.sync.sharing

import com.passvault.core.sync.transport.digest
import okio.FileSystem
import okio.IOException
import okio.Path

/** Returns true exactly once per authenticated share receipt. Storage errors must deny consumption. */
fun interface ShareConsumptionStore {
    fun consume(header: ShareHeader): Boolean
}

/** Use an application-owned directory. Incomplete receipt writes remain consumed after a restart. */
class FileShareConsumptionStore(
    private val directory: Path,
    private val fileSystem: FileSystem = FileSystem.SYSTEM,
) : ShareConsumptionStore {
    @Suppress("ReturnCount") // Stop at the first existing receipt or failed exclusive create.
    override fun consume(header: ShareHeader): Boolean {
        val id = "${header.senderFingerprint}:${header.recipient}:${header.receipt}".encodeToByteArray().digest()
        fileSystem.createDirectories(directory)
        val staging = directory / "$id.pending"
        val receipt = directory / "$id.consumed"
        if (fileSystem.exists(receipt)) return false

        // Directory creation is exclusive even on platforms where a file open checks existence separately.
        try {
            fileSystem.createDirectory(staging, mustCreate = true)
        } catch (_: IOException) {
            return false
        }
        // A second consumer can acquire the staging name after the first rename.
        if (fileSystem.exists(receipt)) {
            fileSystem.delete(staging)
            return false
        }
        fileSystem.atomicMove(staging, receipt)
        return true
    }
}
