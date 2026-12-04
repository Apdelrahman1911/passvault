package com.passvault.desktop.provider

import java.io.OutputStream
import java.security.KeyPair
import java.util.Base64
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** Called by the vault process for its selected local browser registration. No client-supplied prologue. */
internal class NativeConnection(
    private val registration: BrowserRegistration,
    private val identity: KeyPair,
    private val window: PairingWindow,
    private val timer: ScheduledExecutorService,
    private val trust: BrowserTrust,
    private val responder: (String?) -> NoiseResponder = {
        NoiseResponder(identity, registration.family, registration.extensionId, it)
    },
) {
    fun authenticate(socket: BrokerPeer): NativeSession =
        authenticate(socket, { NativeEnvelope.read(socket.input) }, { socket.isOpen })

    fun authenticate(socket: BrokerPeer, receive: () -> String, connected: () -> Boolean): NativeSession {
        val pin = trust.currentPin(registration)
        val timeout = if (pin == null) window.consume(registration) else TimeUnit.SECONDS.toNanos(60)
        val started = System.nanoTime()
        val deadline = timer.schedule({ socket.close() }, timeout, TimeUnit.NANOSECONDS)
        try {
            val output = socket.output
            responder(pin).use { handshake ->
                write(output, "noise", handshake.respond(read(receive(), "noise")))
                val peer = handshake.finishHandshake(read(receive(), "noise"))
                check(pin != null || trust.compare(registration, handshake.words()))
                check(connected() && System.nanoTime() - started < timeout)
                write(output, "approval", handshake.approve())
                val session = handshake.acceptApproval(read(receive(), "approval"))
                var accepted = false
                try {
                    check(connected() && System.nanoTime() - started < timeout)
                    check(trust.confirmPin(registration, pin, peer))
                    accepted = true
                    return session
                } finally {
                    if (!accepted) session.close()
                }
            }
        } finally {
            deadline.cancel(false)
        }
    }

    private fun read(message: String, expected: String): ByteArray {
        val forward = typeFirst.matchEntire(message)
        val data = if (forward != null) {
            require(forward.groupValues[1] == expected)
            forward.groupValues[2]
        } else {
            val reverse = requireNotNull(dataFirst.matchEntire(message))
            require(reverse.groupValues[2] == expected)
            reverse.groupValues[1]
        }
        val bytes = Base64.getDecoder().decode(data)
        require(Base64.getEncoder().encodeToString(bytes) == data)
        return bytes
    }

    private fun write(output: OutputStream, type: String, data: ByteArray) {
        val encoded = Base64.getEncoder().encodeToString(data)
        NativeEnvelope.write(output, """{"type":"$type","data":"$encoded"}""")
    }

    private companion object {
        val typeFirst = Regex("""\{"type":"(noise|approval)","data":"([a-zA-Z0-9+/=]{1,128})"}""")
        val dataFirst = Regex("""\{"data":"([a-zA-Z0-9+/=]{1,128})","type":"(noise|approval)"}""")
    }
}

internal interface BrowserTrust {
    fun currentPin(registration: BrowserRegistration): String?
    fun compare(registration: BrowserRegistration, words: String): Boolean

    /** Atomically check the old pin and persist the exact authenticated key after mutual approval. */
    fun confirmPin(registration: BrowserRegistration, previous: String?, authenticated: String): Boolean
}
