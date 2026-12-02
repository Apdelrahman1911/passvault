package com.passvault.android.autofill

import java.security.KeyPairGenerator
import java.security.Signature
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AndroidTargetVerifierTest {
    private val browser = InstalledCaller("org.browser", setOf("A", "B"))
    private val origin = "https://vault.example"

    @Test
    fun exactSignerSetRequired() {
        fun verify(caller: InstalledCaller) =
            AndroidTargetVerifier.browserOrigin(caller, setOf(browser), origin, listOf(origin))
        assertEquals(origin, verify(browser))
        assertNull(verify(browser.copy(signers = setOf("A"))))
        assertNull(verify(browser.copy(packageName = "org.webview")))
    }

    @Test
    fun rejectsMixedOrigins() {
        assertNull(AndroidTargetVerifier.browserOrigin(browser, setOf(browser), origin, listOf(origin, "$origin:444")))
    }

    @Test
    fun rejectsMalformedAndInsecureOrigins() {
        val cases = listOf("http://x", "https://user@x", "https://x:0", "https://x:", "https://x/a", "https://x%40y")
        for (invalid in cases) {
            assertNull(AndroidTargetVerifier.canonicalOrigin(invalid), invalid)
        }
    }

    @Test
    fun canonicalizesIdnAndPort() {
        val idn = AndroidTargetVerifier.canonicalOrigin("https://Bücher.example:8443")
        assertEquals("https://xn--bcher-kva.example:8443", idn)
        assertEquals(origin, AndroidTargetVerifier.canonicalOrigin("HTTPS://VAULT.EXAMPLE:443/"))
    }

    @Test
    fun nativeOriginRequiresOneSigner() {
        assertNull(browser.nativeOrigin())
        assertEquals("android:apk-key-hash:A", browser.copy(signers = setOf("A")).nativeOrigin())
    }

    @Test
    fun signedAssetLinksRequireVersionValidityScopeAndIntactPayload() {
        val pair = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        val row = "delegate_permission/common.get_login_creds\t$origin\torg.browser\tA,B"
        val payload = "PVDAL1\t7\t100\t200\n$row".toByteArray()
        val signature = Signature.getInstance("SHA256withECDSA").run {
            initSign(pair.private)
            update(payload)
            sign()
        }
        val assetLinks = OfflineAssetLinks(pair.public, 7)
        assertTrue(assetLinks.authorizes(payload, signature, 100, origin, browser))
        assertFalse(assetLinks.authorizes(payload, signature, 200, origin, browser))
        assertFalse(assetLinks.authorizes(payload, signature, 100, "$origin:444", browser))
        assertFalse(OfflineAssetLinks(pair.public, 8).authorizes(payload, signature, 100, origin, browser))
        payload[0] = 0
        assertFalse(assetLinks.authorizes(payload, signature, 100, origin, browser))
    }
}
