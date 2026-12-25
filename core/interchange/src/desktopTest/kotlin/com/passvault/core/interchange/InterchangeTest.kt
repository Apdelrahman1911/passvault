package com.passvault.core.interchange

import com.passvault.core.interchange.model.ImportPlan
import com.passvault.core.interchange.model.InterchangeFolder
import com.passvault.core.interchange.model.InterchangeCustomField
import com.passvault.core.interchange.model.InterchangeFormat
import com.passvault.core.interchange.model.InterchangeItem
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class InterchangeTest {
    private val grant = PlaintextExportAuthorization(true, true)
    private val item = InterchangeItem("بريد ✨", username = "日本語", password = "\"x,&\n", folder = "مجلد",
        urls = listOf("https://example.test", "https://two.test"), notes = "line\r\nline", totp = "secret",
        customFields = listOf(InterchangeCustomField("ref", "a&<b", hidden = true)))
    private val formats = listOf(InterchangeFormat.GENERIC_JSON, InterchangeFormat.GENERIC_CSV,
        InterchangeFormat.BITWARDEN_JSON, InterchangeFormat.KEEPASS_XML)

    @Test
    fun authorization() {
        for (format in formats) for (auth in listOf(null, grant.copy(reauthenticated = false),
            grant.copy(acknowledgedRisk = false))) {
            assertFailsWith<SecurityException> { InterchangeExporter.export(listOf(item), format, auth) }
        }
    }

    @Test
    fun roundTrips() {
        for (format in formats) {
            val bytes = InterchangeExporter.export(listOf(item), format, grant)
            val result = InterchangeImporter.parse(bytes, format = format).items.single()
            assertEquals(item, result.copy(metadata = item.metadata, sourceFolderId = null, uriMatch = emptyList()))
        }
    }

    @Test
    fun vendorCsvExportsUseDetectableHeadersAndProtectPasswordCells() {
        val entry = InterchangeItem("title", password = "+secret", urls = listOf("https://example.test"))
        val vendors = listOf(InterchangeFormat.BITWARDEN_CSV, InterchangeFormat.KEEPASS_CSV,
            InterchangeFormat.GOOGLE_CSV, InterchangeFormat.APPLE_CSV, InterchangeFormat.ONEPASSWORD_CSV)
        for (format in vendors) {
            val bytes = InterchangeExporter.export(listOf(entry), format, grant)
            assertEquals(format, FormatDetector.detect(bytes))
            assertEquals("'+secret", InterchangeImporter.parse(bytes).items.single().password)
        }
    }

    @Test
    fun redaction() {
        for (value in listOf(item, item.customFields.single(), StoredItem("id", item),
            InterchangeFolder("secret"), ImportPlan(listOf(item)))) {
            assertEquals("[redacted]", value.toString())
        }
    }

    @Test
    fun formulaNeutralization() {
        val text = fixture("adversarial/csv-formula-injection.csv").decodeToString()
        val items = csvRows(text, ',').drop(1).map {
            InterchangeItem(it[1], password = it[1], notes = "'literal")
        }.toList()
        val exported = InterchangeExporter.export(items, InterchangeFormat.GENERIC_CSV, grant)
        val rows = csvRows(exported.decodeToString(), ',').drop(1).toList()
        assertEquals(items.map { "'" + it.title }, rows.map { it.first() })
        assertEquals(items, InterchangeImporter.parse(exported).items)
    }

    @Test
    fun csvMappingAndSyntax() {
        val csv = "\uFEFFp,t,n\r\n\"a\"\"b\",مرحبا,\"x\r\ny\"\r\n"
        val mapping = GenericCsvColumnMapping(mapOf("password" to 0, "title" to 1, "notes" to 2))
        val result = InterchangeImporter.parse(csv.encodeToByteArray(), mapping = mapping).items.single()
        assertEquals("a\"b", result.password)
        assertEquals("x\r\ny", result.notes)
        assertEquals(listOf("a", ""), csvRows("a,", ',').single())
        for (invalid in listOf("title,a\nx", "title\n\"unclosed", "title\n\"x\"tail", "title\nx\"y")) {
            assertFailsWith<IllegalArgumentException> { InterchangeImporter.parse(invalid.encodeToByteArray()) }
        }
    }

    @Test
    fun bitwardenRetainsMatchModesWhenOptionalUrisAreAbsent() {
        val json = """{"encrypted":false,"items":[{"type":1,"name":"entry","fields":null,
            "login":{"uris":[{"uri":null,"match":2},{"uri":"https://example.test","match":3}]}}]}"""
        val parsed = InterchangeImporter.parse(json.encodeToByteArray()).items.single()
        assertEquals(listOf("https://example.test"), parsed.urls)
        assertEquals(listOf(3), parsed.uriMatch)
        assertFailsWith<IllegalArgumentException> {
            InterchangeImporter.parse(json.replace("\"fields\":null", "\"fields\":{}").encodeToByteArray())
        }
    }

    @Test
    fun bitwardenToleratesDanglingFolderIdAndSkipsTrashedItems() {
        val json = """{"encrypted":false,"folders":[{"id":"f1","name":"Work"}],"items":[
            {"type":1,"name":"orphan","folderId":"missing-folder","login":{"username":"u","password":"p"}},
            {"type":1,"name":"deleted","deletedDate":"2026-01-01T00:00:00Z","login":{"username":"x","password":"y"}}
        ]}"""
        val parsed = InterchangeImporter.parse(json.encodeToByteArray()).items
        assertEquals(1, parsed.size)
        assertEquals("orphan", parsed.single().title)
        assertEquals(null, parsed.single().folder)
    }

    @Test
    fun csvSkipsBlankLinesAndSupportsFirefoxHeaderWithoutTitle() {
        val firefox = "url,username,password\r\nhttps://example.test/login,alice,secret\r\n\r\n"
        val parsed = InterchangeImporter.parse(firefox.encodeToByteArray()).items
        assertEquals(1, parsed.size)
        assertEquals("example.test", parsed.single().title)
        assertEquals("alice", parsed.single().username)
        assertEquals(null, parsed.single().totp)
    }

    @Test
    fun archiveLimits() {
        fun archive(name: String, bytes: ByteArray): ByteArray {
            val output = ByteArrayOutputStream()
            ZipOutputStream(output).use { zip ->
                for (entry in listOf("export.attributes" to """{"version":3}""".encodeToByteArray(),
                    "export.data" to """{"accounts":[]}""".encodeToByteArray(), name to bytes)) {
                    zip.putNextEntry(ZipEntry(entry.first))
                    zip.write(entry.second)
                    zip.closeEntry()
                }
            }
            return output.toByteArray()
        }
        assertTrue(InterchangeImporter.parse(archive("files/ok", byteArrayOf(1))).items.isEmpty())
        for (bad in listOf(archive("../escape.txt", byteArrayOf(1)), archive("files/ratio", ByteArray(6291456)),
            archive("files/size", ByteArray(MAX_BYTES + 1)))) {
            assertFailsWith<IllegalArgumentException> { InterchangeImporter.parse(bad) }
        }
    }

    @Test
    fun keepassXmlRejectsDtdAndExternalEntities() {
        val xxe = """<?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE KeePassFile [<!ENTITY xxe SYSTEM "file:///etc/passwd">]>
            <KeePassFile><Root><Group><Name>Root</Name><Entry>
            <String><Key>Title</Key><Value>&xxe;</Value></String>
            </Entry></Group></Root></KeePassFile>""".trimIndent()
        assertFailsWith<Exception> {
            InterchangeImporter.parse(xxe.encodeToByteArray(), format = InterchangeFormat.KEEPASS_XML)
        }
    }
}
