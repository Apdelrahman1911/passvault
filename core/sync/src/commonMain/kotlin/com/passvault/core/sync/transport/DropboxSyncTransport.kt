package com.passvault.core.sync.transport

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class DropboxSyncTransport(namespace: String, private val access: ProviderAccessToken,
    private val client: SyncHttpClient) : CloudSyncProviderAdapter {
    private val root = "/" + opaque(namespace)

    override suspend fun getManifest(deviceId: String): ManifestRead? {
        val response = download("$root/heads/" + opaque(deviceId)) ?: return null
        val meta = Json.parseToJsonElement(requireNotNull(response.apiResult)).jsonObject
        return ManifestRead(response.body, meta.getValue("rev").jsonPrimitive.content)
    }

    override suspend fun putManifest(deviceId: String, bytes: ByteArray, ifMatchEtag: String?): String? {
        val response = upload("$root/heads/" + opaque(deviceId), bytes, ifMatchEtag)
        return if (response.problem("path/conflict")) null else {
            check(response.status == 200)
            response.json().getValue("rev").jsonPrimitive.content
        }
    }

    override suspend fun getObject(id: String): ByteArray? =
        download(objectPath(id))?.body?.also { require(it.digest() == id) }

    override suspend fun putObject(id: String, bytes: ByteArray) {
        require(bytes.digest() == id)
        val response = upload(objectPath(id), bytes, null)
        if (response.problem("path/conflict")) check(getObject(id) != null) else check(response.status == 200)
    }

    override suspend fun deleteObject(id: String) {
        val response = rpc("delete_v2", pathArg(objectPath(id)))
        check(response.status == 200 || response.problem("path_lookup/not_found"))
    }

    override suspend fun listObjects(): List<String> {
        val objects = mutableListOf<String>()
        val visited = mutableSetOf<String>()
        var response = rpc("list_folder", pathArg("$root/objects"))
        if (response.problem("path/not_found")) return objects
        while (true) {
            check(response.status == 200)
            val page = response.json()
            objects += page.getValue("entries").jsonArray.map { it.jsonObject.getValue("name").jsonPrimitive.content }
                .filter(HASH::matches)
            if (!page.getValue("has_more").jsonPrimitive.boolean) return objects
            val cursor = page.getValue("cursor").jsonPrimitive.content
            check(visited.add(cursor))
            response = rpc("list_folder/continue", buildJsonObject { put("cursor", cursor) })
        }
    }

    override suspend fun healthCheck(): Boolean = rpc("list_folder", pathArg("")).status == 200

    private suspend fun rpc(route: String, args: JsonObject) = client.execute(SyncRequest(
        "https://api.dropboxapi.com/2/files/$route", "POST", mapOf("Authorization" to "Bearer ${access.current()}",
            "Content-Type" to "application/json"), args.toString().encodeToByteArray()))

    private suspend fun download(path: String): SyncResponse? {
        val response = content("download", pathArg(path), null)
        return if (response.problem("path/not_found")) null else response.also { check(it.status == 200) }
    }

    private suspend fun upload(path: String, bytes: ByteArray, rev: String?): SyncResponse {
        val args = buildJsonObject {
            put("path", path)
            put("mode", if (rev == null) JsonPrimitive("add") else buildJsonObject { put(".tag",
                "update"); put("update", rev) })
            put("autorename", false)
            put("strict_conflict", true)
        }
        return content("upload", args, bytes)
    }

    private suspend fun content(route: String, args: JsonObject, bytes: ByteArray?): SyncResponse {
        val headers = mutableMapOf("Authorization" to "Bearer ${access.current()}",
            "Dropbox-API-Arg" to args.toString())
        if (bytes != null) headers["Content-Type"] = "application/octet-stream"
        return client.execute(SyncRequest("https://content.dropboxapi.com/2/files/$route", "POST", headers, bytes))
    }

    private fun SyncResponse.json() = Json.parseToJsonElement(body.decodeToString()).jsonObject
    private fun SyncResponse.problem(prefix: String) =
        status == 409 && json()["error_summary"]?.jsonPrimitive?.content?.let {
            it == prefix || it.startsWith("$prefix/")
        } == true
    private fun pathArg(path: String) = buildJsonObject { put("path", path) }
    private fun objectPath(id: String) = "$root/objects/" + id.also { require(HASH.matches(it)) }
    private fun opaque(id: String) = id.also { require(it.matches(Regex("[A-Za-z0-9_-]{1,128}"))) }
    private companion object { val HASH = Regex("[a-f0-9]{64}") }
}
