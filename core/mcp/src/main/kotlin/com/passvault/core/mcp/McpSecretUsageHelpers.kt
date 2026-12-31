package com.passvault.core.mcp

import com.passvault.core.devtools.env.FieldRef
import com.passvault.core.devtools.env.RuntimeEnvironment
import com.passvault.core.domain.model.CredentialId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.time.Duration
import java.util.Base64

/**
 * Safe secret-usage helpers allowing AI agents to inject secrets into commands, `0600` files,
 * and HTTPS requests without exposing plaintext secrets into the LLM transcript.
 */
internal object McpSecretUsageHelpers {
    private val PLACEHOLDER_REGEX = Regex("\\{\\{pv://([A-Za-z0-9_-]+)/([A-Za-z0-9_-]+)\\}\\}")
    private val ENV_REF_REGEX = Regex("pv://([A-Za-z0-9_-]+)/([A-Za-z0-9_-]+)")
    private val ALLOWED_HTTP_METHODS = setOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD")
    private const val MAX_OUTPUT_BYTES = 262_144
    private const val MAX_TIMEOUT_SECONDS = 60L
    private const val MAX_HTTP_TIMEOUT_SECONDS = 30L
    private const val MAX_REDIRECT_HOPS = 3
    private const val MAX_TEMPLATE_BYTES = 512 * 1024

    suspend fun runCommand(
        ctx: McpVaultCallContext,
        command: List<String>,
        envBindings: Map<String, String>,
        timeoutSeconds: Long,
        maxOutputBytes: Int,
    ): JsonObject {
        require(command.isNotEmpty() && Path.of(command.first()).isAbsolute) {
            "Command must use an absolute executable path"
        }
        require(envBindings.isNotEmpty() && envBindings.size <= 64) {
            "Provide 1..64 environment secret bindings"
        }
        val clampedTimeout = timeoutSeconds.coerceIn(1L, MAX_TIMEOUT_SECONDS)
        val clampedMaxBytes = maxOutputBytes.coerceIn(1, MAX_OUTPUT_BYTES)

        val resolvedSecrets = LinkedHashMap<String, CharArray>()
        val mappings = mutableListOf<String>()
        try {
            for ((envName, refText) in envBindings) {
                val (itemId, field) = parseShortRef(refText)
                val chars = resolveSecretChars(ctx, itemId, field)
                resolvedSecrets[envName] = chars
                mappings += "$envName=pv://${ctx.handle}/$itemId/$field"
            }
            val outputStream = ByteArrayOutputStream()
            val runtime = RuntimeEnvironment(
                resolve = { ref: FieldRef -> error("Unexpected unbatched resolve for ${ref.item}") },
                approve = { _, _ -> true },
                resolveInvocation = { _, _, _ ->
                    resolvedSecrets.mapValues { (_, chars) -> chars.copyOf() }
                },
            )
            val exitCode = withTimeout(clampedTimeout * 1_000L) {
                withContext(Dispatchers.IO) {
                    runtime.run(command, mappings, mask = true, output = outputStream)
                }
            }
            val rawBytes = outputStream.toByteArray()
            val truncated = rawBytes.size > clampedMaxBytes
            val bounded = if (truncated) rawBytes.copyOf(clampedMaxBytes) else rawBytes
            val scrubbed = scrubVariants(bounded.decodeToString(), resolvedSecrets.values)
            return buildJsonObject {
                put("exitCode", exitCode)
                put("output", scrubbed)
                put("truncated", truncated)
            }
        } finally {
            resolvedSecrets.values.forEach { it.fill('\u0000') }
        }
    }

