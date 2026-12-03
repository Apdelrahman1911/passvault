package com.passvault.core.crypto

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CryptoEngineRedactionTest {

    @Test
    fun `generation options redact caller supplied character rules`() {
        val options = PasswordGenerationOptions(requiredSets = listOf("private rule"), forbidden = "private value")
        assertFalse("private" in options.toString())
    }

    @Test
    fun `crypto key containers redact sensitive bytes in toString`() {
        val keySentinel = byteArrayOf(0x41, 0x42, 0x43, 0x44)
        val saltSentinel = byteArrayOf(0x51, 0x52, 0x53, 0x54)
        val tagSentinel = byteArrayOf(0x61, 0x62, 0x63, 0x64)

        val derived = DerivedKey(
            key = keySentinel.copyOf(),
            salt = saltSentinel.copyOf(),
            opsLimit = 3,
            memLimit = 64 * 1024 * 1024,
        )
        val encrypted = EncryptedData(
            ciphertext = keySentinel.copyOf(),
            nonce = saltSentinel.copyOf(),
            tag = tagSentinel.copyOf(),
        )
        val wrapped = WrappedKey(
            ciphertext = keySentinel.copyOf(),
            nonce = saltSentinel.copyOf(),
        )

        assertTrue("REDACTED" in derived.toString())
        assertFalse("65, 66" in derived.toString())
        assertTrue("REDACTED" in encrypted.toString())
        assertFalse("97, 98" in encrypted.toString())
        assertTrue("REDACTED" in wrapped.toString())
        assertFalse("81, 82" in wrapped.toString())

        derived.clear()
        encrypted.clear()
        wrapped.clear()
    }
}
