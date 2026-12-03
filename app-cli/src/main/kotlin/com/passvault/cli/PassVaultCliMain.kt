package com.passvault.cli

import com.passvault.core.crypto.DesktopCryptoEngine
import com.passvault.core.crypto.PasswordGenerationOptions
import com.passvault.core.crypto.SecurePasswordGenerator
import com.passvault.core.devtools.env.FieldRef
import com.passvault.core.devtools.env.RuntimeEnvironment
import com.passvault.core.devtools.git.GitCredentialHelper
import com.passvault.core.devtools.mcp.McpService
import com.passvault.core.devtools.ssh.AgentTransport
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.InputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.SecureRandom
import java.util.ServiceLoader
import kotlin.system.exitProcess

interface CliSession {
    fun list(vault: String?, type: String?): List<String>
    fun canRead(ref: FieldRef): Boolean
    fun resolve(ref: FieldRef): CharArray
    fun approve(command: List<String>, references: Map<String, FieldRef>): Boolean
    /** Separate consent to relay unmasked stdout and stderr for this exact invocation. */
    fun approveRawOutput(command: List<String>, references: Map<String, FieldRef>): Boolean = false
    fun expirationCheck(): List<String>
    fun ssh(socket: Path): AgentTransport
    val git: GitCredentialHelper
    val mcp: McpService
}

/** Distribution integration point for an enrolled desktop broker. Providers ship on the trusted runtime classpath. */
fun interface CliSessionProvider {
    fun connect(): CliSession?
}

object PassVaultCliMain {
    @JvmStatic
    @Suppress("TooGenericExceptionCaught") // Provider failures must not print diagnostics containing broker data.
    fun main(args: Array<String>) {
        val providers = ServiceLoader.load(CliSessionProvider::class.java, CliSessionProvider::class.java.classLoader)
        val session = try {
            providers.singleOrNull()?.connect()
        } catch (_: java.util.ServiceConfigurationError) {
            null
        } catch (_: Exception) {
            null
        }
        val result = try {
            PassVaultCli(session).execute(args.toList())
        } finally {
            try {
                (session as? AutoCloseable)?.close()
            } catch (_: Exception) {
                // Unreachable brokers also expire sessions after five minutes.
            }
        }
        exitProcess(result)
    }
}

