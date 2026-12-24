package com.passvault.android.security

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import com.passvault.core.security.ClipboardService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Android clipboard boundary for secrets.
 *
 * A random ownership label is attached to each sensitive clip. Expiry only
 * clears a clip whose label still belongs to this service, so a later clip
 * copied by the user is never overwritten—even when it contains the same
 * text.
 *
 * On Android 10+ (API 29+), reading the clipboard while unfocused returns null.
 * Inaccessible reads are treated as indeterminate rather than replaced: the
 * service retains ownership and any pending clear duty until focus returns or
 * ownership is positively superseded.
 */
class AndroidClipboardService(
    context: Context,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main),
    private val timeSource: TimeSource = TimeSource.Monotonic,
) : ClipboardService {

    private val appContext = context.applicationContext
    private val clipboardManager by lazy {
        appContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    }
    private val coordinator by lazy {
        AndroidClipboardOwnershipCoordinator(
            platform = SystemAndroidClipboardAdapter(clipboardManager),
            scope = scope,
            timeSource = timeSource,
        )
    }

    override suspend fun copySensitive(text: String, timeoutMs: Long) {
        coordinator.copySensitive(text, timeoutMs)
    }

    override suspend fun copy(text: String) {
        coordinator.copy(text)
    }

    override suspend fun clear() {
        coordinator.clear()
    }

    /**
     * Retries any deferred clipboard clear once the application regains window
     * focus (when Android 10+ allows inspecting and clearing the clipboard).
     */
    fun onWindowFocusGained() {
        coordinator.onWindowFocusGained()
    }

    override suspend fun containsSensitive(): Boolean = coordinator.containsSensitive()

    internal enum class ClipboardOwnershipProbe {
        OWNED,
        REPLACED,
        INACCESSIBLE,
    }
}

internal interface AndroidClipboardPlatformAdapter {
    fun registerClipChangedListener(onChanged: () -> Unit)
    fun setSensitiveClip(token: String, text: String)
    fun setPlainClip(text: String)
    fun clearClip()
    fun probePrimaryClipLabel(): String?
}

private class SystemAndroidClipboardAdapter(
    private val clipboardManager: ClipboardManager,
) : AndroidClipboardPlatformAdapter {
    private var registered = false

    override fun registerClipChangedListener(onChanged: () -> Unit) {
        if (registered) return
        runCatching {
            clipboardManager.addPrimaryClipChangedListener(onChanged)
            registered = true
        }
    }

    override fun setSensitiveClip(token: String, text: String) {
        val clipData = ClipData.newPlainText(token, text).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                description.extras = PersistableBundle().apply {
                    putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                }
            }
        }
        clipboardManager.setPrimaryClip(clipData)
    }

    override fun setPlainClip(text: String) {
        clipboardManager.setPrimaryClip(ClipData.newPlainText("PassVault", text))
    }

    override fun clearClip() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            clipboardManager.clearPrimaryClip()
        } else {
            clipboardManager.setPrimaryClip(ClipData.newPlainText("PassVault", ""))
        }
    }

    override fun probePrimaryClipLabel(): String? =
        clipboardManager.primaryClipDescription?.label?.toString()
}

