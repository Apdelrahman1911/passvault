package com.passvault.core.sync

import com.passvault.core.sync.transport.CloudKitAsset
import com.passvault.core.sync.transport.CloudKitPage
import com.passvault.core.sync.transport.CloudKitZoneBridge
import com.passvault.core.sync.transport.DropboxSyncTransport
import com.passvault.core.sync.transport.GoogleDriveSyncTransport
import com.passvault.core.sync.transport.ICloudSyncTransport
import com.passvault.core.sync.transport.ProviderAccessToken
import com.passvault.core.sync.transport.SyncRequest
import com.passvault.core.sync.transport.SyncResponse
import com.passvault.core.sync.transport.WebDavSyncTransport
import com.passvault.core.sync.transport.digest
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class ProviderContractTest {
    @Test fun dropboxUsesRevAndSeparatesAuthFailureFromCas() = runTest {
        val statuses = ArrayDeque(listOf(200, 409, 401))
        val transport = DropboxSyncTransport("vault", ProviderAccessToken { "test" }) { req ->
            assertEquals("https://content.dropboxapi.com/2/files/upload", req.url)
            val args = req.headers.getValue("Dropbox-API-Arg")
            assertTrue(args.contains("\"update\":\"abc\""))
            assertTrue(args.contains("\"autorename\":false"))
            val status = statuses.removeFirst()
            val body = if (status == 200) """{"rev":"def"}""" else """{"error_summary":"path/conflict/file/"}"""
            SyncResponse(status, null, body.encodeToByteArray())
        }
        assertEquals("def", transport.putManifest("bob", byteArrayOf(42), "abc"))
        assertNull(transport.putManifest("bob", byteArrayOf(43), "abc"))
        assertFails { transport.putManifest("bob", byteArrayOf(44), "abc") }
        Unit
    }

    @Test fun driveDeletesOnlyObjectsMatchingTheRequestedName() = runTest {
        val id = byteArrayOf(1).digest()
        val deleted = mutableListOf<String>()
        val drive = GoogleDriveSyncTransport("vault", ProviderAccessToken { "test" }, { req ->
            assertEquals("Bearer test", req.headers["Authorization"])
            if (req.method == "DELETE") {
                deleted += req.url
                SyncResponse(204, null, byteArrayOf())
            } else {
                val listing = """{"files":[{"name":"vault_obj_$id","id":"object"},{"name":"head","id":"head"}]}"""
                SyncResponse(200, null, listing.encodeToByteArray())
            }
        }, { "head" })
        drive.deleteObject(id)
        assertEquals(listOf("https://www.googleapis.com/drive/v3/files/object"), deleted)
    }

    @Test fun webDavProbesRealCasAndReadsDavMultistatus() = runTest {
        val files = mutableMapOf<String, ByteArray>()
        val transport = WebDavSyncTransport(URI("https://example.test/vault"), "Bearer test") { req ->
            val existing = files[req.url]
            val tag = existing?.let { "\"" + it.digest() + "\"" }
            when (req.method) {
                "MKCOL" -> SyncResponse(201, null, byteArrayOf())
                "GET" -> SyncResponse(if (existing == null) 404 else 200, tag, existing ?: byteArrayOf())
                "DELETE" -> { files.remove(req.url); SyncResponse(204, null, byteArrayOf()) }
                "PUT" -> handlePut(req, tag, files)
                "PROPFIND" -> {
                    assertEquals("1", req.headers["Depth"])
                    val hrefs = files.keys.joinToString("") { "<d:response><d:href>$it</d:href></d:response>" }
                    val xml = """<d:multistatus xmlns:d="DAV:">$hrefs</d:multistatus>"""
                    SyncResponse(207, null, xml.encodeToByteArray())
                }
                else -> error("Unexpected method")
            }
        }
        transport.initialize()
        val data = byteArrayOf(7)
        val first = assertNotNull(transport.putManifest("device", data, null))
        assertNull(transport.putManifest("device", data, null))
        assertNotNull(transport.putManifest("device", byteArrayOf(8), first))
        assertNull(transport.putManifest("device", data, first))
        transport.putObject(data.digest(), data)
        transport.putObject(data.digest(), data)
        assertEquals(listOf(data.digest()), transport.listObjects())
        transport.deleteObject(data.digest())
        assertNull(transport.getObject(data.digest()))
    }

    private fun handlePut(req: SyncRequest, tag: String?, files: MutableMap<String, ByteArray>): SyncResponse {
        val create = req.headers["If-None-Match"] == "*"
        val allowed = if (create) tag == null else req.headers["If-Match"] == tag
        return if (allowed) {
            val data = requireNotNull(req.body)
            files[req.url] = data
            SyncResponse(if (tag == null) 201 else 204, "\"" + data.digest() + "\"", byteArrayOf())
        } else SyncResponse(412, null, byteArrayOf())
    }

    @Test fun privateCloudKitZoneUsesChangeTags() = runTest {
        val files = mutableMapOf<String, CloudKitAsset>()
        var serial = 0
        val transport = ICloudSyncTransport(object : CloudKitZoneBridge {
            override suspend fun fetchAsset(recordName: String) = files[recordName]
            override suspend fun saveAsset(recordName: String, ciphertext: ByteArray, expectedTag: String?): String? {
                if (files[recordName]?.changeTag != expectedTag) return null
                val tag = (++serial).toString()
                files[recordName] = CloudKitAsset(ciphertext.copyOf(), tag)
                return tag
            }
            override suspend fun removeAsset(recordName: String) { files.remove(recordName) }
            override suspend fun listAssetNames(prefix: String, cursor: String?) =
                CloudKitPage(files.keys.filter { it.startsWith(prefix) }, null)
            override suspend fun zoneAvailable() = true
        })
        val data = byteArrayOf(4)
        assertNotNull(transport.putManifest("device", data, null))
        assertNull(transport.putManifest("device", data, null))
        transport.putObject(data.digest(), data)
        assertContentEquals(data, transport.getObject(data.digest()))
        assertEquals(listOf(data.digest()), transport.listObjects())
    }
}
