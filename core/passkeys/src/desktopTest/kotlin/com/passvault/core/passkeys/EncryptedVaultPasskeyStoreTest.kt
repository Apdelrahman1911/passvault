package com.passvault.core.passkeys

import com.passvault.core.crypto.LibsodiumCryptoEngine
import com.passvault.core.domain.provider.RevocationGenerationTracker
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EncryptedVaultPasskeyStoreTest {
    private val disk = Storage()
    private val crypto = LibsodiumCryptoEngine()
    private fun reopen() = EncryptedVaultPasskeyStore(disk, crypto)
    private val tracker = RevocationGenerationTracker()
    private val rp = "example.test"
    private val request = Ceremony(rp, "https://example.test", "AAAAAAAAAAAAAAAAAAAAAA", true, true)
    private val user = "private user handle".encodeToByteArray()

    @Test
    fun encryptedRecordsSurviveReopenAndObeySelection() {
        val service = PasskeyService(reopen(), tracker)
        val algorithms = listOf(Algorithm.ES256)
        val resident = service.register(request, RegistrationOptions(user, algorithms), 0)
        val hidden = service.register(request, RegistrationOptions(user, algorithms, discoverable = false), 0)
        val restored = PasskeyService(reopen(), tracker)
        assertContentEquals(resident.id, restored.candidates(request, emptyList(), 0).single().id)
        assertContentEquals(hidden.id, restored.assert(request, hidden.id, listOf(hidden.id), 0).id)
        assertTrue(reopen().byRp("other.test").isEmpty())
        assertTrue(restored.candidates(request, listOf(ByteArray(32)), 0).isEmpty())
        for (record in reopen().byRp(rp)) {
            val cipher = disk.saved.single { it.id.contentEquals(record.id) }.ciphertext.toList()
            val privateKey = (record.key.privateKey as SigningKey.Software).pkcs8
            assertFalse(cipher.windowed(user.size).contains(user.toList()))
            assertFalse(cipher.windowed(privateKey.size).contains(privateKey.toList()))
        }
    }

    @Test
    fun lockTamperingAndWrongVaultFailClosed() {
        val store = reopen()
        val saved = record()
        disk.locked = true
        assertFails { store.byRp(rp) }
        assertFails { store.insert(saved, emptyList()) {} }
        disk.locked = false
        store.insert(saved, emptyList()) {}
        disk.locked = true
        val error = assertFails { store.reserveHardwareCounter(saved) }
        assertFalse(error.toString().contains(user.decodeToString()))
        assertNull(error.cause)
        disk.locked = false
        val vek = disk.vek
        disk.vek = PasskeySigner.randomId()
        assertFails { store.byRp(rp) }
        disk.vek = vek
        val row = disk.saved.single()
        row.id[0] = row.id[0].inc()
        assertFails { store.byRp(rp) }
    }

    @Test
    fun hardwareCounterPersistsAndBackupExcludesDeviceKey() = runTest {
        val record = record()
        reopen().insert(record, emptyList()) {}
        assertEquals(1L, reopen().reserveHardwareCounter(record))
        val restored = reopen().byRp(rp).single()
        assertEquals(2L, reopen().reserveHardwareCounter(restored))
        val backup = PasskeyBackup(crypto, PasskeyBackupExportPolicy(true, true, 1))
        assertNull(backup.export(restored, PasskeySigner.randomId()))
        val options = RegistrationOptions(user, listOf(Algorithm.ES256), backupEligible = true)
        val portable = PasskeyService(reopen(), tracker).register(request, options, 0)
        val permitted = reopen().portableBackupRows(PasskeyBackupExportPolicy(true, true, 1)).single()
        assertContentEquals(portable.id, permitted.id)
        assertTrue(reopen().portableBackupRows(PasskeyBackupExportPolicy(false, true, 1)).isEmpty())
    }

    @Test
    fun insertChecksUniquenessExclusionAndRevocationAtomically() {
        val saved = record()
        val store = reopen()
        store.insert(saved, emptyList()) {}
        assertFails { store.insert(record(id = saved.id), emptyList()) {} }
        assertFails { store.insert(record(key = saved.key), emptyList()) {} }
        assertFails { store.insert(record(), listOf(saved.id)) {} }
        var checks = 0
        assertFails { store.insert(record(), emptyList()) { check(++checks == 1) } }
        assertEquals(1, disk.saved.size)
    }

    private fun record(
        id: ByteArray = PasskeySigner.randomId(),
        key: GeneratedKey = GeneratedKey(
            PasskeySigner.generate(Algorithm.ES256).publicKey,
            SigningKey.Hardware("slot"),
        ),
    ) = PasskeyRecord(id, rp, user, key, true, false)

    private class Storage : PasskeyVaultStorage {
        var saved = listOf<EncryptedPasskeyRow>()
        var locked = false
        var vek = PasskeySigner.randomId()

        @Synchronized
        override fun <T> transaction(block: suspend (ByteArray, PasskeyVaultRows) -> T): T {
            check(!locked) { "private user handle" }
            val pending = saved.toMutableList()
            val rows = object : PasskeyVaultRows {
                override suspend fun all() = pending.toList()
                override suspend fun find(id: ByteArray) = pending.singleOrNull { it.id.contentEquals(id) }
                override suspend fun insert(row: EncryptedPasskeyRow) {
                    check(find(row.id) == null)
                    pending.add(row)
                }
                override suspend fun replace(row: EncryptedPasskeyRow) {
                    pending[pending.indexOfFirst { it.id.contentEquals(row.id) }] = row
                }
            }
            return runBlocking { block(vek, rows) }.also { saved = pending }
        }
    }
}
