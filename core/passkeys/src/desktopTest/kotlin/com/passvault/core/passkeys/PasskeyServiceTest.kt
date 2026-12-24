package com.passvault.core.passkeys

import com.passvault.core.crypto.LibsodiumCryptoEngine
import kotlinx.coroutines.test.runTest
import com.passvault.core.domain.provider.ProviderHandle
import com.passvault.core.domain.provider.RevocationGenerationTracker
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class MemoryStore : PasskeyStore {
    val records = mutableListOf<PasskeyRecord>()
    var count = 0L
    override fun byRp(rpId: String) = records.filter { it.rpId == rpId }.map(::copyOf)
    @Synchronized
    override fun insert(record: PasskeyRecord, exclude: List<ByteArray>, checkGeneration: () -> Unit) {
        checkGeneration()
        check(records.filter { it.rpId == record.rpId }.none { exclude.any(it.id::contentEquals) })
        check(records.none { it.id.contentEquals(record.id) })
        check(records.none { it.key.publicKey.encode().contentEquals(record.key.publicKey.encode()) })
        records.add(copyOf(record))
    }

    private fun copyOf(record: PasskeyRecord): PasskeyRecord {
        val copiedKey = when (val priv = record.key.privateKey) {
            is SigningKey.Software -> SigningKey.Software(priv.pkcs8.copyOf())
            is SigningKey.Hardware -> SigningKey.Hardware(priv.handle)
        }
        return PasskeyRecord(
            record.id.copyOf(),
            record.rpId,
            record.user.copyOf(),
            GeneratedKey(CosePublicKey.decode(record.key.publicKey.encode()), copiedKey),
            record.discoverable,
            record.eligible,
            record.backedUp,
        )
    }

    @Synchronized
    override fun reserveHardwareCounter(record: PasskeyRecord): Long {
        count = nextHardwareCounter(count)
        return count
    }
}

class PasskeyServiceTest {
    private val store = MemoryStore()
    private val tracker = RevocationGenerationTracker()
    private val service = PasskeyService(store, tracker)
    private val challenge = "AAAAAAAAAAAAAAAAAAAAAA"
    private val request = Ceremony("example.test", "https://login.example.test", challenge, true, true)
    private val user = byteArrayOf(2, 5, 6)

    @Test
    fun roundTripES256() = roundTrip(Algorithm.ES256)

    @Test
    fun roundTripEd25519() = roundTrip(Algorithm.Ed25519)

    private fun roundTrip(algorithm: Algorithm) {
        val reg = service.register(request, RegistrationOptions(user, listOf(algorithm)), 0)
        assertContentEquals(reg.id, service.candidates(request, emptyList(), 0).single().id)
        val att = DeterministicCbor.decode(reg.attestationObject) as Cbor.Map
        val auth = (att.entries.toMap().getValue(Cbor.Text("authData")) as Cbor.Bytes).value
        assertContentEquals(reg.id, auth.copyOfRange(55, 87))
        val key = CosePublicKey.decode(auth.copyOfRange(87, auth.size))
        for (allow in listOf(emptyList(), listOf(reg.id))) {
            val assertion = service.assert(request, reg.id, allow, 0)
            val hash = MessageDigest.getInstance("SHA-256").digest(assertion.clientDataJSON)
            assertContentEquals(user, assertion.user)
            assertContentEquals(byteArrayOf(5, 0, 0, 0, 0), assertion.authData.copyOfRange(32, 37))
            assertTrue(verifySignature(key, assertion.authData, hash, assertion.signature))
        }
    }

    @Test
    fun restrictCredentialSelection() {
        val opts = RegistrationOptions(user, listOf(Algorithm.ES256), discoverable = false)
        val id = service.register(request, opts, 0).id
        assertFails { service.assert(request, id, emptyList(), 0) }
        assertFails { service.assert(request, id, listOf(byteArrayOf(9)), 0) }
        val excluded = RegistrationOptions(user, opts.algorithms, listOf(id))
        assertFailsWith<IllegalArgumentException> { service.register(request, excluded, 0) }
        assertEquals(1, store.records.size)
        assertContentEquals(id, service.assert(request, id, listOf(id), 0).id)
    }

    @Test
    fun nativeHashIsSignedVerbatim() {
        val hash = ByteArray(32) { it.toByte() }
        val native = Ceremony(request.rpId, "android:apk-key-hash:" + CeremonyValidator.base64.encode(hash),
            challenge, true, true, associatedNativeRp = request.rpId, osClientDataHash = hash)
        val id = service.register(native, RegistrationOptions(user, listOf(Algorithm.Ed25519)), 0).id
        val assertion = service.assert(native, id, emptyList(), 0)
        assertNull(assertion.clientDataJSON)
        assertTrue(verifySignature(store.records.single().key.publicKey, assertion.authData, hash, assertion.signature))
    }

