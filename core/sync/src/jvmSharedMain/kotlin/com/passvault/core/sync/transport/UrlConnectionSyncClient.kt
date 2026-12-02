package com.passvault.core.sync.transport

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class UrlConnectionSyncClient(private val maxResponseBytes: Int = 8 * 1024 * 1024) : SyncHttpClient {
    override suspend fun execute(request: SyncRequest): SyncResponse = withContext(Dispatchers.IO) {
        val connection = URI(request.url).toURL().openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 10_000
            connection.readTimeout = 30_000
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
            SyncResponse(status, connection.getHeaderField("ETag"), body,
                connection.getHeaderField("Dropbox-API-Result"))
        } finally {
            connection.disconnect()
        }
    }

    private fun readBounded(input: java.io.InputStream): ByteArray = input.use { stream ->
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
}
