package com.passvault.core.sync.p2p

import java.net.DatagramPacket
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okio.Buffer

/** DNS-SD over IPv4 mDNS. Run once per chosen local interface; discovery results are untrusted. */
class MulticastLanDiscovery(private val network: NetworkInterface) : LanPeerDiscovery {
    private val group = InetSocketAddress("224.0.0.251", 5353)

    override suspend fun discover(): List<String> = withContext(Dispatchers.IO) {
        socket().use { multicast ->
            val query = Buffer().header(0, 1, 0).name(SERVICE).writeShort(12).writeShort(1).readByteArray()
            multicast.send(DatagramPacket(query, query.size, group))
            val peers = mutableSetOf<String>()
            val start = System.nanoTime()
            while ((System.nanoTime() - start) / 1_000_000 < 1200) {
                val packet = receive(multicast) ?: continue
                if (packet.address.isSiteLocalAddress || packet.address.isLinkLocalAddress ||
                    packet.address.isLoopbackAddress) {
                    val port = servicePort(packet.data.copyOf(packet.length))
                    if (port != null) peers += "${packet.address.hostAddress}:$port"
                }
            }
            peers.sorted()
        }
    }

    /** Advertise the ephemeral instance on the interface bound to the accepting TCP listener. */
    suspend fun announce(nonce: String, port: Int) = withContext(Dispatchers.IO) {
        require(nonce.matches(Regex("[0-9a-f]{32}")) && port in 1..65535)
        val instance = "$nonce.$SERVICE"
        val srv = Buffer().writeShort(0).writeShort(0).writeShort(port).name("$nonce.local")
        val response = Buffer().header(0x8400, 0, 2)
            .record(SERVICE, 12, Buffer().name(instance))
            .record(instance, 33, srv).readByteArray()
        socket().use { it.send(DatagramPacket(response, response.size, group)) }
    }

    private fun socket() = MulticastSocket(null).apply {
        reuseAddress = true
        bind(InetSocketAddress(5353))
        networkInterface = network
        timeToLive = 255
        soTimeout = 150
        joinGroup(group, network)
    }

    private fun receive(socket: MulticastSocket): DatagramPacket? {
        val packet = DatagramPacket(ByteArray(1500), 1500)
        return try { socket.receive(packet); packet } catch (_: SocketTimeoutException) { null }
    }

    // Parse the two uncompressed records emitted by announce. Ignore other mDNS traffic.
    private fun servicePort(bytes: ByteArray): Int? {
        val expected = Buffer().header(0x8400, 0, 2).name(SERVICE).writeShort(12).writeShort(1)
            .writeInt(30).readByteArray()
        val instance = instanceName(bytes, expected) ?: return null
        val full = "$instance.$SERVICE"
        val prefix = Buffer().header(0x8400, 0, 2).record(SERVICE, 12, Buffer().name(full))
            .name(full).writeShort(33).writeShort(1).writeInt(30).readByteArray()
        val index = prefix.size + 6
        return if (bytes.size >= index + 2 && prefix.indices.all { bytes[it] == prefix[it] }) {
            (((bytes[index].toInt() and 255) shl 8) or (bytes[index + 1].toInt() and 255)).takeIf { it > 0 }
        } else null
    }

    private fun instanceName(bytes: ByteArray, expected: ByteArray): String? {
        val valid = bytes.size > expected.size + 35 && expected.indices.all { bytes[it] == expected[it] }
        if (!valid) return null
        val offset = expected.size + 2
        val instance = bytes.copyOfRange(offset + 1, offset + 33).decodeToString()
        return instance.takeIf { bytes[offset].toInt() == 32 && it.matches(Regex("[0-9a-f]{32}")) }
    }

    private fun Buffer.header(flags: Int, questions: Int, answers: Int) =
        writeShort(0).writeShort(flags).writeShort(questions).writeShort(answers).writeShort(0).writeShort(0)

    private fun Buffer.name(name: String): Buffer {
        name.split('.').forEach { writeByte(it.length); writeUtf8(it) }
        return writeByte(0)
    }

    private fun Buffer.record(owner: String, type: Int, data: Buffer): Buffer {
        name(owner).writeShort(type).writeShort(1).writeInt(30).writeShort(data.size.toInt())
        writeAll(data)
        return this
    }

    private companion object { const val SERVICE = "_passvault._tcp.local" }
}
