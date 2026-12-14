package com.passvault.cli

import com.passvault.core.devtools.AuditTrail
import com.passvault.core.devtools.env.FieldRef
import com.passvault.core.devtools.git.GitBindings
import com.passvault.core.devtools.git.GitCredential
import com.passvault.core.devtools.git.GitCredentialHelper
import com.passvault.core.devtools.git.GitDestination
import com.passvault.core.devtools.localapi.ApiProof
import com.passvault.core.devtools.localapi.BrokerOperationKind
import com.passvault.core.devtools.mcp.Grant
import com.passvault.core.devtools.mcp.McpPolicy
import com.passvault.core.devtools.mcp.McpService
import com.passvault.core.devtools.ssh.AgentTransport
import com.passvault.core.devtools.ssh.BrokeredSshAgent
import com.passvault.core.devtools.ssh.BrokeredSshIdentity
import com.passvault.core.devtools.ssh.DefaultWindowsAgentPipeProvider
import com.passvault.core.devtools.ssh.UnixAgentSocket
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.ProxySelector
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.security.KeyFactory
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

private val identifier = Regex("[A-Za-z0-9_-]{1,128}")
internal const val BROKER_HELP =
    "Start and unlock PassVault Desktop, enable its Local API, and check the CLI enrollment settings."

class LocalApiSessionProvider internal constructor(private val setting: (String) -> String?) : CliSessionProvider {
    constructor() : this(System::getenv)

    override fun connect(): CliSession? {
        if (setting("PASSVAULT_CLI_ENABLED") != "1") return null
        return brokerCall {
            fun config(name: String) = requireNotNull(setting("PASSVAULT_CLI_$name"))
            fun id(name: String) = config(name).also { require(identifier.matches(it)) }
            val port = config("PORT").toInt().also { require(it in 1..65535) }
            val host = setting("PASSVAULT_CLI_HOST") ?: "127.0.0.1"
            require(host in setOf("127.0.0.1", "::1"))
            val base = URI("https", null, host, port, null, null, null)
            val trust = KeyStore.getInstance("PKCS12").apply {
                load(null, null)
                Files.newInputStream(Path.of(config("CERT"))).use {
                    setCertificateEntry("broker", CertificateFactory.getInstance("X.509").generateCertificate(it))
                }
            }
            val managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
                init(trust)
            }
            val tls = SSLContext.getInstance("TLS").apply { init(null, managers.trustManagers, null) }
            val http = HttpClient.newBuilder().sslContext(tls).proxy(ProxySelector.of(null))
                .followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(3)).build()
            val path = Path.of(config("KEY"))
            require(Files.isRegularFile(path))
            Files.getFileAttributeView(path, PosixFileAttributeView::class.java)?.let {
                val privatePermissions = setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
                require(privatePermissions.containsAll(it.readAttributes().permissions()))
            }
            val bytes = Files.newInputStream(path).use { it.readNBytes(4097) }
            val key = try {
                require(bytes.size <= 4096)
                KeyFactory.getInstance("Ed25519").generatePrivate(PKCS8EncodedKeySpec(bytes))
            } finally {
                bytes.fill(0)
            }
            BrokerSession(BrokerRpcClient(http, base, id("BROKER"), id("CLIENT"), id("VAULT"), key).apply { enroll() })
        }
    }
}

@Suppress("TooGenericExceptionCaught") // No transport, parser or key-provider diagnostics cross the CLI boundary.
private inline fun <T> brokerCall(block: () -> T): T = try {
    block()
} catch (_: InterruptedException) {
    Thread.currentThread().interrupt()
    throw BrokerUnavailable()
} catch (_: BrokerDenied) {
    throw BrokerDenied()
} catch (_: Exception) {
    throw BrokerUnavailable()
}

internal class BrokerUnavailable : Exception(BROKER_HELP)
private class BrokerDenied : IllegalStateException("Broker denied access.")

