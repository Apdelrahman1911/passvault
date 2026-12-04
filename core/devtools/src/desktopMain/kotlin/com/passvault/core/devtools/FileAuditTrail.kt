package com.passvault.core.devtools

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import javax.crypto.SecretKey

/** Durable, redacted JSONL. Use one instance per private file and reuse the keystore-backed MAC key on restart. */
class FileAuditTrail(path: Path, key: SecretKey) : AuditTrail(key, { append(path, it) }) {
    init {
        prepare(path)
        restore(Files.newBufferedReader(path).useLines { lines ->
            lines.take(65537).map(::parseEntry).toList()
        })
    }

    private companion object {
        val ownerOnly = PosixFilePermissions.fromString("rw-------")

        fun prepare(path: Path) {
            val parent = requireNotNull(path.toAbsolutePath().parent)
            val posix = Files.getFileAttributeView(parent, PosixFileAttributeView::class.java) != null
            val owner = Files.getOwner(parent)
            try {
                if (posix) {
                    Files.createFile(path, PosixFilePermissions.asFileAttribute(ownerOnly))
                } else {
                    val entry = AclEntry.newBuilder().setPrincipal(owner).setType(AclEntryType.ALLOW)
                        .setPermissions(AclEntryPermission.values().toSet()).build()
                    Files.createFile(path, object : FileAttribute<List<AclEntry>> {
                        override fun name() = "acl:acl"
                        override fun value() = listOf(entry)
                    })
                }
            } catch (_: FileAlreadyExistsException) {
                // Verify existing files before reading or appending.
            }
            require(Files.isRegularFile(path, NOFOLLOW_LINKS) && Files.getOwner(path, NOFOLLOW_LINKS) == owner)
            require(Files.size(path) <= 16 * 1024 * 1024L)
            if (posix) {
                require(Files.getPosixFilePermissions(path, NOFOLLOW_LINKS) == ownerOnly)
            } else {
                val acl = Files.getFileAttributeView(path, AclFileAttributeView::class.java, NOFOLLOW_LINKS)
                require(acl.acl.all { it.type() != AclEntryType.ALLOW || it.principal() == owner })
            }
        }

        fun append(path: Path, entry: AuditEntry) {
            val json = buildJsonObject {
                put("index", entry.index)
                put("time", entry.time.toString())
                put("event", entry.event.name)
                put("allowed", entry.allowed)
                put("digest", entry.digest)
            }
            val bytes = ByteBuffer.wrap("$json\n".toByteArray())
            FileChannel.open(path, WRITE, APPEND, NOFOLLOW_LINKS).use { file ->
                while (bytes.hasRemaining()) file.write(bytes)
                file.force(true)
            }
        }

        fun parseEntry(text: String): AuditEntry {
            require(text.length <= 256)
            val entry = parseBoundedJson(text)
            require(entry.keys == setOf("index", "time", "event", "allowed", "digest"))
            fun field(name: String) = entry.getValue(name).jsonPrimitive.content
            return AuditEntry(
                field("index").toLong(),
                Instant.parse(field("time")),
                AuditEvent.valueOf(field("event")),
                field("allowed").toBooleanStrict(),
                field("digest").also { require(it.matches(Regex("[0-9a-f]{64}"))) },
            )
        }
    }
}
