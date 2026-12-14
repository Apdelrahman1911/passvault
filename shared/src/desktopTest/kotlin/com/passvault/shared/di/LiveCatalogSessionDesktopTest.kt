package com.passvault.shared.di

import com.passvault.core.crypto.CryptoEngine
import com.passvault.core.crypto.DesktopCryptoEngine
import com.passvault.core.crypto.VaultKeyHierarchy
import com.passvault.core.security.BiometricPromptController
import com.passvault.core.security.NoOpBiometricPromptController
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import org.koin.dsl.module
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LiveCatalogSessionDesktopTest {
    @Test
    fun switchesPersistentRoomSlotsWithIndependentPasswordsAndHealthSnapshots() = runBlocking {
        val home = Files.createTempDirectory("passvault-live-catalog-")
        val previousHome = System.getProperty("user.home")
        System.setProperty("user.home", home.toString())
        val slots = slots()
        try {
            val deleted = slots.verifyCatalogIsolation()
            assertFalse(Files.exists(home.resolve(".passvault/vault-$deleted/vault.db")))
            assertTrue(Files.exists(home.resolve(".passvault/vault.db")))
        } finally {
            val closed = slots.close()
            System.setProperty("user.home", previousHome)
            home.toFile().deleteRecursively()
            closed.getOrThrow()
        }
        Unit
    }

    @Test
    fun rotatesAllMatchingCatalogSlotsAndPreservesDistinctPasswordSlots() = runBlocking {
        val home = Files.createTempDirectory("passvault-cross-slot-rotation-")
        val previousHome = System.getProperty("user.home")
        System.setProperty("user.home", home.toString())
        val slots = slots()
        try {
            val report = slots.verifyCrossSlotCompromiseRotation()
            assertTrue(report.rotatedSlotIds.size == 2)
            assertTrue(report.separatePasswordSlotIds.size == 1)
        } finally {
            val closed = slots.close()
            System.setProperty("user.home", previousHome)
            home.toFile().deleteRecursively()
            closed.getOrThrow()
        }
        Unit
    }

    private fun CoroutineScope.slots(): VaultSlotManager {
        val crypto = DesktopCryptoEngine()
        return VaultSlotManager(
            bootstrap = { createSlotBootstrap(Unit, it) },
            catalogDirectory = { vaultCatalogDirectory(Unit) },
            crypto = crypto,
            scope = this,
            slotModules = { slot ->
                val dependencies = module {
                    single { slot }
                    single<Any> { Unit }
                    single<CryptoEngine> { crypto }
                    single { VaultKeyHierarchy(get()) }
                    single<BiometricPromptController> { NoOpBiometricPromptController }
                }
                listOf(dependencies, AppModule.databaseModule, AppModule.repositoryModule)
            },
            clearSensitiveState = {},
        )
    }
}
