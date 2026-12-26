package com.passvault.core.sync.p2p

import com.passvault.core.crypto.CryptoEngine
import com.passvault.core.sync.model.RedactedSyncValue
import com.passvault.core.sync.transport.ManifestRead
import com.passvault.core.sync.transport.SyncTransport
import com.passvault.core.sync.transport.digest
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Socket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString

@Serializable
internal class Frame(val op: String, val id: String = "", val data: String? = null, val tag: String? = null,
    val ids: List<String> = emptyList()) : RedactedSyncValue()

/** Each socket takes ownership of a freshly approved pairing key. Close and pair again after I/O failure. */
class LanChannel(private val socket: Socket, private val crypto: CryptoEngine, private val key: ByteArray,
    private val authorized: () -> Boolean) : Closeable {
    private val input = DataInputStream(socket.getInputStream())
    private val output = DataOutputStream(socket.getOutputStream())
    private var sent = 0L
    private var received = 0L

    init { socket.soTimeout = 30_000 }

    internal suspend fun send(frame: Frame, direction: String) = withContext(Dispatchers.IO) {
        check(authorized() && sent < Long.MAX_VALUE)
        val plain = Json.encodeToString(frame).encodeToByteArray()
        try {
            require(plain.size < MAX - 64)
            val box = crypto.encrypt(plain, key, aad(direction, sent++)).getOrThrow()
            val bytes = try {
                box.nonce + box.ciphertext
            } finally {
                box.clear()
            }
            output.writeInt(bytes.size)
            output.write(bytes)
            output.flush()
        } finally {
            plain.fill(0)
        }
    }

    internal suspend fun receive(direction: String): Frame = withContext(Dispatchers.IO) {
        val size = input.readInt()
        require(size in 41..MAX && authorized() && received < Long.MAX_VALUE)
        val bytes = ByteArray(size).also(input::readFully)
        val plain = crypto.decrypt(bytes.copyOfRange(24, size), bytes.copyOfRange(0, 24), key,
            aad(direction, received++)).getOrThrow()
        try {
            check(authorized())
            Json.decodeFromString(plain.decodeToString())
        } finally {
            plain.fill(0)
        }
    }

    private fun aad(direction: String, seq: Long) = "passvault/lan/frame/v1/$direction/$seq".encodeToByteArray()

    override fun close() {
        key.fill(0)
        socket.close()
    }

    private companion object { const val MAX = 8 * 1024 * 1024 }
}

class LanSyncPeerTransport(private val channel: LanChannel) : SyncTransport {
    private val mutex = Mutex()
    private suspend fun rpc(frame: Frame) = mutex.withLock {
        channel.send(frame, "request")
        channel.receive("response")
    }

    override suspend fun getManifest(deviceId: String): ManifestRead? {
        val reply = rpc(Frame("head", deviceId))
        return reply.data?.let { ManifestRead(it.bytes(), requireNotNull(reply.tag)) }
    }

    override suspend fun putManifest(deviceId: String, bytes: ByteArray, ifMatchEtag: String?) =
        rpc(Frame("cas", deviceId, bytes.encoded(), ifMatchEtag)).tag

    override suspend fun getObject(id: String) = rpc(Frame("get",
        id)).data?.bytes()?.also { require(it.digest() == id) }
    override suspend fun putObject(id: String, bytes: ByteArray) {
        require(id == bytes.digest())
        rpc(Frame("put", id, bytes.encoded()))
    }
    override suspend fun listObjects() = rpc(Frame("list")).ids
    override suspend fun deleteObject(id: String) { rpc(Frame("delete", id)) }
    override suspend fun healthCheck() = rpc(Frame("health")).op == "ok"

    companion object {
        suspend fun serveOne(channel: LanChannel, store: SyncTransport) {
            val req = channel.receive("request")
            val reply = when (req.op) {
                "health" -> Frame(if (store.healthCheck()) "ok" else "unavailable")
                "head" -> store.getManifest(req.id)?.let { Frame("ok", data = it.bytes.encoded(), tag = it.etag) }
                    ?: Frame("missing")
                "cas" -> Frame("ok", tag = store.putManifest(req.id, requireNotNull(req.data).bytes(), req.tag))
                "get" -> Frame("ok", data = store.getObject(req.id)?.encoded())
                "put" -> { store.putObject(req.id, requireNotNull(req.data).bytes()); Frame("ok") }
                "list" -> Frame("ok", ids = store.listObjects())
                "delete" -> { store.deleteObject(req.id); Frame("ok") }
                else -> error("Unsupported LAN operation")
            }
            channel.send(reply, "response")
        }

        private fun ByteArray.encoded() = toByteString().base64()
        private fun String.bytes() = requireNotNull(decodeBase64()).toByteArray()
    }
}