    @Test
    fun hardwareCounterAndBackupPolicy() {
        val fakeBackend = object : SigningBackend by PasskeySigner {
            val software = PasskeySigner.generate(Algorithm.ES256)
            override fun generate(algorithm: Algorithm) = GeneratedKey(software.publicKey, SigningKey.Hardware("slot"))
            override fun sign(algorithm: Algorithm, key: SigningKey, message: ByteArray): ByteArray {
                check(key is SigningKey.Hardware && key.handle == "slot")
                return PasskeySigner.sign(algorithm, software.privateKey, message)
            }
        }
        val hardware = PasskeyService(store, tracker, fakeBackend)
        val id = hardware.register(request, RegistrationOptions(user, listOf(Algorithm.ES256)), 0).id
        assertFalse(PasskeyBackupExportPolicy(true, true, 1).permits(store.records.single()))
        assertEquals(1, hardware.assert(request, id, emptyList(), 0).authData.last().toInt())
        store.count = 0xfffffffeL
        assertEquals(-1, hardware.assert(request, id, emptyList(), 0).authData.last().toInt())
        assertFails { hardware.assert(request, id, emptyList(), 0) }
        assertEquals(0xffffffffL, store.count)
    }

    @Test
    fun backupRequiresOptInVersionAndEncryption() {
        val options = RegistrationOptions(user, listOf(Algorithm.ES256), backupEligible = true)
        val id = service.register(request, options, 0).id
        assertEquals(13, service.assert(request, id, emptyList(), 0).authData[32].toInt())
        val record = store.records.single()
        assertFalse(PasskeyBackupExportPolicy(false, true, 1).permits(record))
        assertFalse(PasskeyBackupExportPolicy(true, false, 1).permits(record))
        assertFalse(PasskeyBackupExportPolicy(true, true, 2).permits(record))
        assertTrue(PasskeyBackupExportPolicy(true, true, 1).permits(record))
    }

    @Test
    fun encryptedBackupRestoresOnlyPortableSoftware() = runTest {
        val original = service.register(request, RegistrationOptions(user, listOf(Algorithm.Ed25519),
            backupEligible = true), 0)
        val backup = PasskeyBackup(LibsodiumCryptoEngine(), PasskeyBackupExportPolicy(true, true, 1))
        val key = PasskeySigner.randomId()
        val record = store.records.single()
        val envelope = requireNotNull(backup.export(record, key))
        val restored = MemoryStore()
        assertFails { backup.restore(envelope, PasskeySigner.randomId(), restored) {} }
        backup.restore(envelope, key, restored) {}
        assertFails { backup.restore(envelope, key, restored) {} }
        val assertion = PasskeyService(restored, tracker).assert(request, original.id, emptyList(), 0)
        assertEquals(29, assertion.authData[32].toInt())
        val hash = MessageDigest.getInstance("SHA-256").digest(assertion.clientDataJSON)
        assertTrue(verifySignature(record.key.publicKey, assertion.authData, hash, assertion.signature))
        val bound = PasskeyRecord(record.id, record.rpId, user,
            GeneratedKey(record.key.publicKey, SigningKey.Hardware("slot")), true, false)
        assertNull(backup.export(bound, key))
    }

    @Test
    fun revocationWhileSigningAbortsRelease() {
        val backend = object : SigningBackend by PasskeySigner {
            override fun sign(algorithm: Algorithm, key: SigningKey, message: ByteArray): ByteArray {
                tracker.revoke()
                return PasskeySigner.sign(algorithm, key, message)
            }
        }
        val revocable = PasskeyService(store, tracker, backend)
        val id = revocable.register(request, RegistrationOptions(user, listOf(Algorithm.Ed25519)), 0).id
        assertFailsWith<IllegalStateException> { revocable.assert(request, id, emptyList(), 0) }
    }

    @Test
    fun storedRecordsRequireCanonicalRegistrableRp() {
        val key = PasskeySigner.generate(Algorithm.ES256)
        for (rp in listOf("EXAMPLE.TEST", "co.uk", "foo.ck", "github.io", "127.0.0.1")) {
            assertFails { PasskeyRecord(ByteArray(32), rp, user, key, true, true) }
        }
    }

    @Test
    fun redactedSecretsAndHandles() {
        assertEquals("SigningKey([redacted])", SigningKey.Software(byteArrayOf(7)).toString())
        assertEquals("SigningKey([redacted])", SigningKey.Hardware("sensitive").toString())
        assertEquals("ProviderHandle([redacted])", ProviderHandle("sensitive").toString())
    }
}
