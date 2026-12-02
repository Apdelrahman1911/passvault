package com.passvault.core.sync.transport

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** JDK transport supporting extension methods such as WebDAV PROPFIND. */
class DesktopHttpClient(private val maxBytes: Int = 8 * 1024 * 1024) : SyncHttpClient {
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()

    init { require(maxBytes in 1 until Int.MAX_VALUE) }

    override suspend fun execute(request: SyncRequest): SyncResponse = withContext(Dispatchers.IO) {
        val publisher = request.body?.let(HttpRequest.BodyPublishers::ofByteArray)
            ?: HttpRequest.BodyPublishers.noBody()
        val builder = HttpRequest.newBuilder(URI.create(request.url)).timeout(Duration.ofSeconds(30))
        request.headers.forEach(builder::header)
        val response = client.send(builder.method(request.method, publisher).build(),
            HttpResponse.BodyHandlers.ofInputStream())
        val body = response.body().use { it.readNBytes(maxBytes + 1) }
        check(body.size <= maxBytes)
        SyncResponse(response.statusCode(), response.headers().firstValue("ETag").orElse(null), body,
            response.headers().firstValue("Dropbox-API-Result").orElse(null))
    }
}
