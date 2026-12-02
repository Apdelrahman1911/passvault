package com.passvault.desktop.provider

import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertFailsWith

class PairingWindowTest {
    @Test
    fun requiresAnExplicitFreshWindowPerAttemptAndRateLimitsInterruptedAttempts() {
        val browser = BrowserRegistration("chrome", "example")
        var clock = 0L
        val window = PairingWindow { clock }
        assertFailsWith<IllegalArgumentException> { window.consume(browser) }
        repeat(3) {
            window.start(browser)
            window.consume(browser)
            assertFailsWith<IllegalArgumentException> { window.consume(browser) }
        }
        window.start(browser)
        assertFailsWith<IllegalArgumentException> { window.consume(browser) }
        clock += TimeUnit.MINUTES.toNanos(10)
        window.start(browser)
        window.consume(browser)
        window.start(browser)
        clock += TimeUnit.SECONDS.toNanos(60)
        assertFailsWith<IllegalArgumentException> { window.consume(browser) }
    }
}
