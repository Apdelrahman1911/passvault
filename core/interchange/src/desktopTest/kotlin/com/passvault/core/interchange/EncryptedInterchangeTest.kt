package com.passvault.core.interchange

import com.passvault.core.crypto.DesktopCryptoEngine
import com.passvault.core.interchange.model.InterchangeAttachment
import com.passvault.core.interchange.model.InterchangeCustomField
import com.passvault.core.interchange.model.InterchangeFormat
import com.passvault.core.interchange.model.InterchangeItem
import com.passvault.core.interchange.model.InterchangeItemType
import kotlinx.coroutines.runBlocking
import okio.Buffer
import okio.ByteString.Companion.toByteString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue

class EncryptedInterchangeTest {
    private val crypto = DesktopCryptoEngine()
    private val auth = PlaintextExportAuthorization(true, true)
    private val password = "fixture credentials".encodeToByteArray()
    private val items = InterchangeItemType.entries.map { type ->
        InterchangeItem(
            "=important,\"title\"\r\nsecond line", type, folder = "work/private", tags = listOf("tag"),
            totp = "otpauth://fixture", customFields = listOf(InterchangeCustomField("key", "value", true)),
            expiresAt = 25, attachments = listOf(InterchangeAttachment("fixture.txt", "YQ==")),
        )
    }

    @Test
    fun allItemTypesRoundTripThroughPortableFormats() = runBlocking {
        for (format in listOf(InterchangeFormat.PASSVAULT_JSON, InterchangeFormat.GENERIC_JSON,
            InterchangeFormat.GENERIC_CSV)) {
            val result = InterchangeExporter.exportWithWarnings(items, format, auth)
            assertTrue(result.warnings.isEmpty())
            assertEquals(format, FormatDetector.detect(result.bytes))
            assertEquals(items, InterchangeImporter.parse(result.bytes).items)
        }
        val encrypted = InterchangeExporter.exportEncryptedCsv(items, password, crypto, reauthenticated = true)
        assertEquals(InterchangeFormat.PASSVAULT_ENCRYPTED_CSV, FormatDetector.detect(encrypted))
        assertEquals(items, InterchangeImporter.parseEncryptedCsv(encrypted, password, crypto).items)
        assertFails { InterchangeImporter.parseEncryptedCsv(encrypted, byteArrayOf(1), crypto) }
        encrypted[encrypted.lastIndex] = (encrypted.last().toInt() xor 1).toByte()
        assertFails { InterchangeImporter.parseEncryptedCsv(encrypted, password, crypto) }
        Unit
    }

    @Test
    fun vendorExportsReportPerItemLossAndKeepSupportedRecords() = runBlocking {
        for (format in listOf(
            InterchangeFormat.BITWARDEN_JSON, InterchangeFormat.BITWARDEN_CSV, InterchangeFormat.ONEPASSWORD_CSV,
            InterchangeFormat.ONEPASSWORD_1PUX, InterchangeFormat.KEEPASS_CSV, InterchangeFormat.GOOGLE_CSV,
            InterchangeFormat.APPLE_CSV, InterchangeFormat.KEEPASS_XML,
        )) {
            val result = InterchangeExporter.exportWithWarnings(items, format, auth)
            assertTrue(result.warnings.isNotEmpty())
            assertTrue(result.warnings.all { it.ordinal in items.indices })
            assertTrue(InterchangeImporter.parse(result.bytes, format = format).items.isNotEmpty())
        }
        val database = InterchangeExporter.exportKeePassKdbx(items, password, crypto, reauthenticated = true)
        assertEquals(items, InterchangeImporter.parse(database.bytes, password = password).items)
        assertFails { InterchangeImporter.parse(database.bytes, password = byteArrayOf(1)) }
        Unit
    }

