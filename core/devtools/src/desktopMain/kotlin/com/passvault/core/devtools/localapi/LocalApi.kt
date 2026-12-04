package com.passvault.core.devtools.localapi

import com.passvault.core.devtools.AuditEvent
import com.passvault.core.devtools.AuditTrail
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.InputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.SignatureException
import java.time.Clock
import java.util.Base64
import java.util.HexFormat
import javax.net.ssl.SSLContext

private fun digest(bytes: ByteArray) = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

internal class TokenDigest(token: String) {
    private val bytes = MessageDigest.getInstance("SHA-256").digest(token.toByteArray())

    override fun hashCode() = bytes.contentHashCode()
    override fun equals(other: Any?) = other is TokenDigest && MessageDigest.isEqual(bytes, other.bytes)
}

class ApiProof(val broker: String, val client: String, private val token: String) {
    fun message(method: String, path: String, nonce: String, timestamp: String, body: ByteArray): ByteArray {
        val fields = listOf(
            "pv-api-v1", broker, client, digest(token.toByteArray()), method, path, nonce, timestamp, digest(body),
        )
        return encodeFields(fields)
    }
}

internal fun encodeFields(fields: List<String>): ByteArray {
    val bytes = ByteArrayOutputStream()
    DataOutputStream(bytes).use { out ->
        fields.forEach {
            val encoded = it.toByteArray()
            out.writeInt(encoded.size)
            out.write(encoded)
        }
    }
    return bytes.toByteArray()
}

internal class Session(
    val client: String, val key: PublicKey, val vault: String, val items: List<String>, val expires: Long,
)

