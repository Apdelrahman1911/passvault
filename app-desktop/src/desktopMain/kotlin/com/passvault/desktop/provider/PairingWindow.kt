package com.passvault.desktop.provider

import java.util.concurrent.TimeUnit

internal data class BrowserRegistration(val family: String, val extensionId: String)

/** Local desktop UI opens one attempt for the selected registration. Window deadlines use monotonic time. */
internal class PairingWindow(private val now: () -> Long = System::nanoTime) {
    private var selected: BrowserRegistration? = null
    private var opened = 0L
    private val attempts = ArrayDeque<Long>()

    @Synchronized
    fun start(registration: BrowserRegistration) {
        opened = now()
        selected = registration
    }

    @Synchronized
    fun clear() {
        selected = null
    }

    @Synchronized
    fun consume(registration: BrowserRegistration): Long {
        val time = now()
        require(registration == selected)
        selected = null
        val remaining = TimeUnit.SECONDS.toNanos(60) - (time - opened)
        require(remaining > 0)
        while (attempts.isNotEmpty() && time - attempts.first() >= TimeUnit.MINUTES.toNanos(10)) attempts.removeFirst()
        require(attempts.size < 3)
        attempts.addLast(time)
        return remaining
    }
}