    suspend fun renderFile(
        ctx: McpVaultCallContext,
        template: String,
        outputPathText: String,
        overwrite: Boolean,
    ): JsonObject {
        require(template.length <= MAX_TEMPLATE_BYTES) { "Template exceeds size limit" }
        val outputPath = Path.of(outputPathText).normalize()
        require(outputPath.isAbsolute) { "outputPath must be absolute" }
        val parent = requireNotNull(outputPath.parent) { "outputPath must have a parent directory" }
        check(!Files.isSymbolicLink(parent)) { "Target parent directory must not be a symbolic link" }
        check(!Files.isSymbolicLink(outputPath)) { "Target file must not be a symbolic link" }
        if (!overwrite && Files.exists(outputPath, LinkOption.NOFOLLOW_LINKS)) {
            throw IllegalArgumentException("Target file already exists and overwrite=false")
        }

        val resolvedSecrets = mutableListOf<CharArray>()
        var renderedBytes: ByteArray? = null
        try {
            var count = 0
            val rendered = renderPlaceholders(template, ctx, resolvedSecrets) { count++ }
            renderedBytes = rendered.encodeToByteArray()
            withContext(Dispatchers.IO) {
                Files.createDirectories(parent)
                val tmp = parent.resolve(".${outputPath.fileName}.pvtmp-${System.nanoTime()}")
                try {
                    Files.write(tmp, renderedBytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
                    hardenFile0600(tmp)
                    val moveOpts = if (overwrite) {
                        arrayOf(StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                    } else {
                        arrayOf(StandardCopyOption.ATOMIC_MOVE)
                    }
                    Files.move(tmp, outputPath, *moveOpts)
                    hardenFile0600(outputPath)
                } finally {
                    runCatching { Files.deleteIfExists(tmp) }
                }
            }
            return buildJsonObject {
                put("path", outputPath.toString())
                put("bytesWritten", renderedBytes.size)
                put("placeholdersResolved", count)
            }
        } finally {
            resolvedSecrets.forEach { it.fill('\u0000') }
            renderedBytes?.fill(0)
        }
    }

    @Suppress("LongParameterList")
    suspend fun httpRequest(
        ctx: McpVaultCallContext,
        method: String,
        url: String,
        headers: Map<String, String>,
        body: String?,
        timeoutSeconds: Long,
        maxResponseBytes: Int,
        followRedirects: Boolean,
        resolver: (String) -> Array<InetAddress> = InetAddress::getAllByName,
    ): JsonObject {
        val upperMethod = method.trim().uppercase()
        require(upperMethod in ALLOWED_HTTP_METHODS) { "Unsupported HTTP method: $upperMethod" }
        val clampedTimeout = timeoutSeconds.coerceIn(1L, MAX_HTTP_TIMEOUT_SECONDS)
        val clampedMaxBytes = maxResponseBytes.coerceIn(1, MAX_OUTPUT_BYTES)

        val resolvedSecrets = mutableListOf<CharArray>()
        return try {
            val renderedUrl = renderPlaceholders(url, ctx, resolvedSecrets) {}
            val renderedHeaders = headers.mapValues { (_, v) -> renderPlaceholders(v, ctx, resolvedSecrets) {} }
            val renderedBody = body?.let { renderPlaceholders(it, ctx, resolvedSecrets) {} }
            val client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(clampedTimeout))
                .build()
            val finalReply = sendWithValidatedRedirects(
                client = client,
                initialUrl = renderedUrl,
                method = upperMethod,
                headers = renderedHeaders,
                body = renderedBody,
                timeoutSeconds = clampedTimeout,
                followRedirects = followRedirects,
                resolver = resolver,
            )
            formatHttpResponse(finalReply, clampedMaxBytes, resolvedSecrets)
        } finally {
            resolvedSecrets.forEach { it.fill('\u0000') }
        }
    }

    @Suppress("LongParameterList")
    private suspend fun sendWithValidatedRedirects(
        client: HttpClient,
        initialUrl: String,
        method: String,
        headers: Map<String, String>,
        body: String?,
        timeoutSeconds: Long,
        followRedirects: Boolean,
        resolver: (String) -> Array<InetAddress>,
    ): HttpResponse<ByteArray> {
        var currentUri = validateHttpsUriAndAddresses(initialUrl, resolver)
        var currentMethod = method
        var currentBody = body
        var response: HttpResponse<ByteArray>? = null
        val maxHops = if (followRedirects) MAX_REDIRECT_HOPS else 0
        for (hop in 0..maxHops) {
            val request = buildHttpRequest(currentUri, currentMethod, headers, currentBody, timeoutSeconds)
            val reply = withContext(Dispatchers.IO) {
                client.send(request, HttpResponse.BodyHandlers.ofByteArray())
            }
            if (followRedirects && reply.statusCode() in setOf(301, 302, 303, 307, 308) && hop < maxHops) {
                val location = reply.headers().firstValue("location").orElse(null)
                    ?: throw IllegalArgumentException("Redirect missing Location header")
                currentUri = validateHttpsUriAndAddresses(currentUri.resolve(location).toString(), resolver)
                if (reply.statusCode() == 303) {
                    currentMethod = "GET"
                    currentBody = null
                }
            } else {
                response = reply
                break
            }
        }
        return requireNotNull(response)
    }

    private fun formatHttpResponse(
        finalReply: HttpResponse<ByteArray>,
        clampedMaxBytes: Int,
        resolvedSecrets: List<CharArray>,
    ): JsonObject {
        val rawBody = finalReply.body()
        val truncated = rawBody.size > clampedMaxBytes
        val bounded = if (truncated) rawBody.copyOf(clampedMaxBytes) else rawBody
        val scrubbedBody = scrubVariants(bounded.decodeToString(), resolvedSecrets)
        val scrubbedHeaders = buildJsonObject {
            finalReply.headers().map().forEach { (k, vals) ->
                put(k, scrubVariants(vals.joinToString(", "), resolvedSecrets))
            }
        }
        return buildJsonObject {
            put("status", finalReply.statusCode())
            put("headers", scrubbedHeaders)
            put("body", scrubbedBody)
            put("truncated", truncated)
        }
    }

    internal fun validateHttpsUriAndAddresses(
        rawUrl: String,
        resolver: (String) -> Array<InetAddress> = InetAddress::getAllByName,
    ): URI {
        val uri = URI(rawUrl)
        require(uri.scheme.equals("https", ignoreCase = true)) { "Only https:// URLs are allowed" }
        require(uri.userInfo == null) { "URL userInfo is forbidden" }
        val host = uri.host?.takeIf { it.isNotBlank() } ?: throw IllegalArgumentException("Missing HTTPS host")
        require(!host.equals("localhost", ignoreCase = true) && !host.endsWith(".localhost", ignoreCase = true)) {
            "Localhost targets are blocked"
        }
        val addresses = resolver(host)
        require(addresses.isNotEmpty()) { "Host did not resolve" }
        addresses.forEach { address ->
            require(!isRestrictedAddress(address)) { "Target resolves to a restricted network address" }
        }
        return uri
    }

    internal fun isRestrictedAddress(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress ||
            address.isLinkLocalAddress || address.isSiteLocalAddress || address.isMulticastAddress
        ) {
            return true
        }
        return when (address) {
            is Inet4Address -> isRestrictedIpv4(address.address)
            is Inet6Address -> isRestrictedIpv6(address.address)
            else -> true
        }
    }

