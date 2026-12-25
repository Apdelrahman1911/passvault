package com.passvault.desktop.provider

import com.ionspin.kotlin.crypto.LibsodiumInitializer
import com.passvault.core.crypto.PasswordGenerator
import com.passvault.core.database.repository.VaultSessionManager
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.domain.model.VaultSessionState
import com.passvault.core.domain.provider.RevocationGenerationTracker
import com.passvault.core.domain.repository.AppSettings
import com.passvault.core.domain.repository.AppSettingsStore
import com.passvault.core.domain.repository.VaultRepository
import com.passvault.core.passkeys.EncryptedVaultPasskeyStore
import com.passvault.core.security.ClipboardService
import com.passvault.desktop.DesktopDialogText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.awt.Window
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.prefs.Preferences
import javax.swing.JTextField

internal class DesktopBrowserProvider(
    private val vault: VaultRepository,
    private val generator: PasswordGenerator,
    private val sessions: DesktopBrokerSessions,
    private val clipboard: ClipboardService,
    private val settings: AppSettingsStore,
    private val vaultServices: () -> Pair<EncryptedVaultPasskeyStore, VaultSessionManager>,
) {
    private val preferences = Preferences.userNodeForPackage(DesktopBrowserProvider::class.java)
    private val window = PairingWindow()
    private val generations = RevocationGenerationTracker()
    @Volatile private var broker: DesktopProviderBroker? = null
    @Volatile private var registration: BrowserRegistration? = null

    fun configure(owner: Window) {
        val text = DesktopDialogText()
        val title = text.text("Pair with PassVault", "الاقتران مع باس فولت")
        val families = listOf("firefox", "chrome", "edge", "safari")
        val names = listOf("Firefox", "Chrome", "Edge", "Safari").map(text::identifier)
        val browser = text.choose(owner, text.text("Browser", "المتصفح"), title, names) ?: return
        val family = families[browser]
        val field = JTextField(preferences.get("extensionId", ""), 30)
        val label = text.label(text.text("Installed extension ID", "معرّف الإضافة المثبتة"))
        if (!text.confirm(owner, arrayOf<Any>(label, field), title)) return
        val id = field.text.trim()
        val valid = if (family in setOf("chrome", "edge")) id.matches(Regex("[a-p]{32}"))
            else id.matches(Regex("[a-zA-Z0-9@._-]{1,200}"))
        if (valid) {
            val selected = BrowserRegistration(family, id)
            preferences.put("family", family)
            preferences.put("extensionId", id)
            revoke()
            registration = selected
            window.start(selected)
        } else {
            text.notice(owner, text.text("Invalid extension ID.", "معرّف الإضافة غير صالح."), title)
        }
    }

    fun revoke() {
        generations.revoke()
        window.clear()
        broker?.revoke()
    }

    suspend fun listen(owner: Window) = withContext(Dispatchers.IO) {
        val root = Path.of(System.getProperty("user.home"), ".passvault")
        val location = System.getenv("PASSVAULT_SOCKET_DIR")?.let(Path::of)
            ?: com.passvault.desktop.security.createOrHardenPrivateDesktopDirectory(root).resolve("native-messaging")
        val timer = Executors.newSingleThreadScheduledExecutor()
        try {
            DesktopProviderBroker.bind(location).use { endpoint ->
                broker = endpoint
                coroutineScope {
                    val observer = launch(start = CoroutineStart.UNDISPATCHED) {
                        var previous: VaultSessionState? = null
                        vault.getSessionState().collect {
                            val replaced = previous is VaultSessionState.Unlocked && previous != it
                            if (it !is VaultSessionState.Unlocked || replaced) revoke()
                            previous = it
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

    private suspend fun accept(endpoint: DesktopProviderBroker, owner: Window, timer: ScheduledExecutorService) {
        LibsodiumInitializer.initialize()
        while (true) {
            runInterruptible {
                endpoint.serveOne { peer, _ ->
                    runCatching { servePeer(peer, owner, timer) }.onFailure { error ->
                        if (error is CancellationException || error is InterruptedException) throw error
                    }
                }
            }
        }
    }

    private fun servePeer(peer: BrokerPeer, owner: Window, timer: ScheduledExecutorService) {
        val profile = registration ?: savedRegistration()
        BrowserInbox(peer).use { inbox ->
            val binding = runBlocking { checkNotNull(sessions.open { inbox.isOpen }) }
            binding.use {
                val expiry = timer.schedule({ peer.close() }, 1, TimeUnit.HOURS)
                try {
                    val connected = { inbox.isOpen }
                    val trust = NativeTrust(preferences, owner, connected)
                    val channel = NativeConnection(profile, HostIdentity.load(), window, timer, trust)
                    channel.authenticate(peer, inbox::read) { inbox.isOpen }.use { encrypted ->
                        runBlocking {
                            check(binding.isCurrent())
                            requests(owner, binding, connected).serve(inbox::read, peer.output, encrypted, binding)
                        }
                    }
                } finally {
                    expiry.cancel(false)
                }
            }
        }
    }

    private suspend fun requests(
        owner: Window, binding: DesktopBrokerSessions.Binding, connected: () -> Boolean,
    ): DesktopRequests {
        val (store, verification) = vaultServices()
        check(binding.isCurrent())
        val authenticator = DesktopPasskeys({ store }, generations)
        return DesktopRequests(
            generator, clipboard, {
                settings.load().getOrDefault(AppSettings()).normalized().clipboardClearSeconds
            },
            approve = { prompt -> DesktopDialogText().confirm(owner, prompt, "PassVault", connected) },
            select = { prompt, choices -> DesktopDialogText().choose(owner, prompt, "PassVault", choices, connected) },
            passkeys = { vaultId -> authenticator.takeIf { binding.primaryId == vaultId } },
            verify = { verifyPresence(owner, it, connected, verification) },
        )
    }

    private suspend fun verifyPresence(
        owner: Window, prompt: String, active: () -> Boolean, verification: VaultSessionManager,
    ): Boolean {
        val text = DesktopDialogText()
        val title = text.text("Verify passkey request", "التحقق من طلب مفتاح المرور")
        val password = text.password(owner, prompt, title, active)
            ?: return false
        val secret = SensitiveText.from(password)
        return try {
            verification.matchesMasterPassword(secret)
        } finally {
            password.fill('\u0000')
            secret.clear()
        }
    }

    private fun savedRegistration(): BrowserRegistration = BrowserRegistration(
        requireNotNull(preferences.get("family", null)), requireNotNull(preferences.get("extensionId", null)),
    )

    private class NativeTrust(
        private val prefs: Preferences, private val owner: Window, private val connected: () -> Boolean,
    ) : BrowserTrust {
        private fun key(registration: BrowserRegistration): String {
            val bytes = "${registration.family}/${registration.extensionId}".encodeToByteArray()
            return "pin." + Base64.getUrlEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes))
        }

        override fun currentPin(registration: BrowserRegistration): String? = prefs.get(key(registration), null)

        override fun compare(registration: BrowserRegistration, words: String): Boolean {
            val text = DesktopDialogText()
            val browser = text.identifier(registration.family)
            val prompt = text.text("Do the words in $browser match?", "هل تتطابق الكلمات في $browser؟")
            return text.confirm(owner, "$prompt\n${text.identifier(words)}", "PassVault", connected)
        }

        @Synchronized
        override fun confirmPin(registration: BrowserRegistration, previous: String?, authenticated: String): Boolean {
            if (currentPin(registration) != previous || (previous != null && authenticated != previous)) return false
            prefs.put(key(registration), authenticated)
            prefs.flush()
            return true
        }
    }
}
