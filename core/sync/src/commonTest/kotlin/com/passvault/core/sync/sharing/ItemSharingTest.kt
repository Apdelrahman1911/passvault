package com.passvault.core.sync.sharing

import com.passvault.core.crypto.CryptoEngine
import com.passvault.core.crypto.EncryptedData
import com.passvault.core.crypto.LibsodiumCryptoEngine
import com.passvault.core.sync.model.DeviceIdentity
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith

class ItemSharingTest {
    private class InjectedFailure : Exception()

    private class Fixture : CryptoEngine by LibsodiumCryptoEngine() {
        val secret = ByteArray(32) { 1 }
        val key = ByteArray(32) { 2 }
        val dek = ByteArray(32) { 3 }
        var failGeneration = false
        lateinit var payload: ByteArray

        override suspend fun generateRandom(size: Int) = Result.success(ByteArray(size))
        override suspend fun deriveSubkey(masterKey: ByteArray, context: String, size: Int) = Result.success(key)
        override suspend fun generateMasterKey(): Result<ByteArray> =
            if (failGeneration) Result.failure(InjectedFailure()) else Result.success(dek)

        override suspend fun encrypt(
            plaintext: ByteArray,
            key: ByteArray,
            associatedData: ByteArray?,
        ): Result<EncryptedData> {
            if (plaintext === dek) return Result.success(EncryptedData(ByteArray(32), ByteArray(24), ByteArray(16)))
            payload = plaintext
            throw InjectedFailure()
        }

        val sharing = ItemSharing(this, object : DeviceIdentity {
            override val deviceId = "sender"
            override fun fingerprint(deviceId: String) = "fingerprint"
            override fun sign(bytes: ByteArray): ByteArray = error("unexpected signature")
            override fun verify(deviceId: String, bytes: ByteArray, signature: ByteArray) = false
        }) {
            object : AgreementKey {
                override val publicKey = ByteArray(32)
                override fun agree(peerPublic: ByteArray) = secret
            }
        }
    }

    @Test
    fun masterKeyFailureWipesAgreementAndSharingKeys() = runTest {
        val f = Fixture().apply { failGeneration = true }
        assertFailsWith<InjectedFailure> {
            f.sharing.seal(mapOf("field" to "value"), setOf("field"), ByteArray(32), null)
        }
        assertContentEquals(ByteArray(32), f.secret)
        assertContentEquals(ByteArray(32), f.key)
    }

    @Test
    fun fieldTraversalFailureWipesBothKeys() = runTest {
        val f = Fixture()
        val fields = object : Map<String, String> by mapOf("field" to "value") {
            override val entries: Set<Map.Entry<String, String>> get() = throw InjectedFailure()
        }
        assertFailsWith<InjectedFailure> { f.sharing.seal(fields, setOf("field"), ByteArray(32), null) }
        assertContentEquals(ByteArray(32), f.key)
        assertContentEquals(ByteArray(32), f.dek)
    }

    @Test
    fun encryptionFailureWipesPlaintextAndBothKeys() = runTest {
        val f = Fixture()
        assertFailsWith<InjectedFailure> {
            f.sharing.seal(mapOf("field" to "value"), setOf("field"), ByteArray(32), null)
        }
        assertContentEquals(ByteArray(f.payload.size), f.payload)
        assertContentEquals(ByteArray(32), f.key)
        assertContentEquals(ByteArray(32), f.dek)
    }
}
