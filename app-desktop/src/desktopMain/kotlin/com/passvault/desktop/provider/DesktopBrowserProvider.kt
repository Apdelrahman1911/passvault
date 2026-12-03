package com.passvault.desktop.provider

import com.ionspin.kotlin.crypto.LibsodiumInitializer
import com.passvault.core.crypto.PasswordGenerator
import com.passvault.core.domain.model.VaultSessionState
import com.passvault.core.domain.repository.VaultRepository
import com.passvault.provider.ProviderPort
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.awt.Window
import java.nio.channels.Channels
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.prefs.Preferences
import javax.swing.JOptionPane
import javax.swing.JTextArea
import javax.swing.SwingUtilities

internal class DesktopBrowserProvider(
    private val port: ProviderPort,
    private val vault: VaultRepository,
    private val generator: PasswordGenerator,
    private val sessions: DesktopBrokerSessions,
) {
    private val preferences = Preferences.userNodeForPackage(DesktopBrowserProvider::class.java)
    private val window = PairingWindow()
    @Volatile private var broker: DesktopProviderBroker? = null
    @Volatile private var registration: BrowserRegistration? = null

    fun configure(owner: Window) {
        val family = JOptionPane.showInputDialog(
            owner, "Browser", "Pair with PassVault", JOptionPane.PLAIN_MESSAGE,
            null, arrayOf("firefox", "chrome", "edge", "safari"), "firefox",
        ) as? String ?: return
        val id = JOptionPane.showInputDialog(owner, "Installed extension ID", preferences.get("extensionId", ""))
            ?.trim() ?: return
        val valid = if (family in setOf("chrome", "edge")) id.matches(Regex("[a-p]{32}"))
            else id.matches(Regex("[a-zA-Z0-9@._-]{1,200}"))
        if (valid) {
            val selected = BrowserRegistration(family, id)
            preferences.put("family", family)
            preferences.put("extensionId", id)
            broker?.revoke()
            window.start(selected)
            registration = selected
        }
    }

    suspend fun listen(owner: Window) = withContext(Dispatchers.IO) {
        val location = System.getenv("PASSVAULT_SOCKET_DIR")?.let(Path::of)
            ?: Path.of(System.getProperty("user.home"), ".passvault", "native-messaging")
        val timer = Executors.newSingleThreadScheduledExecutor()
        try {
            DesktopProviderBroker.bind(location).use { endpoint ->
                broker = endpoint
                coroutineScope {
                    val observer = launch {
                        vault.getSessionState().collect {
                            if (it !is VaultSessionState.Unlocked) endpoint.revoke()
                        }
                    }
                    try {
                        accept(endpoint, owner, timer)
                    } finally {
                        observer.cancel()
                    }
                }
            }
        } finally {
            broker = null
            timer.shutdownNow()
        }
    }

    private suspend fun accept(
        endpoint: DesktopProviderBroker, owner: Window, timer: java.util.concurrent.ScheduledExecutorService,
    ) {
        val trust = NativeTrust(preferences, owner)
        val requests = DesktopRequests(port, generator, { consent(owner, it) }) { prompt, labels ->
            val task = FutureTask {
                val entries = labels.mapIndexed { index, label -> "${index + 1}. $label" }
                val selected = JOptionPane.showInputDialog(
                    owner, JTextArea(prompt).apply { isEditable = false }, "PassVault",
                    JOptionPane.QUESTION_MESSAGE, null, entries.toTypedArray(), entries.first(),
                )
                entries.indexOf(selected).takeIf { it >= 0 }
            }
            SwingUtilities.invokeAndWait(task)
            task.get()
        }
        LibsodiumInitializer.initialize()
        while (true) {
            runInterruptible {
                endpoint.serveOne { socket, _ ->
                    runCatching {
                        val profile = registration ?: savedRegistration()
                        val binding = kotlinx.coroutines.runBlocking { checkNotNull(sessions.open()) }
                        val channel = NativeConnection(profile, HostIdentity.load(), window, timer, trust)
                        val expiry = timer.schedule({ socket.close() }, 1, TimeUnit.HOURS)
                        try {
                            channel.authenticate(socket).use { encrypted ->
                                kotlinx.coroutines.runBlocking {
                                    check(binding.isCurrent())
                                    requests.serve(
                                        Channels.newInputStream(socket), Channels.newOutputStream(socket),
                                        encrypted, binding,
                                    )
                                }
                            }
                        } finally {
                            expiry.cancel(false)
                            port.revoke()
                        }
                    }
                }
            }
        }
    }

    private fun savedRegistration(): BrowserRegistration = BrowserRegistration(
        requireNotNull(preferences.get("family", null)), requireNotNull(preferences.get("extensionId", null)),
    )

    private class NativeTrust(private val prefs: Preferences, private val owner: Window) : BrowserTrust {
        private fun key(registration: BrowserRegistration): String {
            val bytes = "${registration.family}/${registration.extensionId}".encodeToByteArray()
            return "pin." + Base64.getUrlEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes))
        }

        override fun currentPin(registration: BrowserRegistration): String? = prefs.get(key(registration), null)
        override fun compare(registration: BrowserRegistration, words: String) =
            consent(owner, "Do the words in ${registration.family} match?\n$words")

        @Synchronized
        override fun confirmPin(registration: BrowserRegistration, previous: String?, authenticated: String): Boolean {
            if (currentPin(registration) != previous || (previous != null && authenticated != previous)) return false
            prefs.put(key(registration), authenticated)
            prefs.flush()
            return true
        }
    }

    private companion object {
        fun consent(owner: Window, message: String): Boolean {
            val task = FutureTask {
                val label = JTextArea(message).apply { isEditable = false }
                val choice = JOptionPane.showConfirmDialog(owner, label, "PassVault", JOptionPane.YES_NO_OPTION)
                choice == JOptionPane.YES_OPTION
            }
            SwingUtilities.invokeAndWait(task)
            return task.get()
        }
    }
}
