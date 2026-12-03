package com.passvault.core.sync.transport

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** Reserved head file IDs must be shared in authenticated vault bootstrap metadata before the first CAS. */
class GoogleDriveSyncTransport(namespace: String, private val access: ProviderAccessToken,
    private val client: SyncHttpClient, private val reservedHeadId: (String) -> String) : CloudSyncProviderAdapter {
    private val prefix = segment(namespace) + "_"
    private val probeLock = Mutex()
    private var conditionalWrites = false

    override suspend fun getManifest(deviceId: String): ManifestRead? {
        val result = readFile(segment(reservedHeadId(deviceId))) ?: return null
        return ManifestRead(result.body, strongTag(result.etag))
    }

    override suspend fun putManifest(deviceId: String, bytes: ByteArray, ifMatchEtag: String?): String? {
        verifyConditionalWrites()
        val fileId = segment(reservedHeadId(deviceId))
        val result = if (ifMatchEtag == null) {
            create(prefix + "head_" + segment(deviceId), bytes, fileId)
        } else {
            request("$UPLOAD/$fileId?uploadType=media", "PATCH", bytes,
                mapOf("If-Match" to strongTag(ifMatchEtag), "Content-Type" to "application/octet-stream"))
        }
        if (result.status == 412 || (ifMatchEtag == null && result.status == 409)) return null
        check(result.status in 200..299)
        // Media responses can omit ETag. Re-read and match content before returning the provider's version.
        val stored = requireNotNull(getManifest(deviceId))
        return stored.etag.takeIf { stored.bytes.contentEquals(bytes) }
    }

    override suspend fun getObject(id: String): ByteArray? {
        val name = objectName(id)
        for (entry in files(name)) {
            val bytes = readFile(entry.first)?.body ?: continue
            require(bytes.digest() == id)
            return bytes
        }
        return null
    }

    override suspend fun putObject(id: String, bytes: ByteArray) {
        require(bytes.digest() == id)
        if (getObject(id) == null) check(create(objectName(id), bytes, null).status in 200..299)
    }

    override suspend fun deleteObject(id: String) {
        for ((file, _) in files(objectName(id))) {
            val reply = request("$API/${segment(file)}", "DELETE")
            check(reply.status == 204 || reply.status == 404)
        }
    }

    override suspend fun listObjects() = files(null).map { it.second }.filter { it.startsWith(prefix + "obj_") }
        .map { it.removePrefix(prefix + "obj_") }.filter(HASH::matches).distinct()

    override suspend fun healthCheck() = request("$API?spaces=appDataFolder&pageSize=1&fields=files(id)").status == 200

    private suspend fun verifyConditionalWrites() = probeLock.withLock {
        if (!conditionalWrites) {
            val created = create(prefix + "cas_probe", byteArrayOf(0), null)
            check(created.status in 200..299)
            val id = segment(Json.parseToJsonElement(created.body.decodeToString()).jsonObject
                .getValue("id").jsonPrimitive.content)
            try {
                val tag = strongTag(requireNotNull(readFile(id)).etag)
                val url = "$UPLOAD/$id?uploadType=media"
                val headers = mapOf("Content-Type" to "application/octet-stream")
                val stale = request(url, "PATCH", byteArrayOf(1), headers + ("If-Match" to "\"pv-stale-probe\""))
                check(stale.status == 412) { "Drive account lacks conditional media updates" }
                val updated = request(url, "PATCH", byteArrayOf(1), headers + ("If-Match" to tag))
                check(updated.status in 200..299)
                check(strongTag(requireNotNull(readFile(id)).etag) != tag)
                conditionalWrites = true
            } finally {
                request("$API/$id", "DELETE")
            }
        }
    }

    private suspend fun files(name: String?): List<Pair<String, String>> {
        val entries = mutableListOf<Pair<String, String>>()
        val visited = mutableSetOf<String>()
        var token: String? = null
        do {
            val query = name?.let { "&q=name%3D%27$it%27" }.orEmpty()
            val page = token?.let { "&pageToken=" + encode(it) }.orEmpty()
            val reply = request("$API?spaces=appDataFolder&fields=nextPageToken,files(id,name)$query$page")
            check(reply.status == 200)
            val json = Json.parseToJsonElement(reply.body.decodeToString()).jsonObject
            entries += json.getValue("files").jsonArray.map {
                val obj = it.jsonObject
                obj.getValue("id").jsonPrimitive.content to obj.getValue("name").jsonPrimitive.content
            }
            token = json["nextPageToken"]?.jsonPrimitive?.content?.also { check(visited.add(it)) }
        } while (token != null)
        return entries.filter { name == null || it.second == name }
    }

    private suspend fun readFile(id: String): SyncResponse? {
        val reply = request("$API/${segment(id)}?alt=media")
        return if (reply.status == 404) null else reply.also { check(it.status == 200) }
    }

    private suspend fun create(name: String, bytes: ByteArray, id: String?): SyncResponse {
        val metadata = buildJsonObject {
            put("name", name)
            if (id != null) put("id", id)
            putJsonArray("parents") { add("appDataFolder") }
        }
        val boundary = "pv" + bytes.digest()
        val header = "--$boundary\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n$metadata\r\n" +
            "--$boundary\r\nContent-Type: application/octet-stream\r\n\r\n"
        val body = header.encodeToByteArray() + bytes + "\r\n--$boundary--\r\n".encodeToByteArray()
        return request("$UPLOAD?uploadType=multipart", "POST", body,
            mapOf("Content-Type" to "multipart/related; boundary=$boundary"))
    }

    private suspend fun request(url: String, method: String = "GET", body: ByteArray? = null,
        headers: Map<String, String> = emptyMap()) = client.execute(SyncRequest(url, method,
            headers + ("Authorization" to "Bearer ${access.current()}"), body))

    private fun encode(value: String) = value.encodeToByteArray().joinToString("") {
        "%" + (it.toInt() and 255).toString(16).padStart(2, '0')
    }
    private fun strongTag(value: String?) = requireNotNull(value).also { require(it.matches(Regex("\"[!-!#-~]+\""))) }
    private fun segment(id: String) = id.also { require(it.matches(Regex("[a-zA-Z0-9_-]{1,256}"))) }
    private fun objectName(id: String) = prefix + "obj_" + id.also { require(HASH.matches(it)) }

    private companion object {
        const val API = "https://www.googleapis.com/drive/v3/files"
        const val UPLOAD = "https://www.googleapis.com/upload/drive/v3/files"
        val HASH = Regex("[a-f0-9]{64}")
    }
}
