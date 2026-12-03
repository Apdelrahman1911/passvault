package com.passvault.core.domain.repository

import com.passvault.core.domain.model.SensitiveText

/** null means the selected source did not evaluate this password. */
fun interface BreachLookup {
    suspend fun present(password: SensitiveText): Boolean?
}
