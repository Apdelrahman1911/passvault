package com.passvault.core.crypto

import com.ionspin.kotlin.crypto.LibsodiumInitializer
import kotlin.concurrent.Volatile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Shares native initialization across engine instances and direct sodium bindings. */
object SodiumRuntime {
    private val mutex = Mutex()
    @Volatile
    private var outcome: Result<Unit>? = null

    suspend fun ensureInitialized() {
        outcome?.let { return it.getOrThrow() }
        withContext(Dispatchers.Default) {
            mutex.withLock {
                val result = outcome ?: withContext(NonCancellable) {
                    runCatching {
                        LibsodiumInitializer.initialize()
                        Unit
                    }.also { if (it.isSuccess) outcome = it }
                }
                result.getOrThrow()
            }
        }
    }
}
