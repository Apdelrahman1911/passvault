package com.passvault.core.interchange

import com.passvault.core.interchange.model.InterchangeFormat
import com.passvault.core.interchange.model.InterchangeItem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

internal fun fixture(name: String) =
    requireNotNull(GoldenTest::class.java.getResourceAsStream("/interchange/" + name)).use { it.readBytes() }

class GoldenTest {
    fun verify(name: String, format: InterchangeFormat, password: String? = null) {
        val data = fixture(name)
        assertEquals(format, FormatDetector.detect(data, name))
        val plan = InterchangeImporter.parse(data, name, password = password?.encodeToByteArray())
        val schema = Json.parseToJsonElement(fixture("expected-canonical.json").decodeToString()).jsonObject
        val expected = schema.getValue(name).jsonArray
        assertEquals(expected.size, plan.items.size)
        val codec = Json { encodeDefaults = true }
        expected.zip(plan.items).forEach { (record, item) ->
            val values = codec.encodeToJsonElement(InterchangeItem.serializer(), item).jsonObject + item.metadata
            for ((key, value) in record.jsonObject) assertEquals(value, values[key], key)
        }
    }

}

class CsvGoldenTest {
    private val golden = GoldenTest()

    @Test
    fun `google passwords csv`() =
        golden.verify("google/passwords.csv", InterchangeFormat.GOOGLE_CSV)

    @Test
    fun `apple passwords csv`() =
        golden.verify("apple/passwords.csv", InterchangeFormat.APPLE_CSV)

    @Test
    fun `onepassword export csv`() =
        golden.verify("onepassword/export.csv", InterchangeFormat.ONEPASSWORD_CSV)

    @Test
    fun `onepassword export 1pux`() =
        golden.verify("onepassword/export.1pux", InterchangeFormat.ONEPASSWORD_1PUX)

    @Test
    fun `generic items csv`() =
        golden.verify("generic/items.csv", InterchangeFormat.GENERIC_CSV)

    @Test
    fun `generic items json`() =
        golden.verify("generic/items.json", InterchangeFormat.GENERIC_JSON)

}

class StructuredGoldenTest {
    private val golden = GoldenTest()

    @Test
    fun `keepass export xml`() =
        golden.verify("keepass/export.xml", InterchangeFormat.KEEPASS_XML)

    @Test
    fun `keepass export csv`() =
        golden.verify("keepass/export.csv", InterchangeFormat.KEEPASS_CSV)

    @Test
    fun `keepass export-v3 kdbx`() =
        golden.verify("keepass/export-v3.kdbx", InterchangeFormat.KEEPASS_KDBX, "passvault-fixture-kdbx3")

    @Test
    fun `keepass export-v4 kdbx`() =
        golden.verify("keepass/export-v4.kdbx", InterchangeFormat.KEEPASS_KDBX, "passvault-fixture-kdbx4")

    @Test
    fun `bitwarden export json`() =
        golden.verify("bitwarden/export.json", InterchangeFormat.BITWARDEN_JSON)

    @Test
    fun `bitwarden export csv`() =
        golden.verify("bitwarden/export.csv", InterchangeFormat.BITWARDEN_CSV)

}

class CryptographyTest {
    @Test
    fun headerAndFirstBlockHmacAreVerifiedIndependently() {
        val golden = fixture("keepass/export-v4.kdbx")
        val cursor = buffer(golden)
        cursor.position(12)
        do {
            val tag = cursor.get()
            cursor.take(cursor.int)
        } while (tag.toInt() != 0)
        val headerMac = cursor.offset + 32
        for (offset in listOf(headerMac, headerMac + 32)) {
            val altered = golden.copyOf()
            altered[offset] = (altered[offset].toInt() xor 1).toByte()
            assertFailsWith<IllegalArgumentException> {
                InterchangeImporter.parse(altered, password = "passvault-fixture-kdbx4".encodeToByteArray())
            }
        }
    }

    @Test
    fun argon2idChaChaContainer() {
        val expected = InterchangeImporter.parse(fixture("keepass/export.xml")).items
        val data = fixture("keepass/argon2id-chacha.kdbx")
        val result = InterchangeImporter.parse(data, password = "passvault-fixture-kdbx4".encodeToByteArray())
        assertEquals(expected, result.items)
    }

    @Test
    fun `Argon2id matches independent libargon2 vectors`() {
        val vectors = listOf(
            "b9e3bfda58fb95f1e1e479af4e01bfade5a0dba34d400a254f770462674169e6",
            "c7904b6301d03676acbd4dd657486c42509ccc6d0113fce6495ef4b693392fbf",
        )
        vectors.forEachIndexed { i, expected ->
            assertEquals(expected, argon2id("password".encodeToByteArray(), "somesalt".encodeToByteArray(),
                65536, 3, i+1).toHexString())
        }
    }

    @Test
    fun `wrong credentials and malformed containers fail closed`() {
        for (version in 3..4) {
            val data = fixture("keepass/export-v$version.kdbx")
            assertFailsWith<IllegalArgumentException> { InterchangeImporter.parse(data, password = byteArrayOf(0)) }
            data[data.lastIndex - 10] = (data[data.lastIndex - 10].toInt() xor 1).toByte()
            assertFailsWith<IllegalArgumentException> {
                InterchangeImporter.parse(data, password = "passvault-fixture-kdbx$version".encodeToByteArray())
            }
        }
        for (file in listOf("malformed-truncated.kdbx", "wrong-magic.kdbx", "xml-xxe.xml")) {
            assertFailsWith<IllegalArgumentException> { InterchangeImporter.parse(fixture("adversarial/$file"), file,
                password = "passvault-fixture-kdbx4".encodeToByteArray()) }
        }
    }
}
