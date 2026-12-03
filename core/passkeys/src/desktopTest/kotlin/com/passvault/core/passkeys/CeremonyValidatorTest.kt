package com.passvault.core.passkeys

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue

class CeremonyValidatorTest {
    private val challenge = "AAAAAAAAAAAAAAAAAAAAAA"
    private fun ceremony(rp: String, origin: String) = Ceremony(rp, origin, challenge, true, true)

    @Test
    fun originAndRpBoundaries() {
        val valid = ceremony("EXAMPLE.TEST", "HTTPS://LOGIN.EXAMPLE.TEST:443")
        val canonical = CeremonyValidator.validate(valid, true)
        assertEquals("example.test", canonical.rpId)
        assertTrue(requireNotNull(canonical.clientDataJSON).decodeToString().contains("https://login.example.test\""))
        for (origin in listOf("http://example.test", "https://badexample.test", "https://example.test/",
            "https://user@example.test", "https://example.test:65536", "https://example.test?x")) {
            assertFails { CeremonyValidator.validate(ceremony("example.test", origin), false) }
        }
        for (rp in listOf("foo.ck", "blogspot.com", "example.local", "home.arpa", "127.1", "0x7f000001", "[::1]")) {
            assertFails { CeremonyValidator.validate(ceremony(rp, "https://$rp"), false) }
        }
        assertEquals("www.ck", CeremonyValidator.validate(ceremony("www.ck", "https://www.ck"), false).rpId)
    }

    @Test
    fun malformedOptions() {
        val origin = "https://example.test"
        val rp = "example.test"
        for (invalid in listOf(
            Ceremony(rp, origin, challenge + "=", true, true),
            Ceremony(rp, origin, "AA", true, true),
            Ceremony(rp, origin, challenge, true, true, type = "password"),
            Ceremony(rp, origin, challenge, true, true, osClientDataHash = ByteArray(31)),
            ceremony(rp, "android:apk-key-hash:" + CeremonyValidator.base64.encode(ByteArray(32))),
        )) assertFails { CeremonyValidator.validate(invalid, true) }
    }
}
