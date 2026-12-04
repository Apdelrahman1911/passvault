package com.passvault.core.devtools.localapi

import com.passvault.core.devtools.env.FieldRef
import com.passvault.core.devtools.env.requireEnvironmentName
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import java.nio.file.Path
import java.util.Base64

enum class BrokerOperationKind(val route: String) {
    FIELD("field"),
    TOTP("totp"),
    SEARCH("search"),
    EXPIRATIONS("expirations"),
    GIT("git"),
    SSH_LIST("ssh/list"),
    SSH_SIGN("ssh/sign"),
    ENV_RESOLVE("env/resolve"),
    MCP_CALL("mcp/call"),
    ;

    val path get() = "/v1/ops/$route"

    companion object {
        fun forPath(path: String) = entries.firstOrNull { it.path == path }
    }
}

/**
 * Enroll an exact binding for one client and vault. Use scopeFor to build [binding] from trusted configuration.
 * Approval runs once per request, off the HTTP thread. Return null from execute when authorization or access is lost.
 * The callback must read or mutate only the requested resource, using the current unlocked vault session.
 */
class BrokerOperation(
    val client: String,
    val vault: String,
    val kind: BrokerOperationKind,
    val binding: JsonObject,
    val approve: (BrokerOperationRequest) -> Boolean,
    val execute: (BrokerOperationRequest) -> JsonObject?,
) {
    companion object {
        fun scopeFor(kind: BrokerOperationKind, arguments: JsonObject): JsonObject =
            JsonObject(arguments.filterKeys { it in kind.bindingKeys() })
    }
}

/** This object may contain secrets in Git store requests. Never log arguments or results. */
class BrokerOperationRequest internal constructor(
    val client: String,
    val vault: String,
    val allowedItems: List<String>,
    val kind: BrokerOperationKind,
    val arguments: JsonObject,
)

internal fun BrokerOperationKind.bindingKeys(): Set<String> = when (this) {
    BrokerOperationKind.FIELD -> setOf("item", "field")
    BrokerOperationKind.TOTP -> setOf("item")
    BrokerOperationKind.SEARCH, BrokerOperationKind.EXPIRATIONS, BrokerOperationKind.SSH_LIST -> emptySet()
    BrokerOperationKind.GIT -> setOf("action", "host", "path", "username")
    BrokerOperationKind.SSH_SIGN -> setOf("key")
    BrokerOperationKind.ENV_RESOLVE -> setOf("command", "references", "rawOutput")
    BrokerOperationKind.MCP_CALL -> setOf("item", "tool")
}

internal fun BrokerOperationRequest.validate() {
    val extras = when (kind) {
        BrokerOperationKind.SEARCH -> setOf("query")
        BrokerOperationKind.GIT -> if (arguments.string("action") == "store") setOf("password") else emptySet()
        BrokerOperationKind.SSH_SIGN -> setOf("challenge")
        else -> emptySet()
    }
    require(arguments.keys == kind.bindingKeys() + extras)
    if ("item" in arguments) require(arguments.string("item") in allowedItems)
    when (kind) {
        BrokerOperationKind.FIELD -> require(BROKER_ID.matches(arguments.string("field")))
        BrokerOperationKind.SEARCH -> require(arguments.string("query").length in 1..256)
        BrokerOperationKind.GIT -> validateGit(arguments)
        BrokerOperationKind.SSH_SIGN -> {
            require(decodeBrokerBase64(arguments.string("key")).size in 1..1024)
            require(decodeBrokerBase64(arguments.string("challenge")).size in 1..32_768)
        }
        BrokerOperationKind.ENV_RESOLVE -> validateEnvironment()
        BrokerOperationKind.MCP_CALL -> require(arguments.string("tool") in brokerMcpTools)
        else -> Unit
    }
}

internal val brokerMcpTools = setOf(
    "list_redacted_metadata", "run_with_secret", "sign_ssh", "generate_totp_or_password",
)
internal val BROKER_ID = Regex("[A-Za-z0-9_-]{1,128}")

private fun validateGit(args: JsonObject) {
    require(args.string("action") in setOf("get", "store", "erase"))
    val host = args.string("host")
    val labels = host.substringBefore(':').split('.')
    require(host.length <= 253 && labels.all { it.matches(Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")) })
    val port = host.substringAfter(':', "443")
    require(port.toIntOrNull() in 1..65535 && port.toInt().toString() == port)
    require(!host.endsWith(":443"))
    val path = (args["path"] as? JsonPrimitive)?.contentOrNull
    require(path == null || path.length <= 2048 && path.split('/').all {
        it.matches(Regex("[A-Za-z0-9._~-]+")) && it !in setOf(".", "..")
    })
    require(args.string("username").let { it.length in 1..256 && it.none(Char::isISOControl) })
    if ("password" in args) {
        val password = args.string("password")
        require(password.length in 1..16384 && password.none(Char::isISOControl))
    }
}

private fun BrokerOperationRequest.validateEnvironment() {
    val command = arguments.getValue("command") as? JsonArray ?: throw IllegalArgumentException("command")
    require(command.size in 1..128)
    val words = command.map {
        require(it is JsonPrimitive && it.isString && it.content.length <= 4096 && '\u0000' !in it.content)
        it.content
    }
    val executable = Path.of(words.first())
    require(executable.isAbsolute && executable.normalize() == executable)
    val fields = requireNotNull(arguments.getValue("references") as? JsonObject)
    require(fields.size in 1..128)
    fields.keys.forEach { name ->
        requireEnvironmentName(name)
        val ref = FieldRef.parse(fields.string(name))
        require(ref.vault == vault && ref.item in allowedItems)
    }
    val raw = arguments.getValue("rawOutput") as? JsonPrimitive
    require(raw != null && !raw.isString && raw.booleanOrNull != null)
}

internal fun decodeBrokerBase64(value: String): ByteArray = Base64.getEncoder().let { encoder ->
    Base64.getDecoder().decode(value).also { require(encoder.encodeToString(it) == value) }
}