private class BrokerRpcClient(
    private val http: HttpClient,
    private val base: URI,
    private val broker: String,
    val client: String,
    val scope: String,
    private val key: PrivateKey,
) : AutoCloseable {
    private var token: String? = null

    fun enroll() {
        val challenge = post("/v1/challenges", buildJsonObject { put("clientId", client) }).second
        val id = UUID.fromString(challenge.string("challengeId")).toString()
        val nonce = challenge.string("nonce").also { require(it.matches(Regex("[A-Za-z0-9_-]{43}"))) }
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { stream ->
            for (field in listOf("pv-session-v1", id, nonce, client, broker, "pv-api-v1")) {
                val encoded = field.toByteArray()
                stream.writeInt(encoded.size)
                stream.write(encoded)
            }
        }
        token = post("/v1/sessions", buildJsonObject {
            put("clientId", client)
            put("challengeId", id)
            put("signature", sign(bytes.toByteArray()))
        }).second.string("token").also { require(it.matches(Regex("[A-Za-z0-9_-]{43}"))) }
    }

    private fun sign(bytes: ByteArray): String = Signature.getInstance("Ed25519").run {
        initSign(key)
        update(bytes)
        Base64.getUrlEncoder().withoutPadding().encodeToString(sign())
    }

    private fun request(path: String, body: ByteArray, method: String): HttpRequest {
        val builder = HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(5))
            .header("Content-Type", "application/json")
        token?.let { bearer ->
            val nonce = UUID.randomUUID().toString().replace("-", "")
            val time = Instant.now().epochSecond.toString()
            val proof = ApiProof(broker, client, bearer).message(method, path, nonce, time, body)
            builder.header("Authorization", "Bearer $bearer").header("X-PV-Time", time)
                .header("X-PV-Nonce", nonce).header("X-PV-Proof", sign(proof))
        }
        return builder.method(method, HttpRequest.BodyPublishers.ofByteArray(body)).build()
    }

    fun post(path: String, data: JsonObject): Pair<Int, JsonObject> = brokerCall {
        val req = request(path, data.toString().toByteArray(), "POST")
        val response = http.send(req, HttpResponse.BodyHandlers.ofInputStream())
        response.body().use { stream ->
            val status = response.statusCode()
            if (status in setOf(401, 403, 404, 409, 429, 503)) throw BrokerDenied()
            check(status == 200 || status == 202)
            val bytes = stream.readNBytes(65537)
            try {
                require(bytes.size <= 65536)
                status to Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true)).jsonObject
            } finally {
                bytes.fill(0)
            }
        }
    }

    fun capabilities() = post("/v1/ops/capabilities", buildJsonObject { put("vaultId", scope) }).second

    fun requireCapability(kind: BrokerOperationKind): JsonObject {
        val caps = capabilities()
        if (caps.getValue("operations").jsonArray.none { it == JsonPrimitive(kind.route) }) throw BrokerDenied()
        return caps
    }

    fun operation(kind: BrokerOperationKind, arguments: JsonObject): JsonObject = brokerCall {
        val (submitted, response) = post(kind.path, buildJsonObject {
            put("vaultId", scope)
            put("operationId", UUID.randomUUID().toString())
            put("arguments", arguments)
        })
        check(submitted == 202)
        val requestId = UUID.fromString(response.string("requestId")).toString()
        val query = buildJsonObject { put("requestId", requestId) }
        val deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos()
        var delay = 200L
        while (System.nanoTime() < deadline) {
            val (status, result) = post("/v1/results", query)
            if (status == 200) {
                check(result.string("status") == "completed")
                return@brokerCall Json.parseToJsonElement(result.string("value")).jsonObject
            }
            Thread.sleep(delay)
            delay = minOf(delay * 2, 2500)
        }
        throw BrokerDenied()
    }

    override fun close() {
        if (token == null) return
        try {
            brokerCall {
                val req = request("/v1/session", byteArrayOf(), "DELETE")
                http.send(req, HttpResponse.BodyHandlers.discarding())
            }
        } finally {
            token = null
        }
    }
}

private class BrokerSession(private val rpc: BrokerRpcClient) : CliSession, AutoCloseable by rpc {
    private val scope get() = rpc.scope
    private val client get() = rpc.client

    override fun list(vault: String?, type: String?): List<String> = brokerCall {
        if ((vault != null && vault != scope) || type != null) throw BrokerDenied()
        rpc.post("/v1/metadata", buildJsonObject { put("vaultId", scope) }).second.getValue("items").jsonArray
            .also { require(it.size <= 20) }.map { item ->
                item.jsonPrimitive.content.also { require(item.jsonPrimitive.isString && identifier.matches(it)) }
            }
    }

    override fun canRead(ref: FieldRef): Boolean {
        if (ref.vault != scope || !identifier.matches(ref.field) || !identifier.matches(ref.item)) return false
        return rpc.capabilities().getValue("fields").jsonArray.any {
            val binding = it.jsonObject
            binding.string("item") == ref.item && binding.string("field") == ref.field
        }
    }

    override fun resolve(ref: FieldRef): CharArray {
        if (ref.vault != scope) throw BrokerDenied()
        return rpc.operation(BrokerOperationKind.FIELD, buildJsonObject {
            put("item", ref.item)
            put("field", ref.field)
        }).string("value").toCharArray()
    }

