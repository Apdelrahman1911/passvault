package com.passvault.cli

import com.passvault.core.crypto.DesktopCryptoEngine
import com.passvault.core.crypto.PasswordGenerationOptions
import com.passvault.core.crypto.SecurePasswordGenerator
import com.passvault.core.devtools.env.FieldRef
import com.passvault.core.devtools.env.RuntimeEnvironment
import com.passvault.core.devtools.git.GitCredentialHelper
import com.passvault.core.devtools.mcp.McpService
import com.passvault.core.devtools.ssh.AgentTransport
import com.passvault.core.mcp.HeadlessCliIo
import com.passvault.core.mcp.HeadlessMcpCliAdmin
import com.passvault.core.mcp.PassVaultMcpMain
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
    fun search(query: String): List<String> = error("Search unavailable")
    fun totp(vault: String, item: String): CharArray = error("TOTP unavailable")
    @Suppress("TooGenericExceptionCaught") // Wipe partially resolved values on any provider failure.
    fun resolveInvocation(command: List<String>, references: Map<String, FieldRef>, rawOutput: Boolean):
        Map<String, CharArray> {
        check(approve(command, references) && (!rawOutput || approveRawOutput(command, references)))
        val result = mutableMapOf<String, CharArray>()
        try {
            for ((name, ref) in references) {
                check(canRead(ref))
                result[name] = resolve(ref)
            }
            return result
        } catch (failure: Exception) {
            result.values.forEach { it.fill('\u0000') }
            throw failure
        }
    }
    fun expirationCheck(): List<String>
    fun ssh(socket: Path): AgentTransport
    fun sshPipe(pipeName: String): AgentTransport = error("Windows named-pipe SSH agent unavailable")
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
                "vault" -> {
                    val io = HeadlessCliIo(System.getenv(), input, output, errors)
                    HeadlessMcpCliAdmin.runVault(options, json, io)
                }
                "mcp" -> {
                    if (options.firstOrNull() == "token") {
                        val io = HeadlessCliIo(System.getenv(), input, output, errors)
                        HeadlessMcpCliAdmin.runMcpToken(options.drop(1), json, io)
                    } else {
                        require(!json)
                        PassVaultMcpMain.run(options, System.getenv(), input, output, errors)
                    }
                }
                "list", "get", "search", "totp", "expiration-check", "ssh-agent", "git-credential", "run",
                "mcp-serve",
                ->
                    if (session == null) failure("locked", 4, json) else dispatch(name, options, json, session)
                else -> failure("usage", 2, json)
            }
        } catch (_: IllegalArgumentException) {
            failure("usage", 2, json)
        } catch (_: BrokerUnavailable) {
            failure("unavailable", 4, json)
        } catch (_: IllegalStateException) {
            failure("denied", 4, json)
        } catch (_: Exception) {
            failure("unavailable", 7, json)
        }
    }

    private fun dispatch(name: String, args: List<String>, json: Boolean, vault: CliSession): Int = when (name) {
        "run" -> runChild(vault, args, json)
        "git-credential" -> gitCredential(vault, args, json)
        "ssh-agent" -> sshAgent(vault, args, json)
        "mcp-serve" -> {
            require(!json && args.isEmpty())
            vault.mcp.serve(input, output)
            0
        }
        "get" -> get(vault, args, json)
        "search" -> {
            require(args.size == 1)
            report(JsonArray(vault.search(args.single()).map(::JsonPrimitive)), json)
        }
        "totp" -> totp(vault, args, json)
        "list" -> {
            val filters = parsePairs(args, setOf("--vault", "--type"))
            report(JsonArray(vault.list(filters["--vault"], filters["--type"]).map(::JsonPrimitive)), json)
        }
        else -> {
            require(args.isEmpty())
            report(JsonArray(vault.expirationCheck().map(::JsonPrimitive)), json)
        }
    }

    private fun sshAgent(vault: CliSession, args: List<String>, json: Boolean): Int {
        require(!json && args.size == 2 && (args.first() == "--socket" || args.first() == "--pipe"))
        val transport = if (args.first() == "--pipe") vault.sshPipe(args.last()) else vault.ssh(Path.of(args.last()))
        transport.use { it.serve() }
        return 0
    }

    private fun gitCredential(vault: CliSession, args: List<String>, json: Boolean): Int {
        require(!json && args.size == 1)
        output.print(vault.git.execute(args.single(), gitInput(input)))
        return 0
    }

    private fun totp(vault: CliSession, args: List<String>, json: Boolean): Int {
        require(args.size == 1 && !json)
        val target = args.single().trimEnd('/')
        val segments = target.removePrefix("pv://").split('/')
        val ref = FieldRef.parse(if (segments.size == 2) "$target/totp" else target)
        require(ref.field == "totp")
        val code = vault.totp(ref.vault, ref.item)
        try {
            output.println(code)
        } finally {
            code.fill('\u0000')
        }
        return 0
    }

    private fun get(vault: CliSession, args: List<String>, json: Boolean): Int {
        val reveal = "--reveal" in args
        val withoutReveal = args.filterNot { it == "--reveal" }
        val refText = requireNotNull(withoutReveal.firstOrNull { !it.startsWith("--") })
        val refIndex = withoutReveal.indexOf(refText)
        val optionArgs = withoutReveal.filterIndexed { index, _ -> index != refIndex }
        val filters = parsePairs(optionArgs, setOf("--field"))
        val field = filters["--field"]
        val ref = if (field == null) FieldRef.parse(refText) else {
            val segments = refText.removePrefix("pv://").split('/')
            require(refText.startsWith("pv://") && segments.size in 2..3)
            FieldRef.parse("pv://${segments[0]}/${segments[1]}/$field")
        }
        check(vault.canRead(ref))
        if (!reveal) return report(JsonPrimitive("[redacted]"), json)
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

    private fun runChild(vault: CliSession, args: List<String>, json: Boolean): Int {
        require(!json)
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
        val runtime = RuntimeEnvironment(vault::resolve, vault::approve, vault::resolveInvocation)
        return runtime.run(args.drop(separator + 1), mappings, !allowRaw, output)
    }

    private fun generate(args: List<String>, json: Boolean): Int {
        val phrase = "--passphrase" in args
        val options = parsePairs(args.filterNot { it in setOf("--passphrase", "--reveal") }, setOf("--length"))
        val length = options["--length"]?.toInt() ?: if (phrase) 16 else 24
        require(length in 8..128)
        if (phrase) require(length >= 16)
        if ("--reveal" !in args) return report(JsonPrimitive("[redacted]"), json)
        return reveal(json) {
            if (phrase) {
                val random = SecureRandom()
                val joined = List(length) {
                    adjectives[random.nextInt(adjectives.size)] + nouns[random.nextInt(nouns.size)]
                }.joinToString("-")
                joined.toCharArray()
            } else {
                runBlocking {
                    SecurePasswordGenerator(DesktopCryptoEngine())
                        .generate(PasswordGenerationOptions(length))
                        .getOrThrow()
                        .toCharArray()
                }
            }
        }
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
        val adjectives = listOf(
            "amber", "azure", "brave", "breezy", "bright", "calm", "clever", "coral",
            "crisp", "eager", "emerald", "gentle", "golden", "happy", "honest", "ivory",
            "jolly", "kind", "lively", "lunar", "mellow", "misty", "noble", "quiet",
            "rapid", "rosy", "silver", "steady", "sunny", "swift", "vivid", "warm",
        )
        val nouns = listOf(
            "acorn", "anchor", "badger", "beacon", "birch", "canyon", "cedar", "comet",
            "dolphin", "ember", "falcon", "fern", "glacier", "harbor", "heron", "island",
            "jasmine", "lantern", "maple", "meadow", "meteor", "ocean", "orchid", "pebble",
            "pine", "river", "robin", "summit", "thunder", "willow", "zephyr", "zinnia",
        )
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

private fun gitInput(input: InputStream): String {
    val reader = input.buffered()
    val bytes = java.io.ByteArrayOutputStream()
    var previous = -1
    var value = reader.read()
    while (value >= 0 && bytes.size() < 65536) {
        bytes.write(value)
        if (value == 10 && previous == 10) break
        if (value != 13) previous = value
        value = reader.read()
    }
    require(bytes.size() < 65536)
    val request = bytes.toByteArray()
    return try {
        request.decodeToString(throwOnInvalidSequence = true).replace("\r\n", "\n")
    } finally {
        request.fill(0)
    }
}