    @Test
    fun kdbx4WithProtectedStreamNoneAndOmittedStreamKeyOpensCleanly() {
        val xml = """<?xml version="1.0" encoding="UTF-8"?>
            <KeePassFile><Meta/><Root><Group><Name>Root</Name><Entry>
            <String><Key>Title</Key><Value>Unprotected Stream Entry</Value></String>
            <String><Key>UserName</Key><Value>alice</Value></String>
            <String><Key>Password</Key><Value>secret-value</Value></String>
            </Entry></Group></Root></KeePassFile>
        """.trimIndent().encodeToByteArray()
        val kdbx = buildKdbx4ProtectedStreamNone(xml, password)
        val imported = InterchangeImporter.parse(kdbx, password = password)
        assertEquals(1, imported.items.size)
        assertEquals("Unprotected Stream Entry", imported.items.single().title)
        assertEquals("alice", imported.items.single().username)
        assertEquals("secret-value", imported.items.single().password)
    }

    @Test
    fun xmlTreeRejectsDoctypeAndEntityDeclarations() {
        val xxe = """<!DOCTYPE foo [<!ENTITY xxe SYSTEM "file:///etc/passwd">]><KeePassFile/>"""
        assertFails { xmlTree(xxe) }
        Unit
    }

    private fun buildKdbx4ProtectedStreamNone(xml: ByteArray, secret: ByteArray): ByteArray {
        val seed = ByteArray(32) { (it + 1).toByte() }
        val transform = ByteArray(32) { (it + 33).toByte() }
        val nonce = ByteArray(12) { (it + 65).toByte() }
        val rounds = 1L
        val params = Buffer().writeShortLe(256)
            .writeByte(0x42).writeIntLe(5).writeUtf8("\$UUID")
            .writeIntLe(16).write("c9d9f39a628a4460bf740d08c18a4fea".hexToByteArray())
            .writeByte(0x42).writeIntLe(1).writeUtf8("S").writeIntLe(32).write(transform)
            .writeByte(5).writeIntLe(1).writeUtf8("R").writeIntLe(8).writeLongLe(rounds)
            .writeByte(0).readByteArray()
        val header = Buffer().write("03d9a29a67fb4bb5".hexToByteArray()).writeIntLe(0x40000)
            .writeByte(2).writeIntLe(16).write("d6038a2b8b6f4cb5a524339a31dbb59a".hexToByteArray())
            .writeByte(3).writeIntLe(4).writeIntLe(0)
            .writeByte(4).writeIntLe(32).write(seed)
            .writeByte(7).writeIntLe(12).write(nonce)
            .writeByte(11).writeIntLe(params.size).write(params)
            .writeByte(0).writeIntLe(4).write(byteArrayOf(13, 10, 13, 10)).readByteArray()
        val input = secret.toByteString().sha256().toByteArray().toByteString().sha256().toByteArray()
        aesTransform(input, transform, rounds.toInt())
        val transformed = input.toByteString().sha256().toByteArray()
        val material = seed + transformed
        val key = material.toByteString().sha256().toByteArray()
        val hmacBase = (material + 1.toByte()).toByteString().sha512().toByteArray()
        // Inner header: ProtectedStreamAlgorithm = 0 (None) and NO field 2 (ProtectedStreamKey).
        val inner = Buffer().writeByte(1).writeIntLe(4).writeIntLe(0).writeByte(0).writeIntLe(0)
            .write(xml).readByteArray()
        val cipher = StreamCipher(key, nonce, false)
        val encrypted = try {
            cipher.apply(inner)
        } finally {
            cipher.clear()
        }
        fun hmacTag(index: Long, data: ByteArray): ByteArray {
            val blockKey = Buffer().writeLongLe(index).write(hmacBase).readByteArray()
                .toByteString().sha512().toByteArray()
            return data.toByteString().hmacSha256(blockKey.toByteString()).toByteArray()
        }
        val block0Data = Buffer().writeLongLe(0L).writeIntLe(encrypted.size).write(encrypted).readByteArray()
        val block1Data = Buffer().writeLongLe(1L).writeIntLe(0).readByteArray()
        return Buffer().write(header)
            .write(header.toByteString().sha256().toByteArray())
            .write(hmacTag(-1L, header))
            .write(hmacTag(0L, block0Data)).writeIntLe(encrypted.size).write(encrypted)
            .write(hmacTag(1L, block1Data)).writeIntLe(0)
            .readByteArray()
    }
}
