package com.passvault.core.passkeys

import kotlin.io.encoding.Base64

/** Trusted adapters supply the observed origin, association result and request-bound verification signals. */
class Ceremony(
    val rpId: String,
    val origin: String,
    val challenge: String,
    val present: Boolean,
    val verified: Boolean,
    val crossOrigin: Boolean = false,
    val type: String = "public-key",
    val associatedNativeRp: String? = null,
    val osClientDataHash: ByteArray? = null,
)

class ValidatedCeremony(val rpId: String, val clientDataJSON: ByteArray?, val clientDataHash: ByteArray)

internal expect fun isPublicSuffix(domain: String): Boolean
internal expect fun registrableDomain(domain: String): String?

object CeremonyValidator {
    private val label = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
    private val originPattern = Regex("https://([a-z0-9.-]+)(?::([0-9]{1,5}))?", RegexOption.IGNORE_CASE)
    internal val base64 = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)

    fun validate(input: Ceremony, create: Boolean): ValidatedCeremony {
        require(input.type == "public-key")
        require(!input.crossOrigin) { "crossOrigin" }
        require(input.present) { "missingUP" }
        require(input.verified) { "missingUV" }
        decode(input.challenge, 16..1024)
        val rp = canonicalRp(input.rpId)
        val origin = canonicalOrigin(input, rp)
        input.osClientDataHash?.let {
            require(it.size == 32)
            return ValidatedCeremony(rp, null, it.copyOf())
        }
        val type = if (create) "webauthn.create" else "webauthn.get"
        val json = """{"type":"$type","challenge":"${input.challenge}","origin":"$origin","crossOrigin":false}"""
            .encodeToByteArray()
        return ValidatedCeremony(rp, json, PasskeySigner.sha256(json))
    }

    internal fun canonicalRp(raw: String): String = domain(raw).also {
        require(!isPublicSuffix(it)) { "publicSuffix" }
    }

    private fun domain(raw: String): String {
        require(raw.length in 1..253 && raw.all { it.code < 128 })
        val host = raw.lowercase()
        val labels = host.split('.')
        require(labels.all(label::matches))
        require(!labels.last().matches(Regex("(?:[0-9]+|0x[0-9a-f]*)"))) { "ipLiteral" }
        require(labels.size >= 2 && labels.last() !in setOf("localhost", "local", "internal", "invalid", "onion"))
        require(host != "home.arpa" && !host.endsWith(".home.arpa"))
        return host
    }

    fun isValidRpForOrigin(origin: String, rpId: String): Boolean = runCatching {
        val rp = canonicalRp(rpId)
        val match = requireNotNull(originPattern.matchEntire(origin))
        val host = domain(match.groupValues[1])
        val registrable = requireNotNull(registrableDomain(host))
        (host == rp || host.endsWith(".$rp")) &&
            (rp == registrable || rp.endsWith(".$registrable"))
    }.getOrDefault(false)

    private fun canonicalOrigin(input: Ceremony, rp: String): String {
        val native = "android:apk-key-hash:"
        require(input.origin.length <= 512)
        if (input.origin.startsWith(native)) {
            require(input.associatedNativeRp == rp)
            decode(input.origin.removePrefix(native), 32..32)
            return input.origin
        }
        val match = requireNotNull(originPattern.matchEntire(input.origin))
        val host = domain(match.groupValues[1])
        val registrable = requireNotNull(registrableDomain(host)) { "publicSuffix" }
        require(
            (host == rp || host.endsWith(".$rp")) &&
                (rp == registrable || rp.endsWith(".$registrable")),
        ) { "rpMismatch" }
        val port = match.groupValues[2].takeIf(String::isNotEmpty)?.toInt()
        require(port == null || port in 1..65535)
        return if (port == null || port == 443) "https://$host" else "https://$host:$port"
    }

    private fun decode(value: String, sizes: IntRange): ByteArray {
        require(value.length <= (sizes.last * 4 + 2) / 3)
        val bytes = base64.decode(value)
        require(bytes.size in sizes && base64.encode(bytes) == value)
        return bytes
    }
}
