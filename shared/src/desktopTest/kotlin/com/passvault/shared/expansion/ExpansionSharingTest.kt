package com.passvault.shared.expansion

import com.passvault.core.crypto.LibsodiumCryptoEngine
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.sync.model.DeviceIdentity
import com.passvault.core.sync.sharing.AgreementKey
import com.passvault.core.sync.sharing.FileShareConsumptionStore
import com.passvault.core.sync.sharing.ItemSharing
import kotlinx.coroutines.test.runTest
import okio.ByteString.Companion.toByteString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse

class ExpansionSharingTest {
    @Test
    fun passphraseRecipientExpiryAndDurableReceiptAreAllEnforced() = runTest {
        withExpansionDirectory { directory ->
            val crypto = LibsodiumCryptoEngine()
            val recipient = ExpansionTestAgreement(2)
            val sharing = ItemSharing(crypto, ExpansionTestIdentity()) { ExpansionTestAgreement(3) }
            val fields = mapOf("note" to "sample confidential note")
            val password = SensitiveText.from("test share phrase")
            val wrongPassword = SensitiveText.from("incorrect phrase")
            val protection = PassphraseEnvelope(crypto)
            try {
                val inner = sharing.seal(fields, fields.keys, recipient.publicKey, 100L)
                val sealed = protection.seal(inner, password)
                assertFalse(sealed.contains("sample confidential note"))
                assertFails { protection.open(sealed, wrongPassword) }
                val restored = protection.open(sealed, password)
                val receipts = FileShareConsumptionStore(directory)
                assertFails { sharing.open(restored, ExpansionTestAgreement(4), 10L, { true }, receipts) }
                assertFails { sharing.open(restored, recipient, 100L, { true }, receipts) }
                assertFails { sharing.open(restored, recipient, 10L, { false }, receipts) }
                assertEquals(fields, sharing.open(restored, recipient, 10L, { true }, receipts))
                assertFails {
                    sharing.open(restored, recipient, 10L, { true }, FileShareConsumptionStore(directory))
                }
            } finally {
                password.clear()
                wrongPassword.clear()
            }
        }
    }
}

/** Deterministic identity transcripts only for common tests; production hosts use platform key pairs. */
internal class ExpansionTestIdentity(override val deviceId: String = "owner") : DeviceIdentity {
    private fun hash(id: String) = id.encodeToByteArray().toByteString().sha256()
    override fun fingerprint(deviceId: String): String = hash(deviceId).hex()
    override fun sign(bytes: ByteArray): ByteArray = bytes.toByteString().hmacSha256(hash(deviceId)).toByteArray()
    override fun verify(deviceId: String, bytes: ByteArray, signature: ByteArray): Boolean =
        bytes.toByteString().hmacSha256(hash(deviceId)) == signature.toByteString()
}

internal class ExpansionTestAgreement(id: Byte) : AgreementKey {
    private val bytes = ByteArray(32) { id }
    override val publicKey: ByteArray get() = bytes.copyOf()
    override fun agree(peerPublic: ByteArray) = ByteArray(32) { index ->
        (peerPublic[index].toInt() xor bytes[index].toInt()).toByte()
    }
}
