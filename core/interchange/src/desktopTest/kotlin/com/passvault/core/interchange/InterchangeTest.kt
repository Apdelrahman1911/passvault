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
    fun redaction() {
        for (value in listOf(item, item.customFields.single(), StoredItem("id", item),
            InterchangeFolder("secret"), ImportPlan(listOf(item)))) {
            assertEquals("[redacted]", value.toString())
        }
    }

    @Test
    fun formulaNeutralization() {
        val text = fixture("adversarial/csv-formula-injection.csv").decodeToString()
        val items = csvRows(text, ',').drop(1).map { InterchangeItem(it[1]) }.toList()
        val exported = InterchangeExporter.export(items, InterchangeFormat.GENERIC_CSV, grant)
        assertEquals(items.map { "'" + it.title }, InterchangeImporter.parse(exported).items.map { it.title })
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
}
