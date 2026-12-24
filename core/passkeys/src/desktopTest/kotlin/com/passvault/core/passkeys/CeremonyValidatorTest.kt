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
        for (rp in listOf("foo.ck", "blogspot.com", "example.local", "home.arpa", "127.1", "0x7f000001", "[::1]",
            "kawasaki.jp", "compute.amazonaws.com", "s3.amazonaws.com")) {
            assertFails { CeremonyValidator.validate(ceremony(rp, "https://$rp"), false) }
        }
        // WebAuthn §5.1.3: cannot scope RP ID above origin's registrable domain across PSL boundaries.
        assertFails {
            CeremonyValidator.validate(ceremony("amazonaws.com", "https://attacker.s3.amazonaws.com"), false)
        }
        assertFails { CeremonyValidator.validate(ceremony("kawasaki.jp", "https://attacker.foo.kawasaki.jp"), false) }
        assertEquals(
            "attacker.s3.amazonaws.com",
            CeremonyValidator.validate(
                ceremony("attacker.s3.amazonaws.com", "https://sub.attacker.s3.amazonaws.com"),
                false,
            ).rpId,
        )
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
