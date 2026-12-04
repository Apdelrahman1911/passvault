package com.passvault.core.devtools.localapi

import java.io.InputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets.US_ASCII
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

/** One fixed-length HTTP/1.1 request per TLS connection. No proxies, upgrades or persistent connections. */
internal class LoopbackHttpsServer(
    host: String,
    tls: SSLContext,
    private val handle: (Request, InputStream) -> Pair<Int, String>,
) : AutoCloseable {
    private val listener = (tls.serverSocketFactory.createServerSocket() as SSLServerSocket).apply {
        bind(InetSocketAddress(host, 0), 8)
    }
    private val clients = ConcurrentHashMap.newKeySet<SSLSocket>()
    private val workers = ThreadPoolExecutor(4, 4, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(4)) {
        Thread(it, "passvault-api-worker").apply { isDaemon = true }
    }
    private val deadlines = ScheduledThreadPoolExecutor(1) {
        Thread(it, "passvault-api-deadline").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }

    private val listenerThread = Thread(::accept, "passvault-api-listener").apply { isDaemon = true }

    val address get() = listener.localSocketAddress as InetSocketAddress

    fun start() {
        listenerThread.start()
    }

    private fun accept() {
        while (!listener.isClosed) {
            val socket = try {
                listener.accept() as SSLSocket
            } catch (_: IOException) {
                return
            }
            clients.add(socket)
            try {
                val expiry = deadlines.schedule({ closeClient(socket) }, 10, TimeUnit.SECONDS)
                try {
                    workers.execute {
                        try {
                            serve(socket)
                        } finally {
                            expiry.cancel(false)
                            closeClient(socket)
                        }
                    }
                } catch (_: RejectedExecutionException) {
                    expiry.cancel(false)
                    closeClient(socket)
                }
            } catch (_: RejectedExecutionException) {
                closeClient(socket)
            }
        }
    }

    private fun serve(socket: SSLSocket) {
        try {
            socket.soTimeout = 10_000
            socket.startHandshake()
            val input = socket.inputStream
            val (status, result) = try {
                val request = Request.read(input, address.port)
                handle(request, input)
            } catch (_: IllegalArgumentException) {
                400 to ""
            }
            val body = if (status == 204) byteArrayOf() else result.ifEmpty { """{"code":"denied"}""" }.toByteArray()
            val output = socket.outputStream.buffered()
            val headers = "HTTP/1.1 $status ${reason(status)}\r\nConnection: close\r\n" +
                "Cache-Control: no-store\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\n\r\n"
            output.write(headers.toByteArray(US_ASCII))
            output.write(body)
            output.flush()
        } catch (_: IOException) {
            // A dropped TLS handshake or partial frame has no operation to complete.
        }
    }

    private fun closeClient(socket: SSLSocket) {
        clients.remove(socket)
        runCatching { socket.close() }
    }

    override fun close() {
        listener.close()
        clients.forEach(::closeClient)
        deadlines.shutdownNow()
        workers.shutdownNow()
        if (Thread.currentThread() !== listenerThread) {
            runCatching { listenerThread.join(1_000) }
        }
    }

    private fun reason(status: Int): String = when (status) {
        200 -> "OK"
        202 -> "Accepted"
        204 -> "No Content"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        409 -> "Conflict"
        413 -> "Content Too Large"
        429 -> "Too Many Requests"
        else -> "Service Unavailable"
    }
}

internal class Request(
    val method: String,
    val path: String,
    val length: Int,
    private val headers: Map<String, String>,
) {
    fun header(name: String): String? = headers[name.lowercase()]

    fun proof(long: String, short: String): String =
        listOfNotNull(header("X-PassVault-$long"), header("X-PV-$short")).singleOrNull().orEmpty()

    companion object {
        fun read(input: InputStream, port: Int): Request {
            val line = input.httpLine().split(' ')
            require(line.size == 3 && line[2] == "HTTP/1.1")
            val headers = mutableMapOf<String, String>()
            var length = 0
            while (true) {
                val header = input.httpLine()
                if (header.isEmpty()) break
                length += header.length
                require(length <= 8192 && headers.size < 32)
                val colon = header.indexOf(':')
                require(colon > 0)
                val name = header.substring(0, colon).lowercase()
                require(name.matches(Regex("[a-z0-9-]+")))
                require(name !in blocked && !name.startsWith("x-forwarded-"))
                require(headers.put(name, header.substring(colon + 1).trim()) == null)
            }
            require(headers["host"] in setOf("127.0.0.1:$port", "[::1]:$port"))
            val count = headers["content-length"]?.let { value ->
                require(value.matches(Regex("[0-9]{1,9}")))
                value.toInt()
            } ?: 0
            if (line[0] == "POST") require(headers["content-type"]?.substringBefore(';') == "application/json")
            return Request(line[0], line[1], count, headers)
        }

        private val blocked = setOf("origin", "cookie", "forwarded", "content-encoding", "transfer-encoding", "expect")
    }
}

private fun InputStream.httpLine(): String = buildString {
    while (true) {
        val byte = read()
        if (byte == 13) {
            require(read() == 10)
            break
        }
        require(byte in 32..126 && length < 4096)
        append(byte.toChar())
    }
}
