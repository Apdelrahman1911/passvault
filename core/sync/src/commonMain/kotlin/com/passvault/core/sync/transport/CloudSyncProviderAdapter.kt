package com.passvault.core.sync.transport

import com.passvault.core.sync.model.RedactedSyncValue

/** OAuth access token is fetched per request so the host owns refresh and platform credential storage. */
fun interface ProviderAccessToken { suspend fun current(): String }

interface CloudSyncProviderAdapter : SyncTransport

class CloudKitAsset(val ciphertext: ByteArray, val changeTag: String) : RedactedSyncValue()
class CloudKitPage(val recordNames: List<String>, val cursor: String?) : RedactedSyncValue()

/** Bind one bridge to one account's private database and one vault-specific zone.
 * saveAsset uses CKModifyRecordsOperation with ifServerRecordUnchanged. Null expectedTag means create only.
 * Return null only for serverRecordChanged, and propagate network, permission and quota errors.
 */
interface CloudKitZoneBridge {
    suspend fun fetchAsset(recordName: String): CloudKitAsset?
    suspend fun saveAsset(recordName: String, ciphertext: ByteArray, expectedTag: String?): String?
    suspend fun removeAsset(recordName: String)
    suspend fun listAssetNames(prefix: String, cursor: String?): CloudKitPage
    suspend fun zoneAvailable(): Boolean
}

class ICloudSyncTransport(private val bridge: CloudKitZoneBridge) : CloudSyncProviderAdapter {
    override suspend fun getManifest(deviceId: String) =
        bridge.fetchAsset(head(deviceId))?.let { ManifestRead(it.ciphertext, it.changeTag) }

    override suspend fun putManifest(deviceId: String, bytes: ByteArray, ifMatchEtag: String?) =
        bridge.saveAsset(head(deviceId), bytes, ifMatchEtag)

    override suspend fun getObject(id: String) =
        bridge.fetchAsset(obj(id))?.ciphertext?.also { require(it.digest() == id) }

    override suspend fun putObject(id: String, bytes: ByteArray) {
        require(bytes.digest() == id)
        if (bridge.saveAsset(obj(id), bytes, null) == null) check(getObject(id) != null)
    }

    override suspend fun deleteObject(id: String) = bridge.removeAsset(obj(id))

    override suspend fun listObjects(): List<String> {
        val result = mutableSetOf<String>()
        val visited = mutableSetOf<String>()
        var cursor: String? = null
        do {
            val page = bridge.listAssetNames("obj_", cursor)
            result += page.recordNames.filter { it.startsWith("obj_") }.map { it.removePrefix("obj_") }
                .filter(HASH::matches)
            cursor = page.cursor?.also { check(visited.add(it)) }
        } while (cursor != null)
        return result.sorted()
    }

    override suspend fun healthCheck() = bridge.zoneAvailable()
    private fun obj(id: String) = "obj_" + id.also { require(HASH.matches(it)) }
    private fun head(id: String) = "head_" + id.also { require(it.matches(Regex("[a-zA-Z0-9_-]{1,128}"))) }
    private companion object { val HASH = Regex("[a-f0-9]{64}") }
}
