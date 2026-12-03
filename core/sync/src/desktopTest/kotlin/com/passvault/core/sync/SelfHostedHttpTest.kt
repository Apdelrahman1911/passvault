package com.passvault.core.sync

import com.passvault.core.sync.transport.SelfHostedSyncTransport
import com.passvault.core.sync.transport.UrlConnectionSyncClient
import com.passvault.core.sync.transport.digest
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class SelfHostedHttpTest {
    @Test fun realHttpContentAddressesAndConditionalWrites() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val storage = mutableMapOf<String, ByteArray>()
        val namespace = "namespace_0123456789"
        server.createContext("/") { request ->
            request.use {
                val path = it.requestURI.path
                when {
                    path == "/healthz" || path == "/readyz" -> it.reply(200)
                    it.requestHeaders.getFirst("Authorization") != "Bearer unit-test" -> it.reply(401)
                    !path.startsWith("/v1/n/$namespace/") -> it.reply(404)
                    it.requestMethod == "GET" -> storage[path]?.let { bytes -> it.reply(200, bytes, bytes) }
                        ?: it.reply(404)
                    else -> put(it, storage)
                }
            }
        }
        server.start()
        try {
            val transport = SelfHostedSyncTransport("http://127.0.0.1:${server.address.port}", namespace,
                "unit-test", UrlConnectionSyncClient())
            assertTrue(transport.healthCheck())
            val device = "device_0123456789"
            val first = byteArrayOf(42)
            assertNull(transport.getManifest(device))
            val tag = assertNotNull(transport.putManifest(device, first, null))
            assertEquals(tag, transport.getManifest(device)?.etag)
            assertNull(transport.putManifest(device, first, null))
            val second = byteArrayOf(43)
            assertNotNull(transport.putManifest(device, second, tag))
            assertNull(transport.putManifest(device, first, tag))
            val latest = assertNotNull(transport.getManifest(device))
            assertNotNull(transport.putManifest(device, first, latest.etag))
            transport.putObject(first.digest(), first)
            assertContentEquals(first, transport.getObject(first.digest()))
        } finally {
            server.stop(0)
        }
    }

    private fun put(request: HttpExchange, storage: MutableMap<String, ByteArray>) {
        val path = request.requestURI.path
        val bytes = request.requestBody.readBytes()
        val previous = storage[path]
        val allowed = when {
            "/objects/" in path -> request.requestHeaders.getFirst("X-Content-SHA256") == bytes.digest()
            previous == null -> request.requestHeaders.getFirst("If-None-Match") == "*"
            else -> request.requestHeaders.getFirst("If-Match") == "\"" + previous.digest() + "\""
        }
        if (allowed) {
            storage[path] = bytes
            request.reply(if (previous == null) 201 else 200, etagOf = bytes)
        } else {
            request.reply(412)
        }
    }

    private fun HttpExchange.reply(status: Int, body: ByteArray = ByteArray(0), etagOf: ByteArray? = null) {
        etagOf?.let { responseHeaders.set("ETag", "\"" + it.digest() + "\"") }
        sendResponseHeaders(status, body.size.toLong())
        responseBody.write(body)
    }
}
