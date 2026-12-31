package com.passvault.core.mcp

import java.nio.file.Files
import java.nio.file.Path

/** Supported AI coding & desktop MCP clients for ready-to-paste configuration generation. */
enum class McpClientPreset(val displayName: String, val configLocationHint: String) {
    CLAUDE_CODE("Claude Code", ".mcp.json / claude mcp add"),
    CLAUDE_DESKTOP("Claude Desktop", "claude_desktop_config.json"),
    CODEX("Codex", "~/.codex/config.toml"),
    ANTIGRAVITY("Antigravity", "mcp_config.json"),
    GEMINI_DESKTOP("Gemini Desktop", "settings.json"),
    CURSOR("Cursor", "~/.cursor/mcp.json"),
    GENERIC_JSON("Generic stdio JSON", "mcp.json"),
}

/**
 * Generates ready-to-paste MCP client configuration snippets pointing at the installed
 * `passvault-mcp` native launcher and using `PASSVAULT_MCP_TOKEN` via environment variable.
 */
object McpClientConfigGenerator {
    const val TOKEN_ENV_NAME = "PASSVAULT_MCP_TOKEN"
    private const val TOKEN_PLACEHOLDER = "<paste-your-passvault-mcp-token>"

    fun resolveExecutablePath(): String {
        val currentCmd = ProcessHandle.current().info().command().orElse(null)
        if (!currentCmd.isNullOrBlank()) {
            val currentPath = Path.of(currentCmd).toAbsolutePath().normalize()
            val parent = currentPath.parent
            if (parent != null) {
                val siblingName = if (isWindows()) "passvault-mcp.exe" else "passvault-mcp"
                val sibling = parent.resolve(siblingName)
                if (Files.isRegularFile(sibling)) return sibling.toString()
            }
        }
        return defaultExecutablePath()
    }

    fun defaultExecutablePath(): String = when {
        isWindows() -> "C:\\Program Files\\PassVault\\passvault-mcp.exe"
        isMacOs() -> "/Applications/PassVault.app/Contents/MacOS/passvault-mcp"
        else -> "/opt/passvault/bin/passvault-mcp"
    }

    fun generateSnippet(
        client: McpClientPreset,
        executablePath: String = resolveExecutablePath(),
    ): String = when (client) {
        McpClientPreset.CODEX -> buildTomlSnippet(executablePath)
        McpClientPreset.CLAUDE_CODE -> buildJsonSnippet(executablePath, rootKey = "mcpServers")
        McpClientPreset.CLAUDE_DESKTOP -> buildJsonSnippet(executablePath, rootKey = "mcpServers")
        McpClientPreset.ANTIGRAVITY -> buildJsonSnippet(executablePath, rootKey = "mcpServers")
        McpClientPreset.GEMINI_DESKTOP -> buildJsonSnippet(executablePath, rootKey = "mcpServers")
        McpClientPreset.CURSOR -> buildJsonSnippet(executablePath, rootKey = "mcpServers")
        McpClientPreset.GENERIC_JSON -> buildJsonSnippet(executablePath, rootKey = "mcpServers")
    }

    private fun buildJsonSnippet(executablePath: String, rootKey: String): String {
        val escaped = executablePath.replace("\\", "\\\\").replace("\"", "\\\"")
        return """
            {
              "$rootKey": {
                "passvault": {
                  "command": "$escaped",
                  "args": [],
                  "env": {
                    "$TOKEN_ENV_NAME": "$TOKEN_PLACEHOLDER"
                  }
                }
              }
            }
        """.trimIndent()
    }

    private fun buildTomlSnippet(executablePath: String): String {
        val escaped = executablePath.replace("\\", "\\\\").replace("\"", "\\\"")
        return """
            [mcp_servers.passvault]
            command = "$escaped"
            args = []

            [mcp_servers.passvault.env]
            $TOKEN_ENV_NAME = "$TOKEN_PLACEHOLDER"
        """.trimIndent()
    }

    private fun isWindows(): Boolean =
        System.getProperty("os.name").orEmpty().lowercase().contains("win")

    private fun isMacOs(): Boolean =
        System.getProperty("os.name").orEmpty().lowercase().contains("mac")
}
