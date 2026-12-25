package com.passvault.desktop.provider

import com.passvault.core.domain.provider.RevocationGenerationTracker
import com.passvault.core.passkeys.Algorithm
import com.passvault.core.passkeys.Cbor
import com.passvault.core.passkeys.CosePublicKey
import com.passvault.core.passkeys.DeterministicCbor
import com.passvault.core.passkeys.Ceremony
import com.passvault.core.passkeys.CeremonyValidator
import com.passvault.core.passkeys.PasskeyRecord
import com.passvault.core.passkeys.PasskeyService
import com.passvault.core.passkeys.PasskeyStore
import com.passvault.core.passkeys.Registration
import com.passvault.core.passkeys.RegistrationOptions
import com.passvault.core.passkeys.SigningKey
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.net.URI
import java.util.Base64
import java.util.HexFormat

internal class DesktopPasskeys(
    private val store: () -> PasskeyStore,
    private val generations: RevocationGenerationTracker,
) {
    fun list(origin: String, rp: String, label: (Int) -> String): JsonObject {
        require(CeremonyValidator.isValidRpForOrigin(origin, rp))
        val generation = generations.generation
        val probe = Ceremony(rp, origin, encode(ByteArray(16)), present = true, verified = true)
        CeremonyValidator.validate(probe, create = false)
        return withStore { vault ->
            val items = vault.byRp(rp).take(50).mapIndexed { index, _ ->
                buildJsonObject { put("name", label(index + 1)) }
            }
            generations.requireCurrent(generation)
            buildJsonObject { put("items", JsonArray(items)) }
        }
    }

    fun parse(request: JsonObject, origin: String, create: Boolean): DesktopPasskeyRequest {
        val details = request.requiredString("requestDetailsJson")
        require(details.length in 1..60_000)
        NativeEnvelope.validateKeys(details, maxDepth = 8)
        val options = Json.parseToJsonElement(details).jsonObject
        val host = URI(origin).host
        val rp = request.requiredString("rpId")
        val optionRp = if (create) {
            options["rp"]?.takeUnless { it is JsonNull }?.jsonObject?.get("id")
        } else {
            options["rpId"]
        }
        val optionRpValue = optionRp?.takeUnless { it is JsonNull }?.jsonPrimitive?.content
        require(rp == (optionRpValue ?: host))
        val id = request.getValue("requestId").jsonPrimitive
        val requestId = requireNotNull(id.longOrNull)
        require(!id.isString && requestId in 0..9_007_199_254_740_991)
        val ceremony = Ceremony(rp, origin, options.requiredString("challenge"), present = true, verified = true)
        CeremonyValidator.validate(ceremony, create)
        return DesktopPasskeyRequest(requestId, ceremony, options, create, generations.generation)
    }

    fun perform(
        request: DesktopPasskeyRequest, select: (List<String>) -> Int?, label: (Int) -> String,
    ): JsonObject = withStore { vault ->
        val service = PasskeyService(vault, generations)
        val response = if (request.create) register(service, request) else assertion(service, request, select, label)
        generations.requireCurrent(request.generation)
        buildJsonObject {
            put("requestId", request.id)
            put("responseJson", response.toString())
        }
    }

    private fun register(service: PasskeyService, request: DesktopPasskeyRequest): JsonObject {
        val options = request.options
        val user = decode(options.getValue("user").jsonObject.requiredString("id"), 1..64)
        val algorithms = (options.getValue("pubKeyCredParams") as JsonArray).also { require(it.size in 1..64) }
        val supported = algorithms.mapNotNull {
            val parameter = it.jsonObject
            require(parameter.requiredString("type") == "public-key")
            val id = parameter.getValue("alg").jsonPrimitive
            Algorithm.entries.firstOrNull { algorithm -> !id.isString && id.longOrNull == algorithm.coseId.toLong() }
        }
        val selection = options["authenticatorSelection"]?.takeUnless { it is JsonNull }?.jsonObject
        val attachment = selection?.get("authenticatorAttachment")
            ?.takeUnless { it is JsonNull }?.jsonPrimitive?.content
        require(attachment == null || attachment == "platform")
        val resident = selection?.get("residentKey")
            ?.takeUnless { it is JsonNull }?.jsonPrimitive?.content
        val discoverable = resident != "discouraged"
        val registered = try {
            service.register(
                request.ceremony,
                RegistrationOptions(user, supported, descriptors(options, "excludeCredentials"), discoverable),
                request.generation,
            )
        } finally {
            user.fill(0)
        }
        return publicResponse(registered.id, registrationResponse(registered))
    }

    private fun registrationResponse(registered: Registration): JsonObject {
        val attestation = DeterministicCbor.decode(registered.attestationObject) as Cbor.Map
        val authDataKey = "authData"
        val authData = (attestation.entries.toMap().getValue(Cbor.Text(authDataKey)) as Cbor.Bytes).value
        // RP hash, flags, counter, AAGUID, and the two-byte credential length precede the ID.
        val key = CosePublicKey.decode(authData.copyOfRange(55 + registered.id.size, authData.size))
        return buildJsonObject {
            put("clientDataJSON", encode(requireNotNull(registered.clientDataJSON)))
            put("attestationObject", encode(registered.attestationObject))
            put("authenticatorData", encode(authData))
            put("publicKey", encode(key.subjectPublicKeyInfo()))
            put("publicKeyAlgorithm", key.algorithm.coseId)
            put("transports", JsonArray(listOf(JsonPrimitive("internal"))))
        }
    }

    private fun CosePublicKey.subjectPublicKeyInfo(): ByteArray = when (algorithm) {
        Algorithm.ES256 -> ecPublicKeyPrefix + x + requireNotNull(y)
        Algorithm.Ed25519 -> edPublicKeyPrefix + x
    }

    private fun assertion(
        service: PasskeyService, request: DesktopPasskeyRequest, select: (List<String>) -> Int?,
        label: (Int) -> String,
    ): JsonObject {
        val allow = descriptors(request.options, "allowCredentials")
        val choices = service.candidates(request.ceremony, allow, request.generation)
        try {
            require(choices.isNotEmpty())
            val index = if (choices.size == 1) 0 else requireNotNull(select(choices.indices.map { label(it + 1) }))
            val signed = service.assert(request.ceremony, choices[index].id, allow, request.generation)
            return try {
                publicResponse(signed.id, buildJsonObject {
                    put("clientDataJSON", encode(requireNotNull(signed.clientDataJSON)))
                    put("authenticatorData", encode(signed.authData))
                    put("signature", encode(signed.signature))
                    put("userHandle", encode(signed.user))
                })
            } finally {
                signed.user.fill(0)
            }
        } finally {
            choices.forEach { it.user.fill(0) }
        }
    }

    private fun descriptors(options: JsonObject, name: String): List<ByteArray> {
        val raw = options[name]
        if (raw == null || raw is JsonNull) return emptyList()
        val entries = raw as? JsonArray ?: throw IllegalArgumentException("Invalid $name")
        require(entries.size <= 128)
        return entries.map {
            val entry = it.jsonObject
            require(entry.requiredString("type") == "public-key")
            decode(entry.requiredString("id"), 1..1023)
        }
    }

    private fun publicResponse(id: ByteArray, response: JsonObject) = buildJsonObject {
        put("id", encode(id))
        put("rawId", encode(id))
        put("type", "public-key")
        put("authenticatorAttachment", "platform")
        put("response", response)
        put("clientExtensionResults", emptyJson)
    }

    private fun <T> withStore(block: (PasskeyStore) -> T): T {
        val backing = store()
        val records = mutableListOf<PasskeyRecord>()
        val tracked = object : PasskeyStore by backing {
            override fun byRp(rpId: String) = backing.byRp(rpId).also(records::addAll)

            override fun insert(record: PasskeyRecord, exclude: List<ByteArray>, checkGeneration: () -> Unit) {
                records.add(record)
                backing.insert(record, exclude, checkGeneration)
            }
        }
        return try {
            block(tracked)
        } finally {
            records.forEach {
                it.user.fill(0)
                (it.key.privateKey as? SigningKey.Software)?.pkcs8?.fill(0)
            }
        }
    }

    private companion object {
        val emptyJson = JsonObject(emptyMap())
        val ecPublicKeyPrefix: ByteArray =
            HexFormat.of().parseHex("3059301306072a8648ce3d020106082a8648ce3d03010703420004")
        val edPublicKeyPrefix: ByteArray = HexFormat.of().parseHex("302a300506032b6570032100")

        fun encode(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

        fun decode(value: String, sizes: IntRange): ByteArray {
            require(value.length <= (sizes.last * 4 + 2) / 3)
            return Base64.getUrlDecoder().decode(value).also { require(it.size in sizes && encode(it) == value) }
        }
    }
}

internal class DesktopPasskeyRequest(
    val id: Long, val ceremony: Ceremony, val options: JsonObject, val create: Boolean, val generation: Long,
)

internal fun JsonObject.requiredString(key: String): String =
    getValue(key).jsonPrimitive.also { require(it.isString) }.content
