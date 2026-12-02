package com.passvault.core.passkeys

import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.SignatureException
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.X509EncodedKeySpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

internal fun verifySignature(key: CosePublicKey, data: ByteArray, hash: ByteArray, signature: ByteArray): Boolean {
    val ec = key.algorithm == Algorithm.ES256
    val publicKey = if (ec) {
        val params = AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }
        val point = ECPoint(BigInteger(1, key.x), BigInteger(1, requireNotNull(key.y)))
        val curve = params.getParameterSpec(ECParameterSpec::class.java)
        KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(point, curve))
    } else {
        val spki = "302a300506032b6570032100".hexToByteArray() + key.x
        KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(spki))
    }
    return Signature.getInstance(if (ec) "SHA256withECDSA" else "Ed25519").run {
        initVerify(publicKey)
        update(data + hash)
        try {
            verify(signature)
        } catch (_: SignatureException) {
            false
        }
    }
}

private fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.content
private fun JsonObject.bytes(key: String) = string(key).hexToByteArray()
private fun JsonObject.obj(key: String) = getValue(key).jsonObject

class PasskeyVectorsTest {
    private val vectors = requireNotNull(javaClass.getResource("/passkeys/vectors.json")).openStream()
        .bufferedReader().use { Json.parseToJsonElement(it.readText()).jsonObject }

    private fun request(assertion: JsonObject): Ceremony {
        val json = Json.parseToJsonElement(assertion.string("clientDataJSON")).jsonObject
        val flags = assertion.bytes("authData")[32].toInt()
        return Ceremony(assertion.string("rpId"), assertion.string("origin"), json.string("challenge"),
            flags and 1 != 0, flags and 4 != 0, json.string("crossOrigin").toBooleanStrict())
    }

    @Test
    fun positiveVectors() {
        for (vector in vectors.getValue("positive").jsonArray.map { it.jsonObject }) {
            val reg = vector.obj("registration")
            val assertion = vector.obj("assertion")
            val key = CosePublicKey.decode(reg.bytes("coseKey"))
            val input = request(assertion)
            val rpHash = MessageDigest.getInstance("SHA-256").digest(input.rpId.encodeToByteArray())
            val registration = AuthenticatorData.registration(rpHash, assertion.bytes("credentialId"), key, false)
            assertEquals(vector.string("algorithm"), key.algorithm.name)
            assertContentEquals(reg.bytes("authData"), registration)
            assertContentEquals(reg.bytes("attestationObject"), AuthenticatorData.attest(registration))
            assertContentEquals(reg.bytes("coseKey"), key.encode())
            val creation = CeremonyValidator.validate(input, true)
            assertEquals(reg.string("clientDataJSON"), creation.clientDataJSON?.decodeToString())
            val auth = AuthenticatorData.assertion(rpHash, 1, false, false)
            assertContentEquals(assertion.bytes("authData"), auth)
            val ceremony = CeremonyValidator.validate(input, false)
            assertEquals(assertion.string("clientDataJSON"), ceremony.clientDataJSON?.decodeToString())
            assertTrue(verifySignature(key, auth, ceremony.clientDataHash, assertion.bytes("signature")))
        }
    }

    @Test
    fun negativeVectors() {
        val keys = vectors.getValue("positive").jsonArray.map { it.jsonObject }.associate {
            it.string("algorithm") to CosePublicKey.decode(it.obj("registration").bytes("coseKey"))
        }
        for (vector in vectors.getValue("negative").jsonArray.map { it.jsonObject }) {
            val assertion = vector.obj("assertion")
            val failure = assertFailsWith<IllegalArgumentException> {
                val ceremony = CeremonyValidator.validate(request(assertion), false)
                require(verifySignature(keys.getValue(assertion.string("algorithm")), assertion.bytes("authData"),
                    ceremony.clientDataHash, assertion.bytes("signature"))) { "invalidSignature" }
            }
            assertEquals(vector.string("expectedError"), failure.message)
        }
    }

    @Test
    fun strictCbor() {
        for (encoded in listOf("1817", "1900ff", "1a0000ffff", "1b00000000ffffffff", "9f01ff",
            "a201000100", "a202000100", "ff", "410000", "82", "5bffffffffffffffff")) {
            assertFailsWith<IllegalArgumentException> { DeterministicCbor.decode(encoded.hexToByteArray()) }
        }
        val encoded = "84a0011bffffffffffffffff3bffffffffffffffff".hexToByteArray()
        assertContentEquals(encoded, DeterministicCbor.encode(DeterministicCbor.decode(encoded)))
    }
}
