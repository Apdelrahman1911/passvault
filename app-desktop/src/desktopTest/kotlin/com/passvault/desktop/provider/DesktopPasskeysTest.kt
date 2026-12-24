package com.passvault.desktop.provider

import com.passvault.core.crypto.DesktopCryptoEngine
import com.passvault.core.domain.provider.RevocationGenerationTracker
import com.passvault.core.passkeys.EncryptedPasskeyRow
import com.passvault.core.passkeys.EncryptedVaultPasskeyStore
import com.passvault.core.passkeys.PasskeyVaultRows
import com.passvault.core.passkeys.PasskeyVaultStorage
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DesktopPasskeysTest {
    @Test
    fun `a registered encrypted passkey signs only a live matching ceremony`() {
        val generations = RevocationGenerationTracker()
        val store = MemoryRows()
        val passkeys = DesktopPasskeys({ EncryptedVaultPasskeyStore(store, DesktopCryptoEngine()) }, generations)
        val registration = passkeys.parse(request(1, """{"challenge":"AAAAAAAAAAAAAAAAAAAAAA",
            "rp":{"id":"example.com"},"user":{"id":"AQ"},"pubKeyCredParams":[{"type":"public-key","alg":-7}]}"""),
            origin, create = true)
        val created = response(passkeys.perform(registration, { error("Unexpected selector") }, Int::toString))
        val publicKey = KeyFactory.getInstance("EC").generatePublic(
            X509EncodedKeySpec(created.getValue("response").jsonObject.decode("publicKey")),
        )
        assertEquals(1, passkeys.list(origin, "example.com", Int::toString).getValue("items").jsonArray.size)
        assertEquals(
            1,
            passkeys.list("https://login.example.com", "example.com", Int::toString).getValue("items").jsonArray.size,
        )
        assertFailsWith<IllegalArgumentException> {
            passkeys.list("https://elsewhere.com", "example.com", Int::toString)
        }
        assertFailsWith<IllegalArgumentException> {
            passkeys.list("https://attacker.s3.amazonaws.com", "amazonaws.com", Int::toString)
        }

        val details = """{"rpId":"example.com","challenge":"AQAAAAAAAAAAAAAAAAAAAA"}"""
        val assertion = passkeys.parse(request(2, details), origin, create = false)
        val signed = response(passkeys.perform(assertion, { null }, Int::toString)).getValue("response").jsonObject
        val valid = Signature.getInstance("SHA256withECDSA").run {
            initVerify(publicKey)
            update(signed.decode("authenticatorData"))
            update(MessageDigest.getInstance("SHA-256").digest(signed.decode("clientDataJSON")))
            verify(signed.decode("signature"))
        }
        assertTrue(valid)
        generations.revoke()
        assertFailsWith<IllegalStateException> { passkeys.perform(assertion, { null }, Int::toString) }
    }

    private class MemoryRows : PasskeyVaultStorage, PasskeyVaultRows {
        private val encrypted = mutableListOf<EncryptedPasskeyRow>()

        override fun <T> transaction(block: suspend (ByteArray, PasskeyVaultRows) -> T): T = runBlocking {
            val key = ByteArray(32) { 4 }
            try {
                block(key, this@MemoryRows)
            } finally {
                key.fill(0)
            }
        }

        override suspend fun all() = encrypted.toList()
        override suspend fun find(id: ByteArray) = encrypted.singleOrNull { it.id.contentEquals(id) }
        override suspend fun insert(row: EncryptedPasskeyRow) { encrypted.add(row) }
        override suspend fun replace(row: EncryptedPasskeyRow) = error("Software keys have no counter")
    }

    private companion object {
        const val origin = "https://example.com"

        fun request(id: Int, details: String) = buildJsonObject {
            put("requestId", id)
            put("rpId", "example.com")
            put("requestDetailsJson", details)
        }

        fun response(value: JsonObject) =
            Json.parseToJsonElement(value.getValue("responseJson").jsonPrimitive.content).jsonObject

        fun JsonObject.decode(key: String): ByteArray =
            Base64.getUrlDecoder().decode(getValue(key).jsonPrimitive.content)
    }
}
