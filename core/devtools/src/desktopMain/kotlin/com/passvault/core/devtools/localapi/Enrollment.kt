package com.passvault.core.devtools.localapi

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.PublicKey
import java.security.SecureRandom
import java.util.ArrayDeque
import java.util.Base64
import java.util.UUID

internal class Registration(val client: String, val key: PublicKey, val vault: String, val items: List<String>)
private class Challenge(val client: String, val nonce: String, val expires: Long)

/** Access serialized with the broker's session and revocation checks. */
internal class Enrollment(private val broker: String) {
    private val registrations = mutableMapOf<String, Registration>()
    private val challenges = mutableMapOf<String, Challenge>()
    private val requests = ArrayDeque<Long>()

    fun register(profile: Registration) {
        require(profile.client !in registrations)
        registrations[profile.client] = profile
    }

    fun revoke(client: String) {
        registrations.remove(client)
        challenges.entries.removeIf { it.value.client == client }
    }

    fun clear() {
        registrations.clear()
        challenges.clear()
        requests.clear()
    }

    fun challenge(body: String, now: Long): Pair<Int, String> {
        while (requests.isNotEmpty() && requests.first <= now - 60) requests.removeFirst()
        if (requests.size >= 10) return 429 to ""
        requests.addLast(now)
        val client = parseFields(body, setOf("clientId"))?.get("clientId")
        return if (client == null) 400 to "" else issueChallenge(client, now)
    }

    private fun issueChallenge(client: String, now: Long): Pair<Int, String> {
        // Indistinguishable challenges also for unknown clients, bounded by the profile-wide limit.
        challenges.entries.removeIf { it.value.expires <= now }
        val id = UUID.randomUUID().toString()
        val bytes = ByteArray(32).also(SecureRandom()::nextBytes)
        val nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        challenges[id] = Challenge(client, nonce, now + 30)
        return 200 to buildJsonObject { put("challengeId", id); put("nonce", nonce); put("expiresAt", now + 30) }
            .toString()
    }

    @Suppress("ReturnCount") // Reject invalid challenges before session issuance.
    fun session(body: String, now: Long, issue: (Registration) -> String?): Pair<Int, String> {
        val args = parseFields(body, setOf("challengeId", "clientId", "signature")) ?: return 400 to ""
        val id = args.getValue("challengeId")
        val challenge = challenges.remove(id) ?: return 401 to ""
        val client = args.getValue("clientId")
        val registration = registrations[client] ?: return 401 to ""
        if (challenge.client != client || challenge.expires <= now) return 401 to ""
        val content = encodeFields(listOf("pv-session-v1", id, challenge.nonce, client, broker, "pv-api-v1"))
        if (!validSignature(registration.key, content, args.getValue("signature"))) return 401 to ""
        val token = issue(registration) ?: return 429 to ""
        return 200 to buildJsonObject { put("token", token); put("expiresAt", now + 300) }.toString()
    }
}

/** Wire identifiers and Ed25519 proofs are ASCII. Reject duplicates and escaped aliases before deserialization. */
private fun parseFields(body: String, allowed: Set<String>): Map<String, String>? {
    val objectText = body.trim()
    val pair = Regex("""\s*"([A-Za-z]+)"\s*:\s*"([A-Za-z0-9_=-]{1,256})"\s*""")
    if (!objectText.startsWith('{') || !objectText.endsWith('}')) return null
    val entries = objectText.drop(1).dropLast(1).split(',')
    val fields = entries.mapNotNull { entry ->
        pair.matchEntire(entry)?.groupValues?.let { it[1] to it[2] }
    }.toMap()
    return fields.takeIf { fields.size == entries.size && fields.keys == allowed }
}
