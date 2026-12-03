package com.passvault.core.security.breach

import com.passvault.core.domain.repository.BreachLookup

/** Optional HIBP range lookup. Invoke only after consent to the current scan. */
expect fun platformBreachLookup(): BreachLookup?

/** A picker returns null when the user cancels. An absent picker means the platform lacks this integration. */
expect fun platformOfflineBreachPicker(): (suspend () -> BreachLookup?)?
