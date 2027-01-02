package com.passvault.core.mcp

import kotlinx.coroutines.runBlocking
import java.io.InputStream
import java.io.PrintStream
import java.nio.file.Path
import kotlin.system.exitProcess

/**
 * Standalone headless entry point for `passvault-mcp` (and `passvault mcp`).
 *
 * Reads the capability token exclusively from the `PASSVAULT_MCP_TOKEN` environment variable
 * (never from CLI arguments, which leak into process listings) and serves MCP JSON-RPC 2.0 over
 * stdio without opening the Desktop GUI or acquiring `.instance.lock`.
 */
object PassVaultMcpMain {
    private const val TOKEN_ENV = McpClientConfigGenerator.TOKEN_ENV_NAME
    private const val HOME_OVERRIDE_ENV = "PASSVAULT_HOME"
    private const val APP_VERSION_PROP = "passvault.app.version"
    private const val JPACKAGE_VERSION_PROP = "jpackage.app-version"
    private const val DEFAULT_SERVER_VERSION = "1.0.0"

    internal fun resolveServerVersion(
        propertiesProvider: (String) -> String? = System::getProperty,
    ): String = propertiesProvider(APP_VERSION_PROP)?.trim()?.takeIf { it.isNotEmpty() }
        ?: propertiesProvider(JPACKAGE_VERSION_PROP)?.trim()?.takeIf { it.isNotEmpty() }
        ?: DEFAULT_SERVER_VERSION

    @JvmStatic
    fun main(args: Array<String>) {
        val protocolOut = System.out
        System.setOut(System.err)
        val exitCode = run(args.toList(), System.getenv(), System.`in`, protocolOut, System.err)
        exitProcess(exitCode)
    }

    fun run(
        args: List<String>,
        env: Map<String, String>,
        input: InputStream,
        output: PrintStream,
        errors: PrintStream,
    ): Int = when {
        args.any { it == "--version" || it == "-V" } -> {
            output.println("passvault-mcp ${resolveServerVersion()}")
            0
        }
        args.any { it == "--help" || it == "-h" } -> {
            output.println("PassVault headless MCP stdio server. Set $TOKEN_ENV in the environment.")
            0
        }
        args.isNotEmpty() -> {
            errors.println(
                "passvault-mcp accepts no positional or token arguments; pass $TOKEN_ENV via environment.",
            )
            2
        }
        else -> runAuthenticated(env, input, output, errors)
    }

    private fun runAuthenticated(
        env: Map<String, String>,
        input: InputStream,
        output: PrintStream,
        errors: PrintStream,
    ): Int {
        val rawToken = env[TOKEN_ENV]?.trim()
        if (rawToken.isNullOrEmpty()) {
            errors.println("Missing required $TOKEN_ENV environment variable.")
            return 4
        }
        val tokenChars = rawToken.toCharArray()
        val baseDir = env[HOME_OVERRIDE_ENV]?.takeIf { it.isNotBlank() }?.let(Path::of)
            ?: HeadlessVaultRuntime.defaultPassVaultDirectory()
        val runtime = HeadlessVaultRuntime(baseDirectory = baseDir)
        val shutdownHook = Thread {
            tokenChars.fill('\u0000')
            runCatching { runBlocking { runtime.closeAllBootstraps() } }
            runCatching { runtime.close() }
        }
        Runtime.getRuntime().addShutdownHook(shutdownHook)
        return try {
            val server = McpJsonRpcServer(
                runtime = runtime,
                tokenCharsProvider = { tokenChars },
                serverVersion = resolveServerVersion(),
            )
            runBlocking {
                try {
                    server.serve(input, output)
                } finally {
                    runtime.closeAllBootstraps()
                }
            }
            0
        } finally {
            runCatching { Runtime.getRuntime().removeShutdownHook(shutdownHook) }
            tokenChars.fill('\u0000')
            runtime.close()
        }
    }
}
