package com.passvault.core.security.breach

import com.passvault.core.domain.repository.BreachLookup

// The offline Android app has no Internet permission.
actual fun platformBreachLookup(): BreachLookup? = null

actual fun platformOfflineBreachPicker(): (suspend () -> BreachLookup?)? = null
