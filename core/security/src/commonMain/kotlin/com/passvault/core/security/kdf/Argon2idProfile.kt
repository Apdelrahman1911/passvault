package com.passvault.core.security.kdf

import com.passvault.core.crypto.CryptoEngine
import kotlin.time.TimeSource

typealias KdfSettings = com.passvault.core.domain.repository.VaultKdfSettings

enum class Argon2idProfile(val preset: KdfSettings?) {
    INTERACTIVE(KdfSettings(65_536, 3)),
    MODERATE(KdfSettings(131_072, 4)),
    HIGH(KdfSettings(262_144, 6)),
    PARANOID(KdfSettings(262_144, 10)),
    CUSTOM(null),
}

object KdfDowngradeGuard {
    fun validate(old: KdfSettings, new: KdfSettings, confirmed: Boolean = false, reauthenticated: Boolean = false) {
        val reduced = new.memoryKiB < old.memoryKiB || new.iterations < old.iterations
        require(!reduced || (confirmed && reauthenticated)) { "Reducing vault KDF costs requires authorization" }
    }
}

class Argon2idBenchmarkService(private val engine: CryptoEngine) {
    suspend fun benchmark(): Map<Argon2idProfile, Long> {
        val measurements = mutableMapOf<Argon2idProfile, Long>()
        for (profile in Argon2idProfile.entries.filter { it.preset != null }) {
            val settings = requireNotNull(profile.preset)
            val start = TimeSource.Monotonic.markNow()
            engine.deriveKey(ByteArray(32), ByteArray(16), settings.iterations, settings.memoryKiB * 1024)
                .getOrThrow().clear()
            val millis = start.elapsedNow().inWholeMilliseconds
            measurements[profile] = millis
            if (millis > 800) break
        }
        return measurements
    }

    fun recommend(measurements: Map<Argon2idProfile, Long>): Argon2idProfile {
        require(measurements.isNotEmpty() && measurements.all { it.key.preset != null && it.value >= 0 })
        return measurements.filterValues { it in 300..800 }.keys.maxByOrNull { it.ordinal }
            ?: measurements.filterValues { it < 300 }.keys.maxByOrNull { it.ordinal }
            ?: measurements.minBy { it.value }.key
    }
}
