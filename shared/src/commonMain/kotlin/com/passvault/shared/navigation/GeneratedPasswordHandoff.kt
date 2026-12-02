package com.passvault.shared.navigation

import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.security.EntrySensitiveStateOwner

/** Main-thread session transfer between the generator and credential creation. */
internal class GeneratedPasswordHandoff : EntrySensitiveStateOwner {
    private var pending: SensitiveText? = null

    fun store(password: String) {
        clearForLock()
        pending = SensitiveText.from(password)
    }

    fun consume(): String? = try {
        pending?.toStringUnsafe()
    } finally {
        clearForLock()
    }

    override fun clearForLock() {
        pending?.clear()
        pending = null
    }
}
