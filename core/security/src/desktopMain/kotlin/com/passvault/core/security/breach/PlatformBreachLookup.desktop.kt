package com.passvault.core.security.breach

import com.passvault.core.domain.repository.BreachLookup
import javax.swing.JFileChooser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

actual fun platformBreachLookup(): BreachLookup? =
    BreachMonitorService(HttpsBreachRangeClient()).lookup(BreachCheckConsent.OPTED_IN)

actual fun platformOfflineBreachPicker(): (suspend () -> BreachLookup?)? = picker@{
    val file = withContext(Dispatchers.Main) {
        val chooser = JFileChooser()
        if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) chooser.selectedFile else null
    } ?: return@picker null
    val index = withContext(Dispatchers.IO) {
        val context = currentCoroutineContext()
        require(file.isFile && file.length() in 1..OfflineBreachIndex.MAX_BUNDLE_BYTES)
        file.bufferedReader(Charsets.US_ASCII).use { reader ->
            OfflineBreachIndex.read(reader) { context.ensureActive() }
        }
    }
    BreachMonitorService { error("Offline scan cannot contact a range server") }
        .lookup(BreachCheckConsent.DISABLED, index)
}
