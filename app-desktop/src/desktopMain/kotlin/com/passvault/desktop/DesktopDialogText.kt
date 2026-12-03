package com.passvault.desktop

import java.awt.ComponentOrientation
import java.awt.Window
import java.util.Locale
import java.util.concurrent.FutureTask
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JPasswordField
import javax.swing.JOptionPane
import javax.swing.SwingUtilities
import javax.swing.Timer

internal class DesktopDialogText(locale: Locale = Locale.getDefault()) {
    val arabic = locale.language == "ar"

    fun text(english: String, arabic: String): String = if (this.arabic) arabic else english

    fun identifier(value: String): String {
        val clean = value.filterNot { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }
        return if (arabic) "\u2066$clean\u2069" else clean
    }

    fun confirm(owner: Window, message: Any, title: String, active: () -> Boolean = { true }): Boolean =
        option(owner, message, title, arrayOf(text("Allow", "سماح"), text("Cancel", "إلغاء")), active) == 0

    fun notice(owner: Window, message: String, title: String) {
        option(owner, message, title, arrayOf(text("OK", "موافق")))
    }

    fun password(owner: Window, prompt: String, title: String, active: () -> Boolean = { true }): CharArray? {
        val field = JPasswordField(24)
        val fields = arrayOf<Any>(label(prompt), label(text("Master password", "كلمة المرور الرئيسية")), field)
        return try {
            if (confirm(owner, fields, title, active)) field.password else null
        } finally {
            field.text = ""
        }
    }

    fun label(message: String): JLabel = JLabel(message).apply { componentOrientation = orientation }

    fun choose(
        owner: Window, prompt: String, title: String, choices: List<String>, active: () -> Boolean = { true },
    ): Int? {
        val input = javax.swing.JComboBox(choices.toTypedArray()).apply { componentOrientation = orientation }
        return if (confirm(owner, arrayOf<Any>(label(prompt), input), title, active)) input.selectedIndex else null
    }

    private val orientation get() =
        if (arabic) ComponentOrientation.RIGHT_TO_LEFT else ComponentOrientation.LEFT_TO_RIGHT

    private fun option(
        owner: Window, message: Any, title: String, options: Array<String>, valid: () -> Boolean = { true },
    ): Int {
        val cancelled = AtomicBoolean()
        val active = AtomicReference<JDialog?>()
        val task = FutureTask {
            val pane = JOptionPane(
                message, JOptionPane.PLAIN_MESSAGE, JOptionPane.DEFAULT_OPTION, null, options, options.last(),
            )
            val dialog = pane.createDialog(owner, title)
            active.set(dialog)
            dialog.applyComponentOrientation(orientation)
            val watcher = Timer(150) { if (!valid()) dialog.dispose() }
            try {
                if (!cancelled.get() && valid()) {
                    watcher.start()
                    dialog.isVisible = true
                }
                if (valid()) options.indexOf(pane.value as? String) else -1
            } finally {
                watcher.stop()
                active.set(null)
                dialog.dispose()
            }
        }
        if (SwingUtilities.isEventDispatchThread()) task.run() else SwingUtilities.invokeLater(task)
        return try {
            task.get()
        } catch (interrupted: InterruptedException) {
            cancelled.set(true)
            SwingUtilities.invokeLater { active.get()?.dispose() }
            Thread.currentThread().interrupt()
            throw interrupted
        }
    }
}