    override fun totp(vault: String, item: String): CharArray {
        if (vault != scope) throw BrokerDenied()
        return rpc.operation(BrokerOperationKind.TOTP, buildJsonObject { put("item", item) })
            .string("value").toCharArray()
    }

    override fun search(query: String): List<String> =
        rpc.operation(BrokerOperationKind.SEARCH, buildJsonObject { put("query", query) }).responseItems()

    override fun expirationCheck(): List<String> =
        rpc.operation(BrokerOperationKind.EXPIRATIONS, buildJsonObject {}).responseItems()

    override fun approve(command: List<String>, references: Map<String, FieldRef>) = false

    override fun resolveInvocation(command: List<String>, references: Map<String, FieldRef>, rawOutput: Boolean):
        Map<String, CharArray> {
        val response = rpc.operation(BrokerOperationKind.ENV_RESOLVE, buildJsonObject {
            put("command", JsonArray(command.map(::JsonPrimitive)))
            put("references", buildJsonObject {
                references.forEach { (key, ref) -> put(key, "pv://${ref.vault}/${ref.item}/${ref.field}") }
            })
            put("rawOutput", rawOutput)
        })
        check(response.keys == references.keys)
        return response.keys.associateWith { response.string(it).toCharArray() }
    }

    override fun ssh(socket: Path): UnixAgentSocket {
        rpc.requireCapability(BrokerOperationKind.SSH_LIST)
        return UnixAgentSocket(socket, createBrokeredSshAgent(rpc::operation)::connection)
    }

    override fun sshPipe(pipeName: String): AgentTransport {
        rpc.requireCapability(BrokerOperationKind.SSH_LIST)
        return DefaultWindowsAgentPipeProvider.openPrivatePipe(
            pipeName,
            createBrokeredSshAgent(rpc::operation)::connection,
        )
    }

    override val git get() = GitCredentialHelper(object : GitBindings {
        override fun get(destination: GitDestination, username: String?): GitCredential {
            val result = invokeGitOperation(rpc::operation, "get", destination, username)
            return GitCredential(result.string("username"), result.string("password"))
        }

        override fun store(destination: GitDestination, credential: GitCredential) {
            invokeGitOperation(rpc::operation, "store", destination, credential.username, credential.password)
        }

        override fun erase(destination: GitDestination, username: String?) {
            invokeGitOperation(rpc::operation, "erase", destination, username)
        }
    })

    override val mcp: McpService
        get() {
            val grants = rpc.requireCapability(BrokerOperationKind.MCP_CALL).getValue("mcp").jsonArray.map {
                val binding = it.jsonObject
                Grant(client, scope, binding.string("item"), binding.string("tool"))
            }.toSet()
            if (grants.isEmpty()) throw BrokerDenied()
            return McpService(McpPolicy(true, grants), client, { true }, { grant ->
                runCatching {
                    rpc.operation(BrokerOperationKind.MCP_CALL, buildJsonObject {
                        put("item", grant.item)
                        put("tool", grant.operation)
                    })
                }.isSuccess
            }, AuditTrail())
        }
}

private fun createBrokeredSshAgent(
    invoke: (BrokerOperationKind, JsonObject) -> JsonObject,
): BrokeredSshAgent = BrokeredSshAgent(
    identities = {
        invoke(BrokerOperationKind.SSH_LIST, buildJsonObject {}).getValue("keys").jsonArray.map {
            val key = it.jsonObject
            BrokeredSshIdentity(Base64.getDecoder().decode(key.string("key")), key.string("comment"))
        }
    },
    sign = { key, challenge ->
        val result = invoke(BrokerOperationKind.SSH_SIGN, buildJsonObject {
            put("key", Base64.getEncoder().encodeToString(key))
            put("challenge", Base64.getEncoder().encodeToString(challenge))
        })
        Base64.getDecoder().decode(result.string("signature"))
    },
)

private fun invokeGitOperation(
    invoke: (BrokerOperationKind, JsonObject) -> JsonObject,
    action: String,
    destination: GitDestination,
    username: String?,
    password: String? = null,
): JsonObject = invoke(BrokerOperationKind.GIT, buildJsonObject {
    put("action", action)
    put("host", destination.host)
    put("path", destination.path?.let(::JsonPrimitive) ?: JsonNull)
    put("username", username?.let(::JsonPrimitive) ?: JsonNull)
    password?.let { put("password", it) }
})

private fun JsonObject.responseItems(): List<String> =
    getValue("items").jsonArray.map { it.jsonPrimitive.content }

private fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.let {
    require(it.isString)
    it.content
}
