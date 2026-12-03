package com.passvault.core.security.breach

import com.passvault.core.domain.repository.BreachLookup

actual fun platformBreachLookup(): BreachLookup? =
    BreachMonitorService(HttpsBreachRangeClient()).lookup(BreachCheckConsent.OPTED_IN)

actual fun platformOfflineBreachPicker(): (suspend () -> BreachLookup?)? = null
