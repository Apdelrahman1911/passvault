package com.passvault.core.sync.transport

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.util.Locale
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class UrlConnectionSyncClient(private val maxResponseBytes: Int = 8 * 1024 * 1024) : SyncHttpClient {
    override suspend fun execute(request: SyncRequest): SyncResponse = withContext(Dispatchers.IO) {
        if (request.method in STANDARD_HTTP_METHODS) {
            executeStandard(request)
        } else {
            executeExtendedMethod(request)
        }
    }

    private fun executeStandard(request: SyncRequest): SyncResponse {
        val connection = URI(request.url).toURL().openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.requestMethod = request.method
            request.headers.forEach(connection::setRequestProperty)
            request.body?.let {
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(it.size)
                connection.outputStream.use { out -> out.write(it) }
            }
            val status = connection.responseCode
            val input = if (status < 400) connection.inputStream else connection.errorStream
            val body = input?.let(::readBounded) ?: ByteArray(0)
            return SyncResponse(
                status,
                connection.getHeaderField("ETag"),
                body,
                connection.getHeaderField("Dropbox-API-Result"),
            )
        } finally {
            connection.disconnect()
        }
    }

    private fun executeExtendedMethod(request: SyncRequest): SyncResponse {
        require(HTTP_METHOD_PATTERN.matches(request.method)) { "Invalid HTTP method" }
        val uri = URI(request.url)
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        require(scheme == "https" || scheme == "http") { "Unsupported sync scheme" }
        val host = requireNotNull(uri.host) { "Missing sync host" }
        require(uri.userInfo == null) { "URL userInfo is forbidden" }
        val defaultPort = if (scheme == "https") 443 else 80
        val port = if (uri.port > 0) uri.port else defaultPort
        val hostHeader = if (port == defaultPort) host else "$host:$port"
        val target = buildRequestTarget(uri)
        val headerBytes = buildRequestHeaders(request, hostHeader, target)

        val socket = openSocket(scheme == "https", host, port)
        return socket.use { conn ->
            val out = conn.getOutputStream()
            out.write(headerBytes)
            request.body?.let { out.write(it) }
            out.flush()
            readHttpResponse(BufferedInputStream(conn.getInputStream()))
        }
    }

    private fun openSocket(tls: Boolean, host: String, port: Int): Socket {
        val rawSocket = Socket()
        var transferred = false
        try {
            rawSocket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
            rawSocket.soTimeout = READ_TIMEOUT_MS
            val socket = if (tls) {
                val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
                (factory.createSocket(rawSocket, host, port, true) as SSLSocket).apply {
                    soTimeout = READ_TIMEOUT_MS
                    sslParameters = sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                    startHandshake()
                }
            } else {
                rawSocket
            }
            transferred = true
            return socket
        } finally {
            if (!transferred) runCatching { rawSocket.close() }
        }
    }

    private fun buildRequestTarget(uri: URI): String {
        val rawPath = uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/"
        val target = if (uri.rawQuery != null) "$rawPath?${uri.rawQuery}" else rawPath
        require('\r' !in target && '\n' !in target && ' ' !in target) { "Invalid HTTP request target" }
        return target
    }

    private fun buildRequestHeaders(request: SyncRequest, hostHeader: String, target: String): ByteArray {
        val headerBuilder = StringBuilder()
            .append(request.method).append(' ').append(target).append(" HTTP/1.1\r\n")
            .append("Host: ").append(hostHeader).append("\r\n")
            .append("Connection: close\r\n")
        for ((name, value) in request.headers) {
            require(HEADER_NAME_PATTERN.matches(name)) { "Invalid HTTP header name" }
            require('\r' !in value && '\n' !in value && '\u0000' !in value) { "Invalid HTTP header value" }
            if (name.lowercase(Locale.ROOT) in MANAGED_HEADERS) continue
            headerBuilder.append(name).append(": ").append(value).append("\r\n")
        }
        request.body?.let { body ->
            headerBuilder.append("Content-Length: ").append(body.size).append("\r\n")
        }
        headerBuilder.append("\r\n")
        return headerBuilder.toString().encodeToByteArray()
    }

    private fun readHttpResponse(input: BufferedInputStream): SyncResponse {
        var statusLine = readHeaderLine(input)
        var status = parseStatusCode(statusLine)
        var headers = readResponseHeaders(input)
        // Skip 1xx informational responses (e.g. 100 Continue) before the final status.
        var informational = 0
        while (status in 100..199 && status != 101) {
            check(++informational <= MAX_INFORMATIONAL_RESPONSES) { "Too many 1xx responses" }
            statusLine = readHeaderLine(input)
            status = parseStatusCode(statusLine)
            headers = readResponseHeaders(input)
        }
        val body = readResponseBody(input, status, headers)
        return SyncResponse(
            status = status,
            etag = headers["etag"],
            body = body,
            providerMetadata = headers["dropbox-api-result"],
        )
    }

    private fun readResponseHeaders(input: BufferedInputStream): Map<String, String> {
        val headers = LinkedHashMap<String, String>()
        var headerCount = 0
        var totalBytes = 0
        while (true) {
            val line = readHeaderLine(input)
            if (line.isEmpty()) break
            check(++headerCount <= MAX_RESPONSE_HEADERS) { "Too many HTTP response headers" }
            totalBytes += line.length + 2
            check(totalBytes <= MAX_RESPONSE_HEADER_BYTES) { "HTTP response headers exceed limit" }
            val colon = line.indexOf(':')
            require(colon > 0) { "Malformed HTTP response header" }
            val name = line.substring(0, colon).trim().lowercase(Locale.ROOT)
            val value = line.substring(colon + 1).trim()
            headers[name] = value
        }
        return headers
    }

    private fun readResponseBody(
        input: BufferedInputStream,
        status: Int,
        headers: Map<String, String>,
    ): ByteArray {
        val transferEncoding = headers["transfer-encoding"]?.lowercase(Locale.ROOT)
        val contentLength = headers["content-length"]
        return when {
            status == 204 || status == 304 || status in 100..199 -> ByteArray(0)
            transferEncoding != null && "chunked" in transferEncoding -> readChunkedBody(input)
            contentLength != null -> {
                val length = contentLength.toIntOrNull()
                    ?: throw IllegalArgumentException("Invalid Content-Length")
                require(length in 0..maxResponseBytes) { "Sync response exceeds limit" }
                readExact(input, length)
            }
            else -> readBounded(input)
        }
    }

    private fun readChunkedBody(input: BufferedInputStream): ByteArray {
        val output = ByteArrayOutputStream()
        while (true) {
            val sizeToken = readHeaderLine(input).substringBefore(';').trim()
            val chunkSize = sizeToken.toIntOrNull(16) ?: throw IllegalArgumentException("Invalid chunk size")
            require(chunkSize >= 0) { "Negative chunk size" }
            if (chunkSize == 0) {
                drainChunkTrailers(input)
                return output.toByteArray()
            }
            check(chunkSize <= maxResponseBytes - output.size()) { "Sync response exceeds limit" }
            output.write(readExact(input, chunkSize))
            val cr = input.read()
            val lf = input.read()
            require(cr == '\r'.code && lf == '\n'.code) { "Malformed chunk terminator" }
        }
    }

    private fun drainChunkTrailers(input: BufferedInputStream) {
        var trailerCount = 0
        var trailerBytes = 0
        var line = readHeaderLine(input)
        while (line.isNotEmpty()) {
            check(++trailerCount <= MAX_RESPONSE_HEADERS) { "Too many HTTP trailer headers" }
            trailerBytes += line.length + 2
            check(trailerBytes <= MAX_RESPONSE_HEADER_BYTES) { "HTTP trailer headers exceed limit" }
            line = readHeaderLine(input)
        }
    }

    private fun readExact(input: InputStream, length: Int): ByteArray {
        val buffer = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(buffer, offset, length - offset)
            if (read < 0) throw EOFException("Truncated HTTP response body")
            offset += read
        }
        return buffer
    }

    private fun readHeaderLine(input: InputStream): String {
        val out = ByteArrayOutputStream()
        var previous = -1
        while (true) {
            val next = input.read()
            if (next < 0) throw EOFException("Unexpected EOF reading HTTP header")
            if (previous == '\r'.code && next == '\n'.code) {
                val raw = out.toByteArray()
                return String(raw, 0, raw.size - 1, Charsets.ISO_8859_1)
            }
            check(out.size() < MAX_HEADER_LINE_BYTES) { "HTTP header line exceeds limit" }
            out.write(next)
            previous = next
        }
    }

    private fun parseStatusCode(statusLine: String): Int {
        val parts = statusLine.split(' ')
        require(parts.size >= 2 && parts[0].startsWith("HTTP/1.")) { "Malformed HTTP status line" }
        val status = parts[1].toIntOrNull() ?: throw IllegalArgumentException("Invalid HTTP status code")
        require(status in 100..599) { "HTTP status out of range" }
        return status
    }

    private fun readBounded(input: InputStream): ByteArray = input.use { stream ->
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var count = stream.read(buffer)
        while (count >= 0) {
            check(count <= maxResponseBytes - output.size()) { "Sync response exceeds limit" }
            output.write(buffer, 0, count)
            count = stream.read(buffer)
        }
        output.toByteArray()
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 10_000
        const val READ_TIMEOUT_MS = 30_000
        const val MAX_HEADER_LINE_BYTES = 8_192
        const val MAX_RESPONSE_HEADERS = 256
        const val MAX_RESPONSE_HEADER_BYTES = 65_536
        const val MAX_INFORMATIONAL_RESPONSES = 4
        val STANDARD_HTTP_METHODS = setOf("GET", "POST", "HEAD", "OPTIONS", "PUT", "DELETE", "TRACE")
        val MANAGED_HEADERS = setOf("host", "connection", "content-length", "transfer-encoding")
        val HTTP_METHOD_PATTERN = Regex("[A-Z]{1,16}")
        val HEADER_NAME_PATTERN = Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+")
    }
}
