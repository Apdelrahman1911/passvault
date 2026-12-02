package com.passvault.android.security

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource

@OptIn(ExperimentalCoroutinesApi::class)
class AndroidClipboardPolicyTest {

    private class FakeClipboardAdapter : AndroidClipboardPlatformAdapter {
        var accessible = true
        var currentLabel: String? = null
        var currentText: String? = null
        var clearCount = 0
        private var listener: (() -> Unit)? = null

        override fun registerClipChangedListener(onChanged: () -> Unit) {
            listener = onChanged
        }

        override fun setSensitiveClip(token: String, text: String) {
            currentLabel = token
            currentText = text
        }

        override fun setPlainClip(text: String) {
            currentLabel = "PassVault"
            currentText = text
        }

        override fun clearClip() {
            clearCount++
            currentLabel = null
            currentText = null
        }

        override fun probePrimaryClipLabel(): String? = if (accessible) currentLabel else null

        fun replaceExternally(label: String, text: String) {
            currentLabel = label
            currentText = text
            listener?.invoke()
        }
    }

    @Test
    fun defersClearWhileUnfocusedAndClearsMatchingSecretOnceFocusReturns() = runTest {
        val adapter = FakeClipboardAdapter()
        val timeSource = TestTimeSource()
        val scope = TestScope(testScheduler)
        val coordinator = AndroidClipboardOwnershipCoordinator(
            platform = adapter,
            scope = scope,
            timeSource = timeSource,
            tokenFactory = { "PassVault:secret:token-1" },
        )

        coordinator.copySensitive("synthetic-secret-1", timeoutMs = 10_000L)
        assertEquals("synthetic-secret-1", adapter.currentText)

        // Simulate Android 10+ background focus loss where clipboard metadata reads return null.
        adapter.accessible = false
        advanceTimeBy(10_000L)
        timeSource += 10_000.milliseconds
        runCurrent()

        // Secret could not be cleared while unfocused, so ownership must NOT be forgotten.
        assertEquals(0, adapter.clearCount)
        assertEquals("synthetic-secret-1", adapter.currentText)

        // Once PassVault regains focus, the expired matching clip is cleared immediately.
        adapter.accessible = true
        coordinator.onWindowFocusGainedNow()

        assertEquals(1, adapter.clearCount)
        assertNull(adapter.currentText)
        assertFalse(coordinator.containsSensitive())
    }

    @Test
    fun preservesNewerUnrelatedClipboardEntryWhenFocusReturnsAfterBackgroundLock() = runTest {
        val adapter = FakeClipboardAdapter()
        val timeSource = TestTimeSource()
        val scope = TestScope(testScheduler)
        val coordinator = AndroidClipboardOwnershipCoordinator(
            platform = adapter,
            scope = scope,
            timeSource = timeSource,
            tokenFactory = { "PassVault:secret:token-2" },
        )

        coordinator.copySensitive("synthetic-secret-2", timeoutMs = 30_000L)

        // Backgrounded lock attempts clear while clipboard is inaccessible.
        adapter.accessible = false
        coordinator.clear()
        assertEquals(0, adapter.clearCount)

        // Another app replaces the clipboard while PassVault is backgrounded.
        adapter.replaceExternally("other-app", "user-note")

        // When focus returns, PassVault sees the different label and does NOT overwrite it.
        adapter.accessible = true
        coordinator.onWindowFocusGainedNow()

        assertEquals(0, adapter.clearCount)
        assertEquals("user-note", adapter.currentText)
        assertFalse(coordinator.containsSensitive())
    }

    @Test
    fun newerSensitiveCopySupersedesEarlierPendingClearWithItsOwnDeadline() = runTest {
        val adapter = FakeClipboardAdapter()
        val timeSource = TestTimeSource()
        val scope = TestScope(testScheduler)
        var counter = 0
        val coordinator = AndroidClipboardOwnershipCoordinator(
            platform = adapter,
            scope = scope,
            timeSource = timeSource,
            tokenFactory = { "PassVault:secret:token-${++counter}" },
        )

        coordinator.copySensitive("first-secret", timeoutMs = 10_000L)
        adapter.accessible = false
        coordinator.clear()

        adapter.accessible = true
        coordinator.copySensitive("second-secret", timeoutMs = 20_000L)
        coordinator.onWindowFocusGainedNow()

        assertEquals(0, adapter.clearCount)
        assertEquals("second-secret", adapter.currentText)
        assertTrue(coordinator.containsSensitive())
    }
}
