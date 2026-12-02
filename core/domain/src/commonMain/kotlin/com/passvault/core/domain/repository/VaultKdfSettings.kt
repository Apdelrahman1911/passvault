package com.passvault.core.domain.repository

import com.passvault.core.domain.model.SensitiveText

data class VaultKdfSettings(val memoryKiB: Int, val iterations: Int, val parallelism: Int = 1) {
    init {
        require(memoryKiB in 65_536..262_144 && memoryKiB % 1024 == 0)
        require(iterations in 3..10)
        require(parallelism == 1) { "Current vault format supports one lane" }
    }
}

interface VaultKdfConfiguration {
    suspend fun configureKdf(
        currentPassword: SensitiveText,
        settings: VaultKdfSettings,
        confirmDowngrade: Boolean = false,
    ): Result<Unit>
}
