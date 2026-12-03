package com.passvault.core.interchange

import com.passvault.core.crypto.DesktopCryptoEngine
import com.passvault.core.interchange.model.InterchangeAttachment
import com.passvault.core.interchange.model.InterchangeCustomField
import com.passvault.core.interchange.model.InterchangeFormat
import com.passvault.core.interchange.model.InterchangeItem
import com.passvault.core.interchange.model.InterchangeItemType
import kotlinx.coroutines.runBlocking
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
}
