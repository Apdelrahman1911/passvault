package com.passvault.core.sync.transport

import java.net.URI
import java.util.UUID
import javax.xml.parsers.DocumentBuilderFactory
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class WebDavSyncTransport(
    folder: URI, private val authorization: String, private val client: SyncHttpClient,
) : SyncTransport {
    private val root = folder.toASCIIString().trimEnd('/')
    private val probeLock = Mutex()
    private var conditionalWrites = false

    init {
        require(folder.scheme == "https" && folder.host != null && folder.userInfo == null)
        require(folder.query == null && folder.fragment == null)
    }

    suspend fun initialize() {
        for (path in listOf("", "/heads", "/objects")) {
            val reply = request("MKCOL", path)
            check(reply.status == 201 || reply.status == 405)
        }
    }

    override suspend fun healthCheck() = request("PROPFIND", "", mapOf("Depth" to "0")).status == 207
    override suspend fun getManifest(deviceId: String): ManifestRead? {
        val reply = request("GET", head(deviceId))
        return if (reply.status == 404) null else {
            check(reply.status == 200)
            ManifestRead(reply.body, tag(reply.etag))
        }
    }

    override suspend fun putManifest(deviceId: String, bytes: ByteArray, ifMatchEtag: String?): String? {
        verifyConditionalWrites()
        val cas = if (ifMatchEtag == null) "If-None-Match" to "*" else "If-Match" to tag(ifMatchEtag)
        val reply = request("PUT", head(deviceId), mapOf(cas), bytes)
        return if (reply.status == 412) null else {
            check(reply.status in 200..204)
            tag(reply.etag)
        }
    }

    override suspend fun getObject(id: String): ByteArray? {
        val reply = request("GET", obj(id))
        return if (reply.status == 404) null else {
            check(reply.status == 200 && reply.body.digest() == id)
            reply.body
        }
    }

    override suspend fun putObject(id: String, bytes: ByteArray) {
        require(bytes.digest() == id)
        val reply = request("PUT", obj(id), mapOf("If-None-Match" to "*"), bytes)
        if (reply.status == 412) check(getObject(id) != null) else check(reply.status in 200..204)
    }

    override suspend fun deleteObject(id: String) {
        val reply = request("DELETE", obj(id))
        check(reply.status in 200..204 || reply.status == 404)
    }

    override suspend fun listObjects(): List<String> {
        val reply = request("PROPFIND", "/objects/", mapOf("Depth" to "1"))
        check(reply.status == 207)
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }
        val doc = factory.newDocumentBuilder().parse(reply.body.inputStream())
        val hrefs = doc.getElementsByTagNameNS("DAV:", "href")
        return (0 until hrefs.length).map { hrefs.item(it).textContent.substringAfterLast('/') }.filter(HASH::matches)
    }

    private suspend fun verifyConditionalWrites() = probeLock.withLock {
        if (!conditionalWrites) {
            val path = "/heads/probe_" + UUID.randomUUID()
            val create = mapOf("If-None-Match" to "*")
            val created = request("PUT", path, create, byteArrayOf(0))
            check(created.status == 201)
            try {
                val initial = tag(created.etag)
                check(request("PUT", path, create, byteArrayOf(1)).status == 412)
                val match = mapOf("If-Match" to initial)
                val next = request("PUT", path, match, byteArrayOf(1))
                check(next.status in 200..204 && tag(next.etag) != initial)
                check(request("PUT", path, match, byteArrayOf(2)).status == 412)
                conditionalWrites = true
            } finally {
                request("DELETE", path)
            }
        }
    }

    private suspend fun request(method: String, path: String, headers: Map<String, String> = emptyMap(),
        body: ByteArray? = null) = client.execute(SyncRequest(root + path, method,
            headers + ("Authorization" to authorization), body))

    private fun head(id: String) = "/heads/" + id.also { require(it.matches(Regex("[A-Za-z0-9_-]{1,128}"))) }
    private fun obj(id: String) = "/objects/" + id.also { require(HASH.matches(it)) }
    private fun tag(value: String?) = requireNotNull(value).also { require(it.matches(Regex("\"[!-!#-~]+\""))) }
    private companion object { val HASH = Regex("[a-f0-9]{64}") }
}
