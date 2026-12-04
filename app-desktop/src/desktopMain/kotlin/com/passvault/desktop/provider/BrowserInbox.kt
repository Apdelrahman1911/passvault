package com.passvault.desktop.provider

import java.io.Closeable
import java.io.EOFException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/** Keep listening for disconnect while the request handler waits on native consent. */
internal class BrowserInbox(private val peer: BrokerPeer) : Closeable {
    private val messages = ArrayBlockingQueue<String>(8)
    private val reader = Thread(::receive, "passvault-native-reader").apply {
        isDaemon = true
        start()
    }

    val isOpen get() = peer.isOpen && reader.isAlive

    fun read(): String {
        while (isOpen) {
            val message = messages.poll(50, TimeUnit.MILLISECONDS)
            if (message != null && isOpen) return message
        }
        throw EOFException("Browser disconnected")
    }

    private fun receive() {
        try {
            runCatching {
                while (peer.isOpen) {
                    if (!messages.offer(NativeEnvelope.read(peer.input))) break
                }
            }
        } finally {
            peer.close()
            messages.clear()
        }
    }

    override fun close() {
        peer.close()
        reader.interrupt()
    }
}
