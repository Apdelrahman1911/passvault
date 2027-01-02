package com.passvault.core.mcp

import com.passvault.core.domain.model.AttachmentId
import com.passvault.core.domain.model.CredentialId
import com.passvault.core.domain.repository.AttachmentContentSink
import com.passvault.core.domain.repository.AttachmentContentSource
import com.passvault.core.domain.repository.AttachmentCorruptedException
import com.passvault.core.domain.repository.AttachmentCountLimitException
import com.passvault.core.domain.repository.AttachmentException
import com.passvault.core.domain.repository.AttachmentFileTooLargeException
import com.passvault.core.domain.repository.AttachmentInvalidFileNameException
import com.passvault.core.domain.repository.AttachmentLegacyContentUnavailableException
import com.passvault.core.domain.repository.AttachmentPolicy
import com.passvault.core.domain.repository.AttachmentTotalSizeLimitException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.UUID

/**
 * Path-only encrypted binary attachment MCP handlers.
 *
 * Streams binary attachment bytes directly between local filesystem paths and PassVault's
 * encrypted [com.passvault.core.database.attachment.AttachmentBlobStore] without ever accepting
 * or returning Base64 or raw file bytes in MCP JSON-RPC payloads.
 */
internal object McpAttachmentHandlers {
    private const val WIPE_CHUNK_BYTES = 64 * 1024

    suspend fun listAttachments(ctx: McpVaultCallContext, args: JsonObject): JsonObject {
        val id = CredentialId(args.reqAttachmentString("itemId"))
        verifyItemInScope(ctx, id)
        val attachments = ctx.items.listAttachments(id)
        return buildJsonObject {
            put("itemId", id.value)
            put(
                "attachments",
                buildJsonArray {
                    attachments.forEach { meta ->
                        add(
                            buildJsonObject {
                                put("attachmentId", meta.id.value)
                                put("fileName", meta.fileName)
                                put("mimeType", meta.mimeType)
                                put("sizeBytes", meta.sizeBytes)
                                put("createdAt", meta.createdAt.toEpochMilliseconds())
                                put("availability", meta.availability.name)
                            },
                        )
                    }
                },
            )
        }
    }

    suspend fun uploadAttachment(ctx: McpVaultCallContext, args: JsonObject): JsonObject {
        require("base64Content" !in args) {
            "base64Content is forbidden; pass a local filesystem sourcePath instead"
        }
        val id = CredentialId(args.reqAttachmentString("itemId"))
        verifyItemInScope(ctx, id)
        val sourcePath = validateUploadSource(
            args.reqAttachmentString("sourcePath"),
            ctx.vaultBaseDirectory,
        )
        val attrs = readRegularSourceAttributes(sourcePath)
        val requestedName = args.optAttachmentString("fileName") ?: sourcePath.fileName.toString()
        val mimeType = args.optAttachmentString("mimeType")
        val source = PathAttachmentContentSource(
            path = sourcePath,
            expectedFileKey = attrs.fileKey(),
            displayName = requestedName,
            claimedMimeType = mimeType,
            declaredSizeBytes = attrs.size(),
        )
        val imported = ctx.attachments.import(id, source).getOrElse { err ->
            throw translateAttachmentFailure(err)
        }
        return buildJsonObject {
            put("attachmentId", imported.id.value)
            put("itemId", id.value)
            put("fileName", imported.fileName)
            put("mimeType", imported.mimeType)
            put("sizeBytes", imported.sizeBytes)
            put("sha256", source.digestHex())
        }
    }

