package com.passvault.core.interchange

import com.passvault.core.interchange.model.ImportPlan
import com.passvault.core.interchange.model.InterchangeWarning
import okio.Buffer
import okio.Inflater
import okio.inflate
import kotlinx.serialization.json.JsonObject
import kotlin.io.encoding.Base64
import com.passvault.core.interchange.model.InterchangeAttachment

private class Member(
    val name: String, val size: Int, val packed: Int, val crc: Long, val method: Int, val flags: Int, val offset: Int,
)

private fun zipIndex(bytes: ByteArray): Pair<Int, List<Member>> {
    val b = buffer(bytes)
    val end = (bytes.size - 22 downTo maxOf(0, bytes.size - 65557)).first {
        b.getInt(it) == 0x06054b50 && it + 22 + (b.getShort(it + 20).toInt() and 65535) == bytes.size
    }
    b.position(end + 4)
    require(b.int == 0)
    val count = b.u16()
    require(count in 1..1024 && count == b.u16())
    val length = b.int
    val start = b.int
    require(start >= 0 && length == end - start)
    b.position(start)
    val names = mutableSetOf<String>()
    val members = List(count) {
        val pos = b.offset
        require(b.int == 0x02014b50)
        b.position(pos + 8)
        val flags = b.u16()
        val method = b.u16()
        require(flags and 1 == 0 && method in listOf(0, 8))
        b.position(pos + 16)
        val crc = b.int.toLong() and 0xffffffffL
        val packed = b.int
        val size = b.int
        require(packed in 0..bytes.size && size in 0..MAX_BYTES && size <= packed * 200L + 1_048_576)
        val nameSize = b.u16()
        val extra = b.u16()
        val comment = b.u16()
        require(b.u16() == 0)
        b.short
        require((b.int ushr 16) and 0xf000 != 0xa000)
        val offset = b.int
        require(offset in 0 until start && b.getInt(offset) == 0x04034b50)
        val name = b.take(nameSize).decodeToString(throwOnInvalidSequence = true)
        val parts = name.removeSuffix("/").split('/')
        require(parts.none { it.isEmpty() || it == "." || it == ".." } && name.none { it in "\\:\u0000" })
        require(names.add(name.removeSuffix("/").lowercase()))
        b.position(b.offset + extra + comment)
        offset to Member(name, size, packed, crc, method, flags, offset)
    }.sortedBy { it.first }
    require(b.offset == end && members.first().first == 0)
    return start to members.map { it.second }
}

private fun crc32(data: ByteArray): Long {
    var crc = -1
    for (byte in data) {
        crc = crc xor (byte.toInt() and 255)
        repeat(8) { crc = (crc ushr 1) xor (if (crc and 1 != 0) 0xedb88320.toInt() else 0) }
    }
    return crc.inv().toLong() and 0xffffffffL
}

private fun readMember(b: Binary, entry: Member): ByteArray {
    require(b.offset == entry.offset && b.int == 0x04034b50)
    b.short
    require(b.u16() == entry.flags && b.u16() == entry.method)
    b.int
    val headerCrc = b.int.toLong() and 0xffffffffL
    val packed = b.int
    val size = b.int
    val nameLength = b.u16()
    val extraLength = b.u16()
    require(b.take(nameLength).decodeToString(throwOnInvalidSequence = true) == entry.name)
    b.take(extraLength)
    val compressed = b.take(entry.packed)
    val data = when (entry.method) {
        0 -> compressed
        else -> {
            val source = Buffer().write(compressed)
            source.inflate(Inflater(true)).bounded(entry.size).also { require(source.exhausted()) }
        }
    }
    require(data.size == entry.size && crc32(data) == entry.crc)
    if (entry.flags and 8 == 0) {
        require(packed == entry.packed && size == entry.size && headerCrc == entry.crc)
    } else {
        val first = b.int
        val crc = if (first == 0x08074b50) b.int else first
        require(crc == entry.crc.toInt() && b.int == entry.packed && b.int == entry.size)
    }
    return data
}

