package com.passvault.android.credentials

import com.passvault.core.domain.provider.RevocationGenerationTracker
import com.passvault.core.passkeys.Algorithm
import com.passvault.core.passkeys.CeremonyValidator
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AndroidPasskeyRequestTest {
    private val challenge = encode(ByteArray(32))

    @Test
    fun lockedReplacedAndRevokedSessionsCannotResolvePasskeyStore() = runTest {
        val request = AndroidPasskeyRequest.parse(
            """{"rpId":"example.com","challenge":"$challenge"}""", false,
        )
        val verified = request.ceremony("https://example.com", ByteArray(32), null)
        val generations = RevocationGenerationTracker()
        var session: String? = null
        val port = VaultAndroidPasskeyPort({ session }, generations) { throw AssertionError("Store opened") }
        for (active in listOf(null, "replacement")) {
            session = active
            assertFailsWith<IllegalStateException> { port.transact(request, verified, "original", 0) { null } }
        }
        session = "original"
        generations.revoke()
        assertFailsWith<IllegalStateException> { port.transact(request, verified, "original", 0) { null } }
    }

    @Test
    fun browserHashIsPreservedAndRpMustMatchVerifiedOrigin() {
        val request = AndroidPasskeyRequest.parse(
            """{"rpId":"example.com","challenge":"$challenge"}""", false,
        )
        val hash = ByteArray(32) { 42 }
        assertTrue(browserRpMatches("https://accounts.example.com", request.rp))
        assertFalse(browserRpMatches("https://notexample.com", request.rp))
        assertFalse(browserRpMatches("https://attacker.s3.amazonaws.com", "amazonaws.com"))
        assertFalse(browserRpMatches("https://attacker.foo.kawasaki.jp", "kawasaki.jp"))
        assertContentEquals(hash, CeremonyValidator.validate(
            request.ceremony("https://accounts.example.com", hash, null), false,
        ).clientDataHash)
        assertFails { CeremonyValidator.validate(request.ceremony("https://notexample.com", hash, null), false) }
    }

    @Test
    fun nativeCeremonyRequiresExactVerifiedAssociation() {
        val request = AndroidPasskeyRequest.parse(
            """{"rpId":"example.com","challenge":"$challenge"}""", false,
        )
        val origin = "android:apk-key-hash:$challenge"
        assertFails { CeremonyValidator.validate(request.ceremony(origin, null, "other.com"), false) }
        assertEquals("example.com", CeremonyValidator.validate(
            request.ceremony(origin, null, "example.com"), false,
        ).rpId)
    }

    @Test
    fun registrationKeepsCompatibleAlgorithmsAndExclusionList() {
        val request = AndroidPasskeyRequest.parse(
            """{
              "challenge":"$challenge","rp":{"id":"example.com"},"user":{"id":"AQ"},
              "pubKeyCredParams":[{"type":"public-key","alg":-257},{"type":"public-key","alg":-7}],
              "excludeCredentials":[{"type":"public-key","id":"Ag"}],
              "authenticatorSelection":{"residentKey":"discouraged"}
            }""", true,
        )
        val options = checkNotNull(request.registration)
        assertFalse(options.discoverable)
        assertEquals(listOf(Algorithm.ES256), options.algorithms)
        assertContentEquals(byteArrayOf(2), options.exclude.single())
    }

    @Test
    fun crossOriginAndMalformedCredentialDescriptorsAreRefused() {
        assertFails {
            AndroidPasskeyRequest.parse(
                """{"rpId":"example.com","challenge":"$challenge","crossOrigin":true}""", false,
            )
        }
        assertFails {
            val bad = """{"rpId":"example.com","challenge":"$challenge",""" +
                """"allowCredentials":[{"type":"public-key","id":"AQ=="}]}"""
            AndroidPasskeyRequest.parse(bad, false)
        }
    }
}
