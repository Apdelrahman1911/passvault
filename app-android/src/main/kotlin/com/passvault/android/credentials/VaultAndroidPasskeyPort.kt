package com.passvault.android.credentials

import com.passvault.core.domain.provider.RevocationGenerationTracker
import com.passvault.core.passkeys.Algorithm
import com.passvault.core.passkeys.Ceremony
import com.passvault.core.passkeys.CeremonyValidator
import com.passvault.core.passkeys.PasskeyService
import com.passvault.core.passkeys.RegistrationOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/** Adapter contract for the vault-scoped passkey engine. The hash is already SHA-256, not clientDataJSON. */
internal interface AndroidPasskeyPort {
    suspend fun transact(
        request: AndroidPasskeyRequest,
        verified: Ceremony,
        session: String,
        generation: Long,
        choose: suspend (List<ByteArray>) -> Int?,
    ): String?
}

/** Resolve the Koin factory per ceremony. Its encrypted store is scoped to the current vault session. */
internal class VaultAndroidPasskeyPort(
    private val currentSession: suspend () -> String?,
    private val generations: RevocationGenerationTracker,
    private val service: () -> PasskeyService,
) : AndroidPasskeyPort {
    override suspend fun transact(
        request: AndroidPasskeyRequest,
        verified: Ceremony,
        session: String,
        generation: Long,
        choose: suspend (List<ByteArray>) -> Int?,
    ): String? {
        val engine = withContext(Dispatchers.IO) {
            requireCurrent(session, generation)
            service().also { requireCurrent(session, generation) }
        }
        return if (request.registration != null) {
            registerPasskey(engine, request.registration, verified, session, generation)
        } else {
            assertPasskey(engine, request.allow, verified, session, generation, choose)
        }
    }

    private suspend fun registerPasskey(
        engine: PasskeyService,
        registration: RegistrationOptions,
        verified: Ceremony,
        session: String,
        generation: Long,
    ): String = withContext(Dispatchers.IO) {
        requireCurrent(session, generation)
        val result = engine.register(verified, registration, generation)
        requireCurrent(session, generation)
        response(result.id, result.clientDataJSON) {
            put("attestationObject", encode(result.attestationObject))
        }
    }

    private suspend fun assertPasskey(
        engine: PasskeyService,
        allow: List<ByteArray>,
        verified: Ceremony,
        session: String,
        generation: Long,
        choose: suspend (List<ByteArray>) -> Int?,
    ): String? {
        val matches = withContext(Dispatchers.IO) {
            requireCurrent(session, generation)
            engine.candidates(verified, allow, generation)
        }
        return try {
            val index = when (matches.size) {
                0 -> null
                1 -> 0
                else -> choose(matches.map { it.user })
            } ?: return null
            withContext(Dispatchers.IO) {
                requireCurrent(session, generation)
                val result = engine.assert(verified, matches[index].id, allow, generation)
                try {
                    requireCurrent(session, generation)
                    response(result.id, result.clientDataJSON) {
                        put("authenticatorData", encode(result.authData))
                        put("signature", encode(result.signature))
                        put("userHandle", encode(result.user))
                    }
                } finally {
                    result.user.fill(0)
                }
            }
        } finally {
            matches.forEach { it.user.fill(0) }
        }
    }

    private suspend fun requireCurrent(session: String, generation: Long) {
        check(session.isNotEmpty() && session == currentSession())
        generations.requireCurrent(generation)
    }
}

