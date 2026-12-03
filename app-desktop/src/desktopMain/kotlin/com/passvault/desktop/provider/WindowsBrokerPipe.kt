package com.passvault.desktop.provider

import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.WString
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import com.sun.jna.win32.StdCallLibrary
import com.sun.security.auth.module.NTSystem
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** One local byte-stream pipe instance owned exclusively by the current Windows user. */
internal class WindowsBrokerPipe private constructor(private val pipe: Pointer) : Closeable {
    private var closed = false
    private var active: Peer? = null

    fun accept(): BrokerPeer {
        while (true) {
            synchronized(this) {
                check(!closed && active == null)
                val connected = kernel.ConnectNamedPipe(pipe, null)
                val error = if (connected) 0 else Native.getLastError()
                when (error) {
                    0, ERROR_PIPE_CONNECTED -> return Peer().also { active = it }
                    ERROR_NO_DATA -> kernel.DisconnectNamedPipe(pipe)
                    ERROR_PIPE_LISTENING -> Unit
                    else -> throw IOException("Unable to accept local named pipe connection ($error)")
                }
            }
            Thread.sleep(POLL_MS)
        }
    }

    @Synchronized
    override fun close() {
        if (!closed) {
            closed = true
            active = null
            kernel.CloseHandle(pipe)
        }
    }

    private inner class Peer : BrokerPeer {
        override val isOpen: Boolean get() = synchronized(this@WindowsBrokerPipe) { active === this }

        override val input = object : InputStream() {
            override fun read(): Int = ByteArray(1).let { if (read(it) < 0) -1 else it[0].toInt() and 0xff }

            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                java.util.Objects.checkFromIndexSize(offset, length, bytes.size)
                if (length == 0) return 0
                val buffer = if (offset == 0) bytes else ByteArray(length)
                val read = io(allowEof = true) { kernel.ReadFile(pipe, buffer, length, it, null) }
                if (read > 0 && offset != 0) buffer.copyInto(bytes, offset, endIndex = read)
                return read
            }
        }

        override val output = object : OutputStream() {
            override fun write(byte: Int) = write(byteArrayOf(byte.toByte()))

            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                java.util.Objects.checkFromIndexSize(offset, length, bytes.size)
                var position = offset
                val end = offset + length
                while (position < end) {
                    val buffer = if (position == 0) bytes else bytes.copyOfRange(position, end)
                    position += io(allowEof = false) { kernel.WriteFile(pipe, buffer, end - position, it, null) }
                }
            }
        }

        @Suppress("ReturnCount") // Stop immediately on EOF, a revoked peer, or completed I/O.
        private fun io(allowEof: Boolean, call: (IntByReference) -> Boolean): Int {
            val count = IntByReference()
            while (true) {
                synchronized(this@WindowsBrokerPipe) {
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
                            else -> throw IOException("Local named pipe I/O failed ($error)")
                        }
                    }
                }
                Thread.sleep(POLL_MS)
            }
        }

        private fun disconnected(allowEof: Boolean): Int {
            if (!allowEof) throw IOException("Local named pipe disconnected")
            return -1
        }

        override fun close() = synchronized(this@WindowsBrokerPipe) {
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

        fun bind(): WindowsBrokerPipe {
            val sid = NTSystem().userSID
            require(sid.matches(Regex("S-1-(?:[0-9]+-)*[0-9]+")))
            val descriptor = PointerByReference()
            val security = Native.load("Advapi32", Security::class.java)
            check(security.ConvertStringSecurityDescriptorToSecurityDescriptorW(
                WString("O:$sid" + "D:P(A;;GA;;;$sid)"), 1, descriptor, null,
            ))
            return try {
                val attributes = SecurityAttributes().apply { securityDescriptor = descriptor.value }
                val pipe = kernel.CreateNamedPipeW(
                    WString("\\\\.\\pipe\\passvault-native-messaging-$sid"),
                    PIPE_ACCESS_DUPLEX or FILE_FLAG_FIRST_PIPE_INSTANCE,
                    PIPE_NOWAIT or PIPE_REJECT_REMOTE_CLIENTS,
                    1, PIPE_BUFFER, PIPE_BUFFER, 0, attributes,
                )
                check(pipe != null && Pointer.nativeValue(pipe) != -1L)
                WindowsBrokerPipe(pipe)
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

    @Suppress("FunctionNaming", "LongParameterList") // Win32 ABI declarations.
    private interface PipeApi : StdCallLibrary {
        fun CreateNamedPipeW(
            name: WString, openMode: Int, pipeMode: Int, instances: Int, outBuffer: Int,
            inBuffer: Int, timeout: Int, attributes: SecurityAttributes,
        ): Pointer?

        fun ConnectNamedPipe(pipe: Pointer, overlapped: Pointer?): Boolean
        fun DisconnectNamedPipe(pipe: Pointer): Boolean
        fun CloseHandle(pipe: Pointer): Boolean
        fun LocalFree(memory: Pointer): Pointer?
        fun PeekNamedPipe(
            pipe: Pointer, buffer: Pointer?, length: Int, read: Pointer?, available: Pointer?, remaining: Pointer?,
        ): Boolean

        fun ReadFile(pipe: Pointer, bytes: ByteArray, length: Int, count: IntByReference, overlap: Pointer?): Boolean
        fun WriteFile(pipe: Pointer, bytes: ByteArray, length: Int, count: IntByReference, overlap: Pointer?): Boolean
    }

    @Suppress("FunctionNaming")
    private interface Security : StdCallLibrary {
        fun ConvertStringSecurityDescriptorToSecurityDescriptorW(
            sddl: WString, revision: Int, result: PointerByReference, length: IntByReference?,
        ): Boolean
    }
}