internal fun openArchive(bytes: ByteArray): ImportPlan {
    val documents = mutableMapOf<String, JsonObject>()
    val files = mutableMapOf<String, ArchiveAttachment>()
    val (directory, members) = zipIndex(bytes)
    val reader = buffer(bytes)
    var remaining = MAX_BYTES
    for (member in members) {
        require(member.size <= remaining)
        val data = readMember(reader, member)
        remaining -= data.size
        if (member.name in listOf("export.attributes", "export.data")) {
            documents[member.name] = boundedJson(data.decodeToString(throwOnInvalidSequence = true)) as JsonObject
        } else if (member.name.startsWith("files/") && "___" in member.name) {
            val filename = member.name.substringAfter("files/")
            val id = filename.substringBefore("___")
            val attachment = InterchangeAttachment(filename.substringAfter("___"), Base64.encode(data))
            require(files.put(id, ArchiveAttachment(member.name, attachment, data.size)) == null)
        }
        data.fill(0)
    }
    require(reader.offset == directory)
    require(documents.getValue("export.attributes").str("version") == "3")
    val plan = onePassword(documents.getValue("export.data"))
    val consumed = mutableSetOf<String>()
    val warnings = plan.warnings.toMutableList()
    val items = plan.items.mapIndexed { ordinal, item ->
        val raw = item.metadata.getValue("onePassword") as JsonObject
        val details = raw.getValue("details") as JsonObject
        val document = details["documentAttributes"] as? JsonObject
        val attachment = document?.let { attrs ->
            val file = files[attrs.str("documentId")]
            if (file == null || attrs.str("decryptedSize")?.toIntOrNull() != file.size) {
                warnings.add(InterchangeWarning("ATTACHMENT_UNAVAILABLE", ordinal = ordinal))
                null
            } else {
                consumed.add(file.path)
                file.attachment.copy(name = attrs.str("fileName") ?: file.attachment.name)
            }
        }
        item.copy(attachments = listOfNotNull(attachment))
    }
    val unused = members.count { it.name !in documents && it.name !in consumed && !it.name.endsWith("/") }
    if (unused > 0) warnings.add(InterchangeWarning("ARCHIVE_MEMBERS_OMITTED", unused))
    return ImportPlan(items, plan.folders, warnings)
}

private class ArchiveAttachment(val path: String, val attachment: InterchangeAttachment, val size: Int)

/** The 1PUX payload uses a ZIP archive. These small, regular members can be stored directly. */
internal fun storedZip(entries: Map<String, ByteArray>): ByteArray {
    val directory = Buffer()
    val output = Buffer()
    entries.forEach { (name, bytes) ->
        val offset = output.size.toInt()
        val encoded = name.encodeToByteArray()
        val crc = crc32(bytes).toInt()
        output.writeIntLe(0x04034b50).writeShortLe(20).writeIntLe(0).writeIntLe(0)
            .writeIntLe(crc).writeIntLe(bytes.size).writeIntLe(bytes.size)
            .writeShortLe(encoded.size).writeShortLe(0).write(encoded).write(bytes)
        directory.writeIntLe(0x02014b50).writeShortLe(20).writeShortLe(20).writeIntLe(0).writeIntLe(0)
            .writeIntLe(crc).writeIntLe(bytes.size).writeIntLe(bytes.size)
            .writeShortLe(encoded.size).writeShortLe(0).writeShortLe(0).writeShortLe(0).writeShortLe(0)
            .writeIntLe(0).writeIntLe(offset).write(encoded)
    }
    val start = output.size.toInt()
    val size = directory.size.toInt()
    return output.write(directory.readByteArray()).writeIntLe(0x06054b50).writeIntLe(0)
        .writeShortLe(entries.size).writeShortLe(entries.size).writeIntLe(size).writeIntLe(start)
        .writeShortLe(0).readByteArray().also { require(it.size <= MAX_BYTES) }
}