internal class AndroidPasskeyRequest private constructor(
    val rp: String,
    val challenge: String,
    val registration: RegistrationOptions?,
    val allow: List<ByteArray>,
) {
    fun ceremony(origin: String, hash: ByteArray?, associatedRp: String?) = Ceremony(
        rpId = rp, origin = origin, challenge = challenge, present = true, verified = true,
        associatedNativeRp = associatedRp, osClientDataHash = hash,
    )

    companion object {
        fun parse(raw: String, creating: Boolean): AndroidPasskeyRequest {
            require(raw.length in 1..65536)
            val json = Json.parseToJsonElement(raw).jsonObject
            require(json["crossOrigin"] == null || json["crossOrigin"] == JsonPrimitive(false))
            val rp = if (creating) json.getValue("rp").jsonObject.string("id") else json.string("rpId")
            require(rp.length in 1..253 && rp.matches(Regex("[a-z0-9.-]+")))
            val challenge = json.string("challenge")
            return if (creating) AndroidPasskeyRequest(rp, challenge, registration(json), emptyList())
                else AndroidPasskeyRequest(rp, challenge, null, json.credentialIds("allowCredentials"))
        }

        private fun registration(json: JsonObject): RegistrationOptions {
            val params = json.getValue("pubKeyCredParams").jsonArray
            require(params.size in 1..64)
            val rawSelection = json["authenticatorSelection"]
            require(rawSelection == null || rawSelection is JsonNull || rawSelection is JsonObject)
            val selection = rawSelection as? JsonObject
            val attachment = selection?.get("authenticatorAttachment")?.takeUnless { it is JsonNull }
            require(attachment in setOf(null, JsonPrimitive("platform")))
            val residentKey = selection?.get("residentKey")?.takeUnless { it is JsonNull }
            require(residentKey in setOf(
                null, JsonPrimitive("required"), JsonPrimitive("preferred"), JsonPrimitive("discouraged"),
            ))
            val requireResidentKey = selection?.get("requireResidentKey")?.takeUnless { it is JsonNull }
            return RegistrationOptions(
                user = decode(json.getValue("user").jsonObject.string("id"), 1..64),
                algorithms = params.mapNotNull { entry ->
                    val param = entry.jsonObject
                    require(param.string("type") == "public-key")
                    val algorithm = param.getValue("alg").jsonPrimitive
                    require(!algorithm.isString)
                    Algorithm.entries.find { it.coseId == algorithm.int }
                },
                exclude = json.credentialIds("excludeCredentials"),
                discoverable = when (residentKey?.jsonPrimitive?.content) {
                    "required", "preferred" -> true
                    "discouraged" -> false
                    else -> requireResidentKey != JsonPrimitive(false)
                },
            )
        }

        private fun JsonObject.credentialIds(key: String): List<ByteArray> {
            val raw = get(key)
            if (raw == null || raw is JsonNull) return emptyList()
            val ids = requireNotNull(raw as? JsonArray)
            require(ids.size <= 128)
            return ids.map {
                val descriptor = it.jsonObject
                require(descriptor.string("type") == "public-key")
                decode(descriptor.string("id"), 1..1023)
            }
        }

        private fun JsonObject.string(key: String): String = getValue(key).jsonPrimitive.let {
            require(it.isString)
            it.content
        }
    }
}

@OptIn(ExperimentalEncodingApi::class)
private val urlBase64 = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)

@OptIn(ExperimentalEncodingApi::class)
internal fun encode(value: ByteArray): String = urlBase64.encode(value)

@OptIn(ExperimentalEncodingApi::class)
private fun decode(value: String, sizes: IntRange): ByteArray {
    require(value.length <= (sizes.last * 4 + 2) / 3)
    return urlBase64.decode(value).also { require(it.size in sizes && encode(it) == value) }
}

private fun response(
    id: ByteArray,
    clientData: ByteArray?,
    fields: JsonObjectBuilder.() -> Unit,
): String = buildJsonObject {
    put("id", encode(id))
    put("rawId", encode(id))
    put("type", "public-key")
    put("authenticatorAttachment", "platform")
    put("clientExtensionResults", buildJsonObject {})
    put("response", buildJsonObject {
        // A trusted browser supplies a precomputed hash and owns the corresponding clientDataJSON.
        put("clientDataJSON", clientData?.let(::encode).orEmpty())
        fields()
    })
}.toString()

/** The platform caller verifier already canonicalizes the origin and checks the browser pin. */
internal fun browserRpMatches(verifiedOrigin: String, rp: String): Boolean =
    CeremonyValidator.isValidRpForOrigin(verifiedOrigin, rp)
