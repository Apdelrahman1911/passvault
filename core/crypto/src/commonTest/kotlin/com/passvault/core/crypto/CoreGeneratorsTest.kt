package com.passvault.core.crypto

import com.passvault.core.testing.fakes.FakeCryptoEngine
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class CoreGeneratorsTest {
    private val crypto = FakeCryptoEngine()

    @Test
    fun `passphrase generator honors word count separator and bounds`() = runTest {
        val generator = PassphraseGenerator(crypto)
        val generated = generator.generate(wordCount = 8, separator = ".").getOrThrow()
        try {
            val parts = generated.concatToString().split(".")
            assertEquals(8, parts.size)
            assertTrue(parts.all { it.length >= 6 })
            assertEquals(80, PassphraseGenerator.entropyBits(8))
        } finally {
            generated.fill('\u0000')
        }
        assertTrue(generator.generate(wordCount = 5).isFailure)
        assertTrue(generator.generate(wordCount = 13).isFailure)
        assertTrue(generator.generate(wordCount = 8, separator = "-----").isFailure)
    }

    @Test
    fun `username generator produces valid alphanumeric pronounceable and alias formats`() = runTest {
        val generator = UsernameGenerator(crypto)
        val alpha = generator.alphanumeric(16)
        assertEquals(16, alpha.length)
        assertTrue(alpha.all { it in 'a'..'z' || it in '0'..'9' })

        val pronounceable = generator.pronounceable()
        assertTrue(Regex("[a-z]+-[a-z]+[0-9]{1,2}").matches(pronounceable))

        val plus = generator.plusAddress("alex", "github", "example.com")
        assertTrue(Regex("alex\\+github\\.[a-z0-9]{8}@example\\.com").matches(plus))

        val catchAll = generator.catchAll("stripe", "my-domain.io")
        assertTrue(Regex("stripe\\.[a-z0-9]{8}@my-domain\\.io").matches(catchAll))

        assertFailsWith<IllegalArgumentException> { generator.alphanumeric(0) }
        assertFailsWith<IllegalArgumentException> { generator.alias("no-token", "u", "s", "example.com") }
    }
}