class PassVaultCli(
    private val session: CliSession? = null,
    private val input: InputStream = System.`in`,
    private val output: PrintStream = System.out,
    private val errors: PrintStream = System.err,
) {
    @Suppress("TooGenericExceptionCaught") // Broker exceptions can contain secret values.
    fun execute(argv: List<String>): Int {
        val prefix = argv.takeWhile { it != "--" }
        val json = "--json" in prefix
        val args = prefix.filterNot { it == "--json" } + argv.drop(prefix.size)
        return try {
            val name = args.firstOrNull()
            val options = args.drop(1)
            when (name) {
                "status" -> {
                    require(options.isEmpty())
                    report(JsonPrimitive(if (session == null) "locked" else "unlocked"), json)
                }
                "generate" -> generate(options, json)
                "list", "get", "expiration-check", "ssh-agent", "git-credential", "run", "mcp-serve" ->
                    if (session == null) failure("locked", 3, json) else dispatch(name, options, json, session)
                else -> failure("usage", 2, json)
            }
        } catch (_: IllegalArgumentException) {
            failure("usage", 2, json)
        } catch (_: IllegalStateException) {
            failure("denied", 4, json)
        } catch (_: Exception) {
            failure("unavailable", 7, json)
        }
    }

    private fun dispatch(name: String, args: List<String>, json: Boolean, vault: CliSession): Int = when (name) {
        "run" -> {
            require(!json)
            runChild(vault, args)
        }
        "git-credential" -> {
            require(!json && args.size == 1)
            output.print(vault.git.execute(args.single(), boundedInput(input)))
            0
        }
        "ssh-agent" -> {
            require(!json && args.size == 2 && args.first() == "--socket")
            vault.ssh(Path.of(args.last())).use { it.serve() }
            0
        }
        "mcp-serve" -> {
            require(!json && args.isEmpty())
            vault.mcp.serve(input, output)
            0
        }
        "get" -> get(vault, args, json)
        "list" -> {
            val filters = parsePairs(args, setOf("--vault", "--type"))
            report(JsonArray(vault.list(filters["--vault"], filters["--type"]).map(::JsonPrimitive)), json)
        }
        else -> {
            require(args.isEmpty())
            report(JsonArray(vault.expirationCheck().map(::JsonPrimitive)), json)
        }
    }

    private fun get(vault: CliSession, args: List<String>, json: Boolean): Int {
        val refText = requireNotNull(args.firstOrNull())
        val filters = parsePairs(args.drop(1).filterNot { it == "--reveal" }, setOf("--field"))
        val field = filters["--field"]
        val ref = if (field == null) FieldRef.parse(refText) else {
            val segments = refText.removePrefix("pv://").split('/')
            require(refText.startsWith("pv://") && segments.size in 2..3)
            FieldRef.parse("pv://${segments[0]}/${segments[1]}/$field")
        }
        check(vault.canRead(ref))
        if ("--reveal" !in args) return report(JsonPrimitive("[redacted]"), json)
        return reveal(json) { vault.resolve(ref) }
    }

    private fun reveal(json: Boolean, value: () -> CharArray): Int {
        val console = System.console()
        check(console != null && !json && console.readLine("Reveal this value? [yes/no] ") == "yes")
        val secret = value()
        try {
            console.writer().println(secret)
            console.writer().flush()
        } finally {
            secret.fill('\u0000')
        }
        return 0
    }

    private fun runChild(vault: CliSession, args: List<String>): Int {
        val separator = args.indexOf("--")
        require(separator > 0)
        val options = args.take(separator)
        val mappings = mutableListOf<String>()
        val iterator = options.iterator()
        fun nextValue(): String {
            require(iterator.hasNext())
            return iterator.next()
        }
        var allowRaw = false
        var explicitMask = false
        while (iterator.hasNext()) {
            when (iterator.next()) {
                "--mask-secrets" -> explicitMask = true
                "--allow-raw-secret-output" -> allowRaw = true
                "--env" -> mappings.add(nextValue())
                "--env-file" -> Files.newInputStream(Path.of(nextValue())).use {
                    val lines = boundedInput(it).lines()
                    mappings.addAll(lines.filter { line -> line.isNotBlank() && !line.startsWith("#") })
                }
                else -> throw IllegalArgumentException("unknown option")
            }
        }
        require(!(explicitMask && allowRaw))
        val runtime = RuntimeEnvironment(
            resolve = { ref ->
                check(vault.canRead(ref))
                vault.resolve(ref)
            },
            approve = { command, fields ->
                vault.approve(command, fields) && (!allowRaw || vault.approveRawOutput(command, fields))
            },
        )
        return runtime.run(args.drop(separator + 1), mappings, !allowRaw, output)
    }

    private fun generate(args: List<String>, json: Boolean): Int {
        val phrase = "--passphrase" in args
        val options = parsePairs(args.filterNot { it in setOf("--passphrase", "--reveal") }, setOf("--length"))
        val length = options["--length"]?.toInt() ?: if (phrase) 16 else 24
        require(length in 8..128)
        if (phrase) require(length >= 16)
        val value = if (phrase) {
            val random = SecureRandom()
            List(length) { words[random.nextInt(words.size)] }.joinToString("-")
        } else {
            runBlocking {
                SecurePasswordGenerator(DesktopCryptoEngine()).generate(PasswordGenerationOptions(length)).getOrThrow()
            }
        }
        if ("--reveal" in args) return reveal(json) { value.toCharArray() }
        return report(JsonPrimitive("[redacted]"), json)
    }

    private fun report(data: JsonElement, json: Boolean): Int {
        if (json) {
            output.println(buildJsonObject { put("version", 1); put("ok", true); put("data", data) })
        } else {
            output.println(if (data is JsonPrimitive) data.content else data)
        }
        return 0
    }

    private fun failure(code: String, status: Int, json: Boolean): Int {
        if (json) output.println("""{"version":1,"ok":false,"error":{"code":"$code"}}""") else {
            errors.println(if (code == "locked" || code == "unavailable") "$code. $BROKER_HELP" else code)
        }
        return status
    }

    private companion object {
        val words = "amber ash birch cedar clay cloud coral dune fern flint frost jade lake leaf moss pine".split(' ')
    }
}

private fun boundedInput(input: InputStream): String {
    val bytes = input.readNBytes(65537)
    try {
        require(bytes.size <= 65536)
        return bytes.decodeToString(throwOnInvalidSequence = true)
    } finally {
        bytes.fill(0)
    }
}

private fun parsePairs(args: List<String>, allowed: Set<String>): Map<String, String> {
    val pairs = args.chunked(2)
    val options = pairs.associate {
        require(it.size == 2 && it.first() in allowed)
        it.first() to it.last()
    }
    require(options.size == pairs.size)
    return options
}
