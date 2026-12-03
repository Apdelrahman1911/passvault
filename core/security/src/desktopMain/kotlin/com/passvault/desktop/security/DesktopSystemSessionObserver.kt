package com.passvault.desktop.security

import java.awt.Desktop
import java.awt.desktop.ScreenSleepEvent
import java.awt.desktop.ScreenSleepListener
import java.awt.desktop.SystemEventListener
import java.awt.desktop.SystemSleepEvent
import java.awt.desktop.SystemSleepListener
import java.awt.desktop.UserSessionEvent
import java.awt.desktop.UserSessionListener

/** Keep the focus-loss policy installed alongside this observer for platforms with partial event support. */
class DesktopSystemSessionObserver internal constructor(
    private val unregister: List<() -> Unit>,
) : AutoCloseable {
    val hasNativeEvents: Boolean get() = unregister.isNotEmpty()

    private var closed = false

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        unregister.forEach { it() }
    }

    companion object {
        fun install(onLock: () -> Unit): DesktopSystemSessionObserver {
            val desktop = try {
                if (Desktop.isDesktopSupported()) Desktop.getDesktop() else null
            } catch (_: RuntimeException) {
                null
            } ?: return DesktopSystemSessionObserver(emptyList())
            return install(desktop::isSupported, desktop::addAppEventListener, desktop::removeAppEventListener, onLock)
        }

        internal fun install(
            supports: (Desktop.Action) -> Boolean,
            add: (SystemEventListener) -> Unit,
            remove: (SystemEventListener) -> Unit,
            onLock: () -> Unit,
        ): DesktopSystemSessionObserver {
            val listeners = mapOf(
                Desktop.Action.APP_EVENT_SYSTEM_SLEEP to object : SystemSleepListener {
                    override fun systemAboutToSleep(event: SystemSleepEvent) = onLock()
                    override fun systemAwoke(event: SystemSleepEvent) = Unit
                },
                Desktop.Action.APP_EVENT_SCREEN_SLEEP to object : ScreenSleepListener {
                    override fun screenAboutToSleep(event: ScreenSleepEvent) = onLock()
                    override fun screenAwoke(event: ScreenSleepEvent) = Unit
                },
                Desktop.Action.APP_EVENT_USER_SESSION to object : UserSessionListener {
                    override fun userSessionDeactivated(event: UserSessionEvent) = onLock()
                    override fun userSessionActivated(event: UserSessionEvent) = Unit
                },
            )
            return DesktopSystemSessionObserver(listeners.mapNotNull { (action, listener) ->
                try {
                    if (!supports(action)) null else {
                        add(listener)
                        val unregister: () -> Unit = { runCatching { remove(listener) } }
                        unregister
                    }
                } catch (_: RuntimeException) {
                    null
                }
            })
        }
    }
}
