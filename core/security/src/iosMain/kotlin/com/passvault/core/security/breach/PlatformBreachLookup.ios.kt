package com.passvault.core.security.breach

import com.passvault.core.domain.repository.BreachLookup

actual fun platformBreachLookup(): BreachLookup? = null

actual fun platformOfflineBreachPicker(): (suspend () -> BreachLookup?)? = null
