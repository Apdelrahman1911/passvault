package com.passvault.android.widget

import com.passvault.core.domain.model.SessionId
import com.passvault.core.domain.model.VaultSessionState
import com.passvault.core.domain.repository.LockReason
import java.io.File
import java.lang.reflect.Modifier
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PassVaultWidgetPolicyTest {
    @Test
    fun presentationPermitsOnlyTwoFieldlessStates() {
        assertEquals(listOf("LOCKED", "UNLOCKED"), WidgetPresentationPolicy.entries.map { it.name })
        assertTrue(WidgetPresentationPolicy::class.java.declaredFields.all { Modifier.isStatic(it.modifiers) })
    }

    @Test
    fun transitionalStatesAlwaysRenderLocked() {
        val states = listOf(
            VaultSessionState.Uninitialized, VaultSessionState.Unlocking,
            VaultSessionState.Locking(LockReason.Manual), VaultSessionState.Locked(),
        )
        states.forEach { assertEquals(WidgetPresentationPolicy.LOCKED, WidgetPresentationPolicy.fromSession(it)) }
        val unlocked = VaultSessionState.Unlocked(SessionId("sensitive-session-identifier"))
        assertEquals(WidgetPresentationPolicy.UNLOCKED, WidgetPresentationPolicy.fromSession(unlocked))
    }

    @Test
    fun widgetClickActivityRejectsLaunchByExternalApplications() {
        val manifest = listOf(File("src/main/AndroidManifest.xml"), File("app-android/src/main/AndroidManifest.xml"))
            .first { it.isFile }
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(manifest)
        val android = "http://schemas.android.com/apk/res/android"
        val activities = doc.getElementsByTagName("activity")
        val clickTarget = PassVaultQuickWidgetProvider.clickActivity.name
        val activity = (0 until activities.length).map { activities.item(it) as Element }.single {
            val name = it.getAttributeNS(android, "name")
            (if (name.startsWith(".")) "com.passvault.android$name" else name) == clickTarget
        }
        assertEquals("false", activity.getAttributeNS(android, "exported"))
    }

    @Test
    fun genuineNavigationClicksDispatchOnlyForAnUnlockedSession() {
        val session = VaultSessionState.Unlocked(SessionId("session"))
        val paths = mapOf(
            WidgetAction.ACTION_QUICK_SEARCH to "search",
            WidgetAction.ACTION_QUICK_GENERATOR to "generator",
        )
        for ((action, path) in paths) {
            val click = requireNotNull(WidgetAction.parse(action.wireName, action.wireName))
            assertEquals(path, click.navigationPath(session))
            listOf(VaultSessionState.Locked(), VaultSessionState.Locking(LockReason.Manual),
                VaultSessionState.Unlocking, VaultSessionState.Uninitialized).forEach {
                assertNull(click.navigationPath(it))
            }
        }
        assertNull(WidgetAction.ACTION_LOCK_VAULT.navigationPath(session))
    }

    @Test
    fun actionsRequireAnExactMatchingExtra() {
        assertEquals(3, WidgetAction.entries.map { it.wireName }.distinct().size)
        WidgetAction.entries.forEach {
            assertEquals(it, WidgetAction.parse(it.wireName, it.wireName))
            assertNull(WidgetAction.parse(it.wireName, null))
            assertNull(WidgetAction.parse(it.wireName, "item-id"))
        }
        assertNull(WidgetAction.parse("item-id", "item-id"))
    }
}