    private fun isRestrictedIpv4(bytes: ByteArray): Boolean {
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        return b0 == 0 ||
            b0 == 10 ||
            b0 == 127 ||
            (b0 == 100 && b1 in 64..127) || // CGNAT 100.64.0.0/10
            (b0 == 169 && b1 == 254) || // Link-local & cloud metadata 169.254.0.0/16
            (b0 == 172 && b1 in 16..31) ||
            (b0 == 192 && b1 == 168) ||
            b0 >= 224
    }

    private fun isRestrictedIpv6(bytes: ByteArray): Boolean {
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        // Unique local (fc00::/7), link-local (fe80::/10), multicast (ff00::/8).
        val reservedPrefix = (b0 and 0xFE) == 0xFC || (b0 == 0xFE && (b1 and 0xC0) == 0x80) || b0 == 0xFF
        val isIpv4Mapped = (0..9).all { bytes[it] == 0.toByte() } &&
            bytes[10] == 0xFF.toByte() && bytes[11] == 0xFF.toByte()
        return reservedPrefix || (isIpv4Mapped && isRestrictedIpv4(bytes.copyOfRange(12, 16)))
    }

    private fun buildHttpRequest(
        uri: URI,
        method: String,
        headers: Map<String, String>,
        body: String?,
        timeoutSeconds: Long,
    ): HttpRequest {
        val builder = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(timeoutSeconds))
        headers.forEach { (k, v) ->
            require('\r' !in k && '\n' !in k && '\r' !in v && '\n' !in v) { "Invalid HTTP header" }
            if (!k.equals("host", ignoreCase = true) && !k.equals("content-length", ignoreCase = true)) {
                builder.header(k, v)
            }
        }
        val publisher = if (body == null) {
            HttpRequest.BodyPublishers.noBody()
        } else {
            HttpRequest.BodyPublishers.ofString(body, Charsets.UTF_8)
        }
        return builder.method(method, publisher).build()
    }

    private suspend fun renderPlaceholders(
        input: String,
        ctx: McpVaultCallContext,
        collected: MutableList<CharArray>,
        onResolved: () -> Unit,
    ): String {
        val matches = PLACEHOLDER_REGEX.findAll(input).toList()
        if (matches.isEmpty()) return input
        val sb = StringBuilder(input.length)
        var cursor = 0
        for (match in matches) {
            sb.append(input, cursor, match.range.first)
            val itemId = match.groupValues[1]
            val field = match.groupValues[2]
            val chars = resolveSecretChars(ctx, itemId, field)
            collected.add(chars)
            sb.append(chars)
            onResolved()
            cursor = match.range.last + 1
        }
        sb.append(input, cursor, input.length)
        return sb.toString()
    }

    private suspend fun resolveSecretChars(
        ctx: McpVaultCallContext,
        itemId: String,
        field: String,
    ): CharArray {
        val item = ctx.items.get(CredentialId(itemId))
            ?: throw IllegalArgumentException("Referenced item not found: $itemId")
        return try {
            if (ctx.policy.folderId != null && item.folder?.value != ctx.policy.folderId) {
                throw McpAuthException.FolderOutOfScope()
            }
            McpItemCodec.extractSecretField(item, field)
                ?: throw IllegalArgumentException("Referenced field not found: $field")
        } finally {
            item.clearSensitiveValues()
        }
    }

    private fun parseShortRef(ref: String): Pair<String, String> {
        val match = ENV_REF_REGEX.matchEntire(ref.trim())
            ?: throw IllegalArgumentException("Secret reference must match pv://<itemId>/<field>")
        return match.groupValues[1] to match.groupValues[2]
    }

    internal fun scrubVariants(text: String, secrets: Collection<CharArray>): String {
        var result = text
        for (chars in secrets) {
            if (chars.size < 3) continue
            val raw = chars.concatToString()
            val bytes = raw.encodeToByteArray()
            val variants = listOf(
                raw,
                Base64.getEncoder().encodeToString(bytes),
                Base64.getUrlEncoder().withoutPadding().encodeToString(bytes),
                URLEncoder.encode(raw, Charsets.UTF_8),
            )
            bytes.fill(0)
            for (variant in variants) {
                if (variant.length >= 3 && variant in result) {
                    result = result.replace(variant, "[REDACTED]")
                }
            }
        }
        return result
    }

    private fun hardenFile0600(path: Path) {
        Files.getFileAttributeView(path, PosixFileAttributeView::class.java)?.setPermissions(
            setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
        )
    }
}
