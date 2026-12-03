package com.passvault.core.devtools.localapi

import com.passvault.core.devtools.AuditEvent
import com.passvault.core.devtools.AuditTrail
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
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
    private var server: HttpsServer? = null
    private var locked = false

    @Synchronized
    fun start(host: String, tls: SSLContext): InetSocketAddress {
        require(host in setOf("127.0.0.1", "::1"))
        check(enabled && !locked && server == null)
        val listener = HttpsServer.create(InetSocketAddress(host, 0), 8)
        listener.httpsConfigurator = HttpsConfigurator(tls)
        listener.createContext("/") { exchange -> exchange.use(::handle) }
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

    private fun handle(exchange: HttpExchange) {
        val body = exchange.requestBody.readNBytes(65537)
        val (status, result) = synchronized(this) {
            val decision = when {
                locked -> 503 to ""
                body.size > 65536 -> 413 to ""
                !validTransport(exchange) -> 400 to ""
                exchange.requestURI.rawPath == "/v1/challenges" && exchange.requestMethod == "POST" ->
                    enrollment.challenge(body.decodeToString(), clock.instant().epochSecond)
                exchange.requestURI.rawPath == "/v1/sessions" && exchange.requestMethod == "POST" ->
                    enrollment.session(body.decodeToString(), clock.instant().epochSecond) {
                        runCatching { issue(it.client, it.key, it.vault, it.items) }.getOrNull()
                    }
                else -> try {
                    authenticate(exchange, body)
                } catch (_: IllegalArgumentException) {
                    400 to ""
                }
            }
            audit.record(AuditEvent.API, decision.first in 200..299)
            decision
        }
        exchange.responseHeaders.set("Cache-Control", "no-store")
        exchange.responseHeaders.set("Content-Type", "application/json")
        val bytes = result.ifEmpty { """{"code":"denied"}""" }.toByteArray()
        if (status == 204) {
            exchange.sendResponseHeaders(status, -1)
        } else {
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.write(bytes)
        }
    }

    private fun validTransport(exchange: HttpExchange): Boolean {
        val port = exchange.localAddress.port
        val json = exchange.requestHeaders["Content-Type"]?.singleOrNull()?.substringBefore(';') == "application/json"
        val blocked = setOf("origin", "cookie", "forwarded", "content-encoding")
        return (exchange.requestMethod == "DELETE" || json) && exchange.remoteAddress.address.isLoopbackAddress &&
            exchange.requestURI.rawQuery == null &&
            exchange.requestHeaders.keys.none { it.lowercase() in blocked || it.startsWith("X-Forwarded-", true) } &&
            exchange.requestHeaders.getFirst("Host") in setOf("127.0.0.1:$port", "[::1]:$port")
    }

    @Suppress("ReturnCount") // Each failed proof stage terminates before scope lookup or disclosure.
    private fun authenticate(exchange: HttpExchange, body: ByteArray): Pair<Int, String> {
        val token = exchange.requestHeaders["Authorization"]?.singleOrNull()?.takeIf { it.startsWith("Bearer ") }
            ?.substringAfter("Bearer ") ?: return 401 to ""
        val session = sessions[TokenDigest(token)] ?: return 401 to ""
        val now = clock.instant().epochSecond
        val time = exchange.header("Timestamp", "Time")
        val nonce = exchange.header("Nonce", "Nonce")
        if (now >= session.expires || time.toLongOrNull() !in (now - 30)..(now + 30) ||
            !nonce.matches(Regex("[0-9a-f]{32}"))) return 401 to ""
        val path = exchange.requestURI.rawPath
        val message = ApiProof(broker, session.client, token).message(exchange.requestMethod, path, nonce, time, body)
        if (!validSignature(session.key, message, exchange.header("Signature", "Proof"))) return 401 to ""
        nonces.entries.removeIf { it.value < now }
        val nonceKey = session.client to nonce
        if (nonceKey in nonces) return 401 to ""
        if (!rates.getOrPut(session.client) { Bucket(now) }.take(now)) return 429 to ""
        nonces[nonceKey] = time.toLong() + 30
        return authorizedRoute(exchange.requestMethod, path, session, token, body)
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
            else -> 404 to ""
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
    fun lock() {
        locked = true
        sessions.clear()
        enrollment.clear()
        operations.close()
        nonces.clear()
        server?.stop(0)
        server = null
    }

    override fun close() = lock()
}

private fun HttpExchange.header(long: String, short: String): String =
    (requestHeaders["X-PassVault-$long"].orEmpty() + requestHeaders["X-PV-$short"].orEmpty()).singleOrNull().orEmpty()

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
