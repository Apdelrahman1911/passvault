package com.passvault.android.autofill

import android.service.autofill.FillRequest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AutofillOriginBindingTest {
    private val browser = InstalledCaller("org.private.browser", setOf("private-signer"))
    private val document = "https://accounts.example"
    private val form = ParsedForm(emptyMap(), setOf(document), document)

    private fun verify(parsed: ParsedForm, caller: InstalledCaller = browser) =
        AndroidTargetVerifier.fillTarget(caller, setOf(browser), parsed)

    @Test
    fun metadataIsRedacted() {
        assertEquals("ParsedForm([redacted])", form.toString())
        assertEquals("InstalledCaller([redacted])", browser.toString())
        assertEquals("AndroidFillTarget([redacted])", AndroidFillTarget(browser, document).toString())
    }

    @Test
    fun checksEveryFieldAgainstIndependentDocument() {
        val frame = "https://embedded.example"
        assertEquals(AndroidFillTarget(browser, document), verify(form))
        assertNull(verify(form.copy(origins = setOf(frame))))
        assertNull(verify(form.copy(origins = setOf(document, frame))))
        assertNull(verify(form.copy(origins = emptySet())))
    }

    @Test
    fun compatibilityRequestsRequireVerifiedWebTarget() {
        val flags = FillRequest.FLAG_COMPATIBILITY_MODE_REQUEST or FillRequest.FLAG_MANUAL_REQUEST
        val native = AndroidFillTarget(browser.copy(packageName = "org.native"), null)
        assertFalse(native.acceptsRequestFlags(flags))
        assertTrue(native.acceptsRequestFlags(FillRequest.FLAG_MANUAL_REQUEST))
        assertTrue(requireNotNull(verify(form)).acceptsRequestFlags(flags))
    }

    @Test
    fun requiresDocumentAndPinnedBrowserForWebForms() {
        val untrusted = browser.copy(packageName = "org.other")
        assertNull(verify(form.copy(topLevelOrigin = null)))
        assertNull(verify(form, untrusted))
        assertNull(verify(form.copy(topLevelOrigin = null), untrusted))
        val native = form.copy(topLevelOrigin = null, origins = emptySet())
        assertNull(verify(native))
        assertNull(verify(native, browser.copy(signers = setOf("other-signer"))))
        assertEquals(AndroidFillTarget(untrusted, null), verify(native, untrusted))
    }
}