internal class AndroidClipboardOwnershipCoordinator(
    private val platform: AndroidClipboardPlatformAdapter,
    private val scope: CoroutineScope,
    private val timeSource: TimeSource = TimeSource.Monotonic,
    private val tokenFactory: () -> String = { "PassVault:secret:${UUID.randomUUID()}" },
) : ClipboardService {

    private val clipboardMutex = Mutex()
    private var ownedToken: String? = null
    private var expiryMark: TimeMark? = null
    private var expiryTimeoutMs: Long = 0L
    private var pendingClearToken: String? = null
    private var clearJob: Job? = null

    override suspend fun copySensitive(text: String, timeoutMs: Long) {
        clipboardMutex.withLock {
            platform.registerClipChangedListener {
                scope.launch {
                    clipboardMutex.withLock {
                        val expected = ownedToken ?: return@withLock
                        if (probeOwnership(expected) == AndroidClipboardService.ClipboardOwnershipProbe.REPLACED) {
                            retireOwnershipLocked(expected)
                        }
                    }
                }
            }
            val token = tokenFactory()
            val boundedTimeoutMs = timeoutMs.coerceIn(MIN_TIMEOUT_MS, MAX_TIMEOUT_MS)
            platform.setSensitiveClip(token, text)
            cancelClearLocked()
            ownedToken = token
            pendingClearToken = null
            expiryMark = timeSource.markNow()
            expiryTimeoutMs = boundedTimeoutMs
            clearJob = scope.launch {
                delay(boundedTimeoutMs)
                clipboardMutex.withLock { clearIfOwnedLocked(token) }
            }
        }
    }

    override suspend fun copy(text: String) {
        clipboardMutex.withLock {
            platform.setPlainClip(text)
            retireAllOwnershipLocked()
        }
    }

    override suspend fun clear() {
        clipboardMutex.withLock {
            val token = ownedToken ?: pendingClearToken ?: return@withLock
            clearIfOwnedLocked(token)
        }
    }

    fun onWindowFocusGained() {
        scope.launch {
            onWindowFocusGainedNow()
        }
    }

    internal suspend fun onWindowFocusGainedNow() {
        clipboardMutex.withLock {
            val pending = pendingClearToken
            val active = ownedToken
            val isExpired = active != null && isExpiredLocked()
            val targetToken = pending ?: if (isExpired) active else null
            if (targetToken != null) {
                clearIfOwnedLocked(targetToken)
            } else if (active != null &&
                probeOwnership(active) == AndroidClipboardService.ClipboardOwnershipProbe.REPLACED
            ) {
                retireOwnershipLocked(active)
            }
        }
    }

    override suspend fun containsSensitive(): Boolean =
        clipboardMutex.withLock {
            val token = ownedToken ?: return@withLock false
            when (probeOwnership(token)) {
                AndroidClipboardService.ClipboardOwnershipProbe.OWNED -> true
                AndroidClipboardService.ClipboardOwnershipProbe.REPLACED -> {
                    retireOwnershipLocked(token)
                    false
                }
                AndroidClipboardService.ClipboardOwnershipProbe.INACCESSIBLE -> !isExpiredLocked()
            }
        }

    private fun clearIfOwnedLocked(expectedToken: String) {
        when (probeOwnership(expectedToken)) {
            AndroidClipboardService.ClipboardOwnershipProbe.REPLACED -> {
                retireOwnershipLocked(expectedToken)
                return
            }
            AndroidClipboardService.ClipboardOwnershipProbe.INACCESSIBLE -> {
                if (ownedToken == expectedToken || pendingClearToken == expectedToken) {
                    pendingClearToken = expectedToken
                    clearJob = null
                }
                return
            }
            AndroidClipboardService.ClipboardOwnershipProbe.OWNED -> Unit
        }
        try {
            platform.clearClip()
        } catch (_: SecurityException) {
            if (ownedToken == expectedToken || pendingClearToken == expectedToken) {
                pendingClearToken = expectedToken
                clearJob = null
            }
            return
        }
        retireOwnershipLocked(expectedToken)
    }

    private fun probeOwnership(expectedToken: String): AndroidClipboardService.ClipboardOwnershipProbe {
        val label = platform.probePrimaryClipLabel()
            ?: return AndroidClipboardService.ClipboardOwnershipProbe.INACCESSIBLE
        return if (label == expectedToken) {
            AndroidClipboardService.ClipboardOwnershipProbe.OWNED
        } else {
            AndroidClipboardService.ClipboardOwnershipProbe.REPLACED
        }
    }

    private fun isExpiredLocked(): Boolean {
        val mark = expiryMark ?: return false
        return mark.elapsedNow().inWholeMilliseconds >= expiryTimeoutMs
    }

    private fun retireOwnershipLocked(expectedToken: String) {
        if (ownedToken == expectedToken) {
            ownedToken = null
            expiryMark = null
            expiryTimeoutMs = 0L
            cancelClearLocked()
        }
        if (pendingClearToken == expectedToken) {
            pendingClearToken = null
        }
    }

    private fun retireAllOwnershipLocked() {
        cancelClearLocked()
        ownedToken = null
        pendingClearToken = null
        expiryMark = null
        expiryTimeoutMs = 0L
    }

    private fun cancelClearLocked() {
        clearJob?.cancel()
        clearJob = null
    }

    private companion object {
        const val MIN_TIMEOUT_MS = 5_000L
        const val MAX_TIMEOUT_MS = 300_000L
    }
}