class LocalApi(
    private val broker: String,
    private val enabled: Boolean = false,
    private val clock: Clock = Clock.systemUTC(),
    val audit: AuditTrail = AuditTrail(),
) : AutoCloseable {
    private val operations = ApiOperations(clock, audit)
    private val enrollment = Enrollment(broker)
    private val sessions = mutableMapOf<TokenDigest, Session>()
    private val nonces = mutableMapOf<Pair<String, String>, Long>()
    private val rates = mutableMapOf<String, Bucket>()
    private var server: LoopbackHttpsServer? = null
    private var locked = false

    @Synchronized
    fun start(host: String, tls: SSLContext): InetSocketAddress {
        require(host in setOf("127.0.0.1", "::1"))
        check(enabled && !locked && server == null)
        val listener = LoopbackHttpsServer(host, tls, ::handle)
        listener.start()
        server = listener
        return listener.address
    }

    @Synchronized
    fun register(client: String, key: PublicKey, vault: String, items: List<String>) {
        check(enabled && !locked)
        require(key is java.security.interfaces.EdECPublicKey && key.params.name == "Ed25519")
        require((items + listOf(client, vault)).all { it.matches(Regex("[A-Za-z0-9_-]{1,128}")) } && items.size <= 20)
        enrollment.register(Registration(client, key, vault, items.toList()))
        audit.record(AuditEvent.API, true)
    }

    @Synchronized
    fun registerOperation(operation: BrokerOperation) {
        check(enabled && !locked)
        operations.enroll(operation)
        audit.record(AuditEvent.API, true)
    }

    @Synchronized
    fun registerOperation(operation: ApprovedOperation) {
        check(enabled && !locked)
        operations.enroll(operation)
        audit.record(AuditEvent.API, true)
    }

    /** Called only by the trusted broker after local enrollment. Scope is one vault and exact opaque item IDs. */
    @Synchronized
    private fun issue(client: String, key: PublicKey, vault: String, items: List<String>): String {
        check(enabled && !locked && server != null)
        require((items + listOf(client, vault)).all { it.matches(Regex("[A-Za-z0-9_-]{1,128}")) } && items.size <= 20)
        val now = clock.instant().epochSecond
        sessions.entries.removeIf { it.value.expires <= now }
        require(sessions.values.count { it.client == client } < 4)
        val random = ByteArray(32).also(SecureRandom()::nextBytes)
        val token = Base64.getUrlEncoder().withoutPadding().encodeToString(random)
        sessions[TokenDigest(token)] = Session(client, key, vault, items.toList(), now + 300)
        return token
    }

    private fun handle(request: Request, input: InputStream): Pair<Int, String> {
        val error = synchronized(this) { preflight(request) }
        if (error != null) {
            audit.record(AuditEvent.API, false)
            return error to ""
        }
        val body = input.readNBytes(request.length)
        return try {
            synchronized(this) {
                val decision = dispatch(request, body)
                audit.record(AuditEvent.API, decision.first in 200..299)
                decision
            }
        } finally {
            body.fill(0)
        }
    }

    private fun preflight(request: Request): Int? = when {
        locked -> 503
        request.method == "DELETE" && request.path == "/v1/session" && request.length == 0 ->
            if (proofHeaders(request) == null) 401 else null
        request.method != "POST" || !knownPost(request.path) -> 404
        request.length > 65536 -> 413
        request.length == 0 -> 400
        request.path !in enrollmentPaths && proofHeaders(request) == null -> 401
        else -> null
    }

    private fun knownPost(path: String) = path in postPaths || BrokerOperationKind.forPath(path) != null

    private fun dispatch(request: Request, body: ByteArray): Pair<Int, String> = when {
        locked -> 503 to ""
        body.size != request.length -> 400 to ""
        request.path == "/v1/challenges" -> enrollment.challenge(body.decodeToString(), clock.instant().epochSecond)
        request.path == "/v1/sessions" -> enrollment.session(body.decodeToString(), clock.instant().epochSecond) {
            runCatching { issue(it.client, it.key, it.vault, it.items) }.getOrNull()
        }
        else -> authenticate(request, body)
    }

    private class ProofHeaders(val token: String, val session: Session, val time: String, val nonce: String,
        val signature: String)

    @Suppress("ReturnCount") // Reject malformed headers before associating an authenticated request.
    private fun proofHeaders(request: Request): ProofHeaders? {
        val token = request.header("Authorization")?.removePrefix("Bearer ") ?: return null
        if (request.header("Authorization") != "Bearer $token" || !token.matches(Regex("[A-Za-z0-9_-]{43}"))) {
            return null
        }
        val session = sessions[TokenDigest(token)] ?: return null
        val now = clock.instant().epochSecond
        val time = request.proof("Timestamp", "Time")
        val nonce = request.proof("Nonce", "Nonce")
        val signature = request.proof("Signature", "Proof")
        val valid = now < session.expires && time.toLongOrNull() in (now - 30)..(now + 30) &&
            nonce.matches(Regex("[0-9a-f]{32}")) && signature.matches(Regex("[A-Za-z0-9_-]{86}(==)?")) &&
            (nonces[session.client to nonce] ?: Long.MIN_VALUE) < now
        return if (valid) ProofHeaders(token, session, time, nonce, signature) else null
    }

    @Suppress("ReturnCount") // Each rejected proof stage terminates before authorized dispatch.
    private fun authenticate(request: Request, body: ByteArray): Pair<Int, String> {
        val proof = proofHeaders(request) ?: return 401 to ""
        val session = proof.session
        val message = ApiProof(broker, session.client, proof.token)
            .message(request.method, request.path, proof.nonce, proof.time, body)
        if (!validSignature(session.key, message, proof.signature)) return 401 to ""
        val now = clock.instant().epochSecond
        nonces.entries.removeIf { it.value < now }
        if (!rates.getOrPut(session.client) { Bucket(now) }.take(now)) return 429 to ""
        nonces[session.client to proof.nonce] = proof.time.toLong() + 30
        return authorizedRoute(request.method, request.path, session, proof.token, body)
    }

    private fun authorizedRoute(
        method: String, path: String, session: Session, token: String, body: ByteArray,
    ): Pair<Int, String> {
        val hash = TokenDigest(token)
        return when {
            path == "/v1/session" && method == "DELETE" && body.isEmpty() -> {
                sessions.remove(hash)
                operations.revoke(hash)
                204 to ""
            }
            path == "/v1/metadata" && method == "POST" -> metadata(session, body)
            path == "/v1/operations" && method == "POST" ->
                operations.submit(session, hash, body.decodeToString())
            path == "/v1/results" && method == "POST" -> operations.result(hash, body.decodeToString())
            path == "/v1/ops/capabilities" -> operations.capabilities(session, body.decodeToString())
            else -> {
                val kind = requireNotNull(BrokerOperationKind.forPath(path))
                operations.submit(kind, session, hash, body.decodeToString(throwOnInvalidSequence = true))
            }
        }
    }

    private fun metadata(session: Session, body: ByteArray): Pair<Int, String> {
        val request = body.decodeToString()
        val vault = Regex("""\s*\{\s*"vaultId"\s*:\s*"([A-Za-z0-9_-]+)"\s*}\s*""").matchEntire(request)
            ?: return 400 to ""
        return if (vault.groupValues[1] != session.vault) 403 to "" else {
            200 to buildJsonObject { put("items", JsonArray(session.items.map(::JsonPrimitive))) }.toString()
        }
    }

    @Synchronized
    fun revokeClient(client: String) {
        enrollment.revoke(client)
        sessions.entries.removeIf { entry ->
            val matches = entry.value.client == client
            if (matches) operations.revoke(entry.key)
            matches
        }
        operations.revokeClient(client)
        nonces.keys.removeIf { it.first == client }
        rates.remove(client)
        audit.record(AuditEvent.API, true)
    }

    @Synchronized
    fun lock() {
        locked = true
        sessions.clear()
        enrollment.clear()
        operations.close()
        nonces.clear()
        server?.close()
        server = null
    }

    override fun close() = lock()

    private companion object {
        val enrollmentPaths = setOf("/v1/challenges", "/v1/sessions")
        val postPaths = enrollmentPaths + setOf("/v1/metadata", "/v1/operations", "/v1/results", "/v1/ops/capabilities")
    }
}

internal fun validSignature(key: PublicKey, message: ByteArray, encoded: String): Boolean = try {
    val proof = Signature.getInstance("Ed25519")
    proof.initVerify(key)
    proof.update(message)
    proof.verify(Base64.getUrlDecoder().decode(encoded))
} catch (_: IllegalArgumentException) {
    false
} catch (_: SignatureException) {
    false
}

private class Bucket(private var last: Long, private var balance: Double = 30.0) {
    fun take(now: Long): Boolean {
        balance = (balance + (now - last).coerceAtLeast(0) * 0.5).coerceAtMost(30.0)
        last = maxOf(now, last)
        if (balance < 1) return false
        balance--
        return true
    }
}
