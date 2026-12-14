package com.passvault.core.devtools.ssh

import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.WString
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import com.sun.jna.win32.StdCallLibrary
import com.sun.security.auth.module.NTSystem
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Objects
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

private val WINDOWS_PIPE_NAME_PATTERN = Regex("""^\\\\\.\\pipe\\[A-Za-z0-9._-]{1,120}$""")
private val WINDOWS_SID_PATTERN = Regex("""^S-1-(?:[0-9]+-)*[0-9]+$""")

internal fun requireValidWindowsPipeName(name: String): String {
    require(WINDOWS_PIPE_NAME_PATTERN.matches(name)) {
        "Windows SSH agent pipe name must match \\\\.\\pipe\\<name>"
    }
    return name
}

internal fun buildLogonSidSddl(sid: String): String {
    require(WINDOWS_SID_PATTERN.matches(sid)) { "Invalid Windows logon SID" }
    return "O:${sid}D:P(A;;GA;;;$sid)"
}

/**
 * Serves OpenSSH agent wire frames over a single accepted stream with a bounded per-frame deadline.
 * Factored separately so framing, bounds, and connection isolation are verified on every OS.
 */
internal fun serveAgentFrames(
    inputStream: InputStream,
    outputStream: OutputStream,
    handle: (ByteArray) -> ByteArray,
    closePeer: () -> Unit,
    timeoutSeconds: Long = 30L,
) {
    val timer = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "passvault-ssh-pipe-timeout").apply { isDaemon = true }
    }
    try {
        val input = DataInputStream(inputStream)
        val output = DataOutputStream(outputStream)
        var running = true
        while (running) {
            val deadline = timer.schedule(closePeer, timeoutSeconds, TimeUnit.SECONDS)
            running = try {
                val length = input.readInt()
                if (length !in 1..MAX_FRAME) {
                    false
                } else {
                    val request = ByteArray(length)
                    input.readFully(request)
                    output.field(handle(request))
                    output.flush()
                    true
                }
            } catch (_: EOFException) {
                false
            } catch (_: IOException) {
                false
            } finally {
                deadline.cancel(false)
            }
        }
    } finally {
        timer.shutdownNow()
    }
}

/**
 * Windows OpenSSH-compatible named-pipe transport (`\\.\pipe\passvault-ssh-agent` or
 * `\\.\pipe\openssh-ssh-agent`) restricted exclusively to the current logon user SID with
 * `FILE_FLAG_FIRST_PIPE_INSTANCE` and `PIPE_REJECT_REMOTE_CLIENTS`.
 */