    suspend fun downloadAttachment(ctx: McpVaultCallContext, args: JsonObject): JsonObject {
        require("returnBase64" !in args) {
            "returnBase64 is forbidden; pass a local filesystem outputPath instead"
        }
        val id = CredentialId(args.reqAttachmentString("itemId"))
        val attachmentId = args.reqAttachmentString("attachmentId")
        val overwrite = args["overwrite"]?.jsonPrimitive?.booleanOrNull ?: false
        verifyItemInScope(ctx, id)
        val metadata = requireNotNull(
            ctx.items.listAttachments(id).firstOrNull { it.id.value == attachmentId },
        ) { "Attachment not found on item: $attachmentId" }
        val outputPath = validateDownloadDestination(
            args.reqAttachmentString("outputPath"),
            ctx.vaultBaseDirectory,
            overwrite,
        )
        val sink = SecureFileAttachmentContentSink(
            outputPath = outputPath,
            vaultRoot = ctx.vaultBaseDirectory.toAbsolutePath().normalize(),
            overwrite = overwrite,
        )
        ctx.attachments.copyContentTo(id, AttachmentId(attachmentId), sink).getOrElse { err ->
            throw translateAttachmentFailure(err)
        }
        return buildJsonObject {
            put("outputPath", outputPath.toString())
            put("fileName", metadata.fileName)
            put("bytesWritten", sink.bytesWritten)
            put("sha256", sink.digestHex())
        }
    }

    suspend fun deleteAttachment(ctx: McpVaultCallContext, args: JsonObject): JsonObject {
        require(args["confirm"]?.jsonPrimitive?.booleanOrNull == true) {
            "attachment_delete requires confirm=true"
        }
        val id = CredentialId(args.reqAttachmentString("itemId"))
        val attachmentId = args.reqAttachmentString("attachmentId")
        verifyItemInScope(ctx, id)
        val exists = ctx.items.listAttachments(id).any { it.id.value == attachmentId }
        require(exists) { "Attachment not found on item: $attachmentId" }
        ctx.attachments.delete(id, AttachmentId(attachmentId)).getOrElse { err ->
            throw translateAttachmentFailure(err)
        }
        return buildJsonObject {
            put("itemId", id.value)
            put("attachmentId", attachmentId)
            put("deleted", true)
        }
    }

    private suspend fun verifyItemInScope(ctx: McpVaultCallContext, id: CredentialId) {
        val item = requireNotNull(ctx.items.get(id)) { "Item not found: ${id.value}" }
        try {
            McpItemHandlers.enforceFolderScope(ctx, item)
        } finally {
            item.clearSensitiveValues()
        }
    }

    private fun validateUploadSource(rawPathText: String, vaultBaseDirectory: Path): Path {
        val raw = Path.of(rawPathText)
        require(raw.isAbsolute) { "sourcePath must be an absolute path" }
        require(raw == raw.normalize()) { "sourcePath must not contain traversal segments" }
        rejectSymlinkChain(raw)
        val vaultRoot = vaultBaseDirectory.toAbsolutePath().normalize()
        require(!raw.startsWith(vaultRoot)) {
            "Cannot upload files from inside PassVault storage directory"
        }
        return raw
    }

    private suspend fun readRegularSourceAttributes(sourcePath: Path): BasicFileAttributes =
        withContext(Dispatchers.IO) {
            require(Files.exists(sourcePath, LinkOption.NOFOLLOW_LINKS)) {
                "Source file does not exist"
            }
            val attrs = Files.readAttributes(
                sourcePath,
                BasicFileAttributes::class.java,
                LinkOption.NOFOLLOW_LINKS,
            )
            val regular = attrs.isRegularFile && !attrs.isSymbolicLink && !attrs.isDirectory
            require(regular && !attrs.isOther) {
                "sourcePath must refer to a regular file"
            }
            try {
                AttachmentPolicy.validateFileSize(attrs.size())
            } catch (err: AttachmentException) {
                throw translateAttachmentFailure(err)
            }
            attrs
        }

