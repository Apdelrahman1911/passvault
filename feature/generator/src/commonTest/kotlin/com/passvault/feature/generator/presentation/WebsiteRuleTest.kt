package com.passvault.feature.generator.presentation

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WebsiteRuleTest {
    @Test
    fun generationHonorsLengthAndAlphabet() = runTest {
        val rule = WebsiteRule("example.org", "12", "14", required = "AZ", forbidden = "!@")
        for (preferred in listOf(8, 16)) {
            val password = rule.generate(preferred) { bound -> bound - 1 }
            assertEquals(preferred.coerceIn(12, 14), password.length)
            assertTrue("AZ".all { it in password })
            assertTrue(password.none { it in "!@" })
        }
    }

    @Test
    fun impossibleRulesAreRejected() {
        val rule = WebsiteRule("example.org")
        assertFalse(rule.copy(minimum = "129").valid)
        assertFalse(rule.copy(required = "A", forbidden = "A").valid)
        assertFalse(rule.copy(forbidden = ('!'..'~').joinToString("")).valid)
        assertFalse(rule.copy(domain = "https://example.org/path").valid)
    }
}