class WindowsAgentPipe private constructor(
    private val pipe: Pointer,
    private val newConnection: () -> (ByteArray) -> ByteArray,
) : AgentTransport {
    @Volatile private var closed = false
    private var active: Peer? = null

    override fun serve() {
        while (!closed) {
            val peer = try {
                accept()
            } catch (_: IOException) {
                if (closed) return
                continue
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
            peer.use { client ->
                serveAgentFrames(
                    inputStream = client.input,
                    outputStream = client.output,
                    handle = newConnection(),
                    closePeer = { client.close() },
                )
            }
        }
    }

    private fun accept(): Peer {
        var accepted: Peer? = null
        while (!closed && accepted == null) {
            synchronized(this) {
                if (!closed) {
                    check(active == null)
                    val connected = kernel.ConnectNamedPipe(pipe, null)
                    val error = if (connected) 0 else Native.getLastError()
                    when (error) {
                        0, ERROR_PIPE_CONNECTED -> accepted = Peer().also { active = it }
                        ERROR_NO_DATA -> kernel.DisconnectNamedPipe(pipe)
                        ERROR_PIPE_LISTENING -> Unit
                        else -> throw IOException("Unable to accept Windows SSH agent pipe connection ($error)")
                    }
                }
            }
            if (accepted == null && !closed) Thread.sleep(POLL_MS)
        }
        return accepted ?: throw IOException("Windows SSH agent pipe closed")
    }

    @Synchronized
    override fun close() {
        if (!closed) {
            closed = true
            active = null
            kernel.CloseHandle(pipe)
        }
    }

    private inner class Peer : Closeable {
        val isOpen: Boolean get() = synchronized(this@WindowsAgentPipe) { !closed && active === this }

        val input: InputStream = object : InputStream() {
            override fun read(): Int = ByteArray(1).let { if (read(it) < 0) -1 else it[0].toInt() and 0xff }

            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                Objects.checkFromIndexSize(offset, length, bytes.size)
                if (length == 0) return 0
                val buffer = if (offset == 0) bytes else ByteArray(length)
                val read = io(allowEof = true) { kernel.ReadFile(pipe, buffer, length, it, null) }
                if (read > 0 && offset != 0) buffer.copyInto(bytes, offset, endIndex = read)
                return read
            }
        }

        val output: OutputStream = object : OutputStream() {
            override fun write(byte: Int) = write(byteArrayOf(byte.toByte()))

            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                Objects.checkFromIndexSize(offset, length, bytes.size)
                var position = offset
                val end = offset + length
                while (position < end) {
                    val buffer = if (position == 0) bytes else bytes.copyOfRange(position, end)
                    position += io(allowEof = false) { kernel.WriteFile(pipe, buffer, end - position, it, null) }
                }
            }
        }

        @Suppress("ReturnCount")
        private fun io(allowEof: Boolean, call: (IntByReference) -> Boolean): Int {
            val count = IntByReference()
            while (true) {
                synchronized(this@WindowsAgentPipe) {
                    if (!isOpen) return disconnected(allowEof)
                    if (call(count)) {
                        if (count.value > 0) return count.value
                    } else {
                        when (val error = Native.getLastError()) {
                            ERROR_NO_DATA -> if (!kernel.PeekNamedPipe(pipe, null, 0, null, null, null)) close()
                            ERROR_BROKEN_PIPE, ERROR_PIPE_NOT_CONNECTED -> {
                                close()
                                return disconnected(allowEof)
                            }
                            else -> throw IOException("Windows SSH agent pipe I/O failed ($error)")
                        }
                    }
                }
                try {
                    Thread.sleep(POLL_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    close()
                    return disconnected(allowEof)
                }
            }
        }

        private fun disconnected(allowEof: Boolean): Int {
            if (!allowEof) throw IOException("Windows SSH agent pipe disconnected")
            return -1
        }

        override fun close() = synchronized(this@WindowsAgentPipe) {
            if (active === this) {
                active = null
                kernel.DisconnectNamedPipe(pipe)
            }
        }
    }

    companion object {
        private const val PIPE_ACCESS_DUPLEX = 3
        private const val FILE_FLAG_FIRST_PIPE_INSTANCE = 0x80000
        private const val PIPE_NOWAIT = 1
        private const val PIPE_REJECT_REMOTE_CLIENTS = 8
        private const val PIPE_BUFFER = 65540
        private const val ERROR_BROKEN_PIPE = 109
        private const val ERROR_NO_DATA = 232
        private const val ERROR_PIPE_NOT_CONNECTED = 233
        private const val ERROR_PIPE_CONNECTED = 535
        private const val ERROR_PIPE_LISTENING = 536
        private const val POLL_MS = 15L

        private val kernel by lazy { Native.load("Kernel32", PipeApi::class.java) }

        fun bind(name: String, newConnection: () -> (ByteArray) -> ByteArray): WindowsAgentPipe {
            require(System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)) {
                "WindowsAgentPipe is only supported on Windows"
            }
            val validName = requireValidWindowsPipeName(name)
            val sddl = buildLogonSidSddl(NTSystem().userSID)
            val descriptor = PointerByReference()
            val security = Native.load("Advapi32", SecurityApi::class.java)
            check(security.ConvertStringSecurityDescriptorToSecurityDescriptorW(
                WString(sddl), 1, descriptor, null,
            )) { "Failed to construct logon-SID DACL for Windows SSH agent pipe" }
            return try {
                val attributes = SecurityAttributes().apply { securityDescriptor = descriptor.value }
                val pipe = kernel.CreateNamedPipeW(
                    WString(validName),
                    PIPE_ACCESS_DUPLEX or FILE_FLAG_FIRST_PIPE_INSTANCE,
                    PIPE_NOWAIT or PIPE_REJECT_REMOTE_CLIENTS,
                    1,
                    PIPE_BUFFER,
                    PIPE_BUFFER,
                    0,
                    attributes,
                )
                check(pipe != null && Pointer.nativeValue(pipe) != -1L) {
                    "CreateNamedPipeW failed for Windows SSH agent pipe (${Native.getLastError()})"
                }
                WindowsAgentPipe(pipe, newConnection)
            } finally {
                kernel.LocalFree(descriptor.value)
            }
        }
    }

    @Structure.FieldOrder("length", "securityDescriptor", "inheritHandle")
    class SecurityAttributes : Structure() {
        @JvmField var length = size()
        @JvmField var securityDescriptor: Pointer? = null
        @JvmField var inheritHandle = 0
    }

    @Suppress("FunctionNaming", "LongParameterList")
    private interface PipeApi : StdCallLibrary {
        fun CreateNamedPipeW(
            name: WString,
            openMode: Int,
            pipeMode: Int,
            maxInstances: Int,
            outBuffer: Int,
            inBuffer: Int,
            defaultTimeout: Int,
            securityAttributes: SecurityAttributes,
        ): Pointer?

        fun ConnectNamedPipe(pipe: Pointer, overlapped: Pointer?): Boolean
        fun DisconnectNamedPipe(pipe: Pointer): Boolean
        fun PeekNamedPipe(
            pipe: Pointer,
            buffer: ByteArray?,
            size: Int,
            read: IntByReference?,
            available: IntByReference?,
            left: IntByReference?,
        ): Boolean
        fun ReadFile(
            pipe: Pointer,
            buffer: ByteArray,
            length: Int,
            read: IntByReference,
            overlapped: Pointer?,
        ): Boolean
        fun WriteFile(
            pipe: Pointer,
            buffer: ByteArray,
            length: Int,
            written: IntByReference,
            overlapped: Pointer?,
        ): Boolean
        fun CloseHandle(handle: Pointer): Boolean
        fun LocalFree(memory: Pointer?): Pointer?
    }

    @Suppress("FunctionNaming")
    private interface SecurityApi : StdCallLibrary {
        fun ConvertStringSecurityDescriptorToSecurityDescriptorW(
            sddl: WString,
            revision: Int,
            descriptor: PointerByReference,
            size: IntByReference?,
        ): Boolean
    }
}

object DefaultWindowsAgentPipeProvider : WindowsAgentPipeProvider {
    override fun openPrivatePipe(name: String, newConnection: () -> (ByteArray) -> ByteArray): AgentTransport =
        WindowsAgentPipe.bind(name, newConnection)
}