    private fun validateDownloadDestination(
        rawPathText: String,
        vaultBaseDirectory: Path,
        overwrite: Boolean,
    ): Path {
        val raw = Path.of(rawPathText)
        require(raw.isAbsolute) { "outputPath must be an absolute path" }
        require(raw == raw.normalize()) { "outputPath must not contain traversal segments" }
        requireNotNull(raw.parent) { "outputPath must have a parent directory" }
        val vaultRoot = vaultBaseDirectory.toAbsolutePath().normalize()
        require(!raw.startsWith(vaultRoot)) {
            "Cannot write attachments inside PassVault storage directory"
        }
        rejectSymlinkChain(raw)
        val exists = Files.exists(raw, LinkOption.NOFOLLOW_LINKS)
        if (exists) {
            require(overwrite) { "Target file already exists and overwrite=false" }
            val attrs = Files.readAttributes(
                raw,
                BasicFileAttributes::class.java,
                LinkOption.NOFOLLOW_LINKS,
            )
            require(attrs.isRegularFile && !attrs.isSymbolicLink) {
                "Existing outputPath target must be a regular file"
            }
        }
        return raw
    }

    private fun rejectSymlinkChain(target: Path) {
        var current = target.root
        for (part in target) {
            current = if (current == null) part else current.resolve(part)
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                require(!Files.isSymbolicLink(current)) {
                    "Path must not traverse or target a symbolic link"
                }
            }
        }
    }

    private fun translateAttachmentFailure(error: Throwable): Throwable = when (error) {
        is AttachmentFileTooLargeException ->
            IllegalArgumentException("Attachment exceeds maximum allowed file size")
        is AttachmentCountLimitException ->
            IllegalArgumentException("Attachment count limit reached for this item")
        is AttachmentTotalSizeLimitException ->
            IllegalArgumentException("Total attachment size limit exceeded for this item")
        is AttachmentInvalidFileNameException ->
            IllegalArgumentException("Invalid attachment file name")
        is AttachmentLegacyContentUnavailableException ->
            IllegalArgumentException("Legacy attachment content is unavailable")
        is AttachmentCorruptedException ->
            IllegalStateException("Stored attachment failed integrity verification")
        else -> error
    }

    private class PathAttachmentContentSource(
        private val path: Path,
        private val expectedFileKey: Any?,
        override val displayName: String,
        override val claimedMimeType: String?,
        override val declaredSizeBytes: Long,
    ) : AttachmentContentSource {
        private val digest = MessageDigest.getInstance("SHA-256")
        private var channel: FileChannel? = null
        private var computedHex: String? = null

        override suspend fun read(buffer: ByteArray): Int = withContext(Dispatchers.IO) {
            val ch = openChannelOnce()
            val n = ch.read(ByteBuffer.wrap(buffer))
            if (n > 0) digest.update(buffer, 0, n)
            n
        }

        override suspend fun close() {
            withContext(Dispatchers.IO) {
                runCatching { channel?.close() }
                channel = null
            }
        }

        fun digestHex(): String = computedHex ?: digest.digest().toLowerHex().also { computedHex = it }

        private fun openChannelOnce(): FileChannel {
            channel?.let { return it }
            val opened = FileChannel.open(path, StandardOpenOption.READ)
            val current = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            val unchanged = current.isRegularFile && !current.isSymbolicLink &&
                (expectedFileKey == null || current.fileKey() == expectedFileKey)
            if (!unchanged) {
                runCatching { opened.close() }
                throw IllegalArgumentException("Source file changed before upload completed")
            }
            channel = opened
            return opened
        }
    }

    private class SecureFileAttachmentContentSink(
        private val outputPath: Path,
        private val vaultRoot: Path,
        private val overwrite: Boolean,
    ) : AttachmentContentSink {
        private val digest = MessageDigest.getInstance("SHA-256")
        private var tempPath: Path? = null
        private var channel: FileChannel? = null
        private var computedHex: String? = null
        var bytesWritten: Long = 0L
            private set

        override suspend fun write(buffer: ByteArray, byteCount: Int) {
            if (byteCount <= 0) return
            withContext(Dispatchers.IO) {
                val ch = openTempChannelOnce()
                val slice = ByteBuffer.wrap(buffer, 0, byteCount)
                while (slice.hasRemaining()) {
                    ch.write(slice)
                }
                digest.update(buffer, 0, byteCount)
                bytesWritten += byteCount.toLong()
            }
        }

        override suspend fun commit() {
            withContext(Dispatchers.IO) {
                val ch = openTempChannelOnce()
                ch.force(true)
                ch.close()
                channel = null
                val tmp = requireNotNull(tempPath)
                val moveOpts = if (overwrite) {
                    arrayOf(StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                } else {
                    arrayOf(StandardCopyOption.ATOMIC_MOVE)
                }
                Files.move(tmp, outputPath, *moveOpts)
                tempPath = null
                hardenOwnerOnly(outputPath)
            }
        }

        override suspend fun abort() {
            withContext(Dispatchers.IO) {
                val ch = channel
                channel = null
                runCatching { ch?.close() }
                val tmp = tempPath
                tempPath = null
                if (tmp != null && Files.exists(tmp, LinkOption.NOFOLLOW_LINKS)) {
                    wipeAndDelete(tmp)
                }
            }
        }

        fun digestHex(): String = computedHex ?: digest.digest().toLowerHex().also { computedHex = it }

        private fun openTempChannelOnce(): FileChannel {
            channel?.let { return it }
            val parent = requireNotNull(outputPath.parent)
            Files.createDirectories(parent)
            val realParent = parent.toRealPath()
            require(!realParent.startsWith(vaultRoot)) {
                "Target directory resolves inside PassVault storage directory"
            }
            require(realParent == parent) {
                "Target parent directory resolves through a symbolic link"
            }
            val tmp = parent.resolve(".${outputPath.fileName}.pvatt-${UUID.randomUUID()}.tmp")
            val opened = createOwnerOnlyChannel(tmp)
            tempPath = tmp
            channel = opened
            return opened
        }
    }

    @Suppress("TooGenericExceptionCaught") // Must close and unlink the new temp file on any ACL failure.
    private fun createOwnerOnlyChannel(path: Path): FileChannel {
        val opts = setOf(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
        return if (Files.getFileStore(path.parent).supportsFileAttributeView("posix")) {
            val attrs = PosixFilePermissions.asFileAttribute(
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            )
            FileChannel.open(path, opts, attrs)
        } else {
            val opened = FileChannel.open(path, opts)
            try {
                hardenWindowsOwnerOnlyAcl(path)
            } catch (err: Exception) {
                runCatching { opened.close() }
                runCatching { Files.deleteIfExists(path) }
                throw err
            }
            opened
        }
    }

    private fun hardenOwnerOnly(path: Path) {
        val posix = Files.getFileAttributeView(path, PosixFileAttributeView::class.java)
        if (posix != null) {
            posix.setPermissions(setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE))
        } else {
            hardenWindowsOwnerOnlyAcl(path)
        }
    }

    private fun hardenWindowsOwnerOnlyAcl(path: Path) {
        val aclView = Files.getFileAttributeView(path, AclFileAttributeView::class.java) ?: return
        val owner = aclView.owner
        val entry = AclEntry.newBuilder()
            .setType(AclEntryType.ALLOW)
            .setPrincipal(owner)
            .setPermissions(AclEntryPermission.entries.toSet())
            .build()
        aclView.acl = listOf(entry)
    }

    private fun wipeAndDelete(path: Path) {
        runCatching {
            val size = Files.size(path)
            if (size > 0L) {
                val zeros = ByteArray(WIPE_CHUNK_BYTES)
                FileChannel.open(path, StandardOpenOption.WRITE).use { ch ->
                    var remaining = size
                    while (remaining > 0L) {
                        val toWrite = minOf(remaining, zeros.size.toLong()).toInt()
                        val buf = ByteBuffer.wrap(zeros, 0, toWrite)
                        while (buf.hasRemaining()) ch.write(buf)
                        remaining -= toWrite.toLong()
                    }
                    ch.force(true)
                }
            }
        }
        runCatching { Files.deleteIfExists(path) }
    }

    private fun ByteArray.toLowerHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private fun JsonObject.optAttachmentString(key: String): String? =
        (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.content?.takeIf { it.isNotBlank() }

    private fun JsonObject.reqAttachmentString(key: String): String =
        requireNotNull(optAttachmentString(key)) { "Missing required field: $key" }
}
