package com.passvault.core.sync.transport

import com.passvault.core.sync.model.RedactedSyncValue

class SyncRequest(
    val url: String,
    val method: String,
    val headers: Map<String, String>,
    val body: ByteArray?,
) : RedactedSyncValue()
class SyncResponse(val status: Int, val etag: String?, val body: ByteArray, val apiResult: String? =
    null) : RedactedSyncValue()
fun interface SyncHttpClient { suspend fun execute(request: SyncRequest): SyncResponse }

class SelfHostedSyncTransport(
    endpoint: String,
    namespace: String,
    private val token: String,
    private val http: SyncHttpClient = platformHttpClient(),
) : SyncTransport {
    private val origin = endpoint.trimEnd('/')
    private val root = "$origin/v1/n/${opaque(namespace)}"

    init {
        require(origin.matches(Regex("https://[A-Za-z0-9.-]+(:[0-9]+)?|http://127\\.0\\.0\\.1(:[0-9]+)?")))
        require(token.isNotBlank() && token.all { it.code in 33..126 })
    }

    override suspend fun healthCheck() = listOf("healthz", "readyz").all {
        http.execute(SyncRequest("$origin/$it", "GET", emptyMap(), null)).status == 200
    }

    override suspend fun getManifest(deviceId: String): ManifestRead? {
        val response = request("heads/${opaque(deviceId)}")
        return if (response.status == 404) null else {
            check(response.status == 200)
            ManifestRead(response.body, checkedTag(response, response.body))
        }
    }

    override suspend fun putManifest(deviceId: String, bytes: ByteArray, ifMatchEtag: String?): String? {
        val condition = if (ifMatchEtag == null) {
            "If-None-Match" to "*"
        } else {
            require(STRONG_TAG.matches(ifMatchEtag))
            "If-Match" to ifMatchEtag
        }
        val response = request("heads/${opaque(deviceId)}", bytes, mapOf(condition))
        return if (response.status == 412) null else {
            check(response.status in setOf(200, 201))
            checkedTag(response, bytes)
        }
    }

    override suspend fun getObject(id: String): ByteArray? {
        require(HASH.matches(id))
        val response = request("objects/$id")
        return if (response.status == 404) null else {
            check(response.status == 200 && response.body.digest() == id)
            response.body
        }
    }

    override suspend fun putObject(id: String, bytes: ByteArray) {
        require(bytes.digest() == id)
        val response = request("objects/$id", bytes, mapOf("X-Content-SHA256" to id))
        check(response.status in setOf(200, 201))
        checkedTag(response, bytes)
    }

    override suspend fun listObjects(): List<String> = throw UnsupportedOperationException("Server has no object index")
    override suspend fun deleteObject(id: String): Unit = throw UnsupportedOperationException("Objects are immutable")

    private suspend fun request(path: String, body: ByteArray? = null, headers: Map<String, String> = emptyMap()) =
        http.execute(SyncRequest("$root/$path", if (body == null) "GET" else "PUT",
            headers + mapOf("Authorization" to "Bearer $token", "Content-Type" to "application/octet-stream"), body))

    private fun checkedTag(response: SyncResponse, bytes: ByteArray): String {
        val expected = "\"" + bytes.digest() + "\""
        check(expected == response.etag)
        return expected
    }

    private companion object {
        val HASH = Regex("[a-f0-9]{64}")
        val STRONG_TAG = Regex("\"[a-f0-9]{64}\"")
        fun opaque(value: String) = value.also { require(it.matches(Regex("[A-Za-z0-9_-]{16,128}"))) }
    }
}
