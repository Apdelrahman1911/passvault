package com.passvault.core.security.breach

import com.passvault.core.domain.repository.BreachLookup
import javax.swing.JFileChooser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okio.Path.Companion.toOkioPath

actual fun platformBreachLookup(): BreachLookup? =
    BreachMonitorService(HttpsBreachRangeClient()).lookup(BreachCheckConsent.OPTED_IN)

actual fun platformOfflineBreachPicker(): (suspend () -> BreachLookup?)? = picker@{
    val file = withContext(Dispatchers.Main) {
        val chooser = JFileChooser()
        if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) chooser.selectedFile else null
    } ?: return@picker null
    offlineBreachLookup(file.toOkioPath())
}
