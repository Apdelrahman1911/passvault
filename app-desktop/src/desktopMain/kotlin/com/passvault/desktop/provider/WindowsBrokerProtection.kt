package com.passvault.desktop.provider

import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.win32.StdCallLibrary

/** DPAPI uses the current login context and forbids prompts from the background broker. */
internal object WindowsBrokerProtection {
    private val crypt by lazy { Native.load("Crypt32", CryptApi::class.java) }
    private val kernel by lazy { Native.load("Kernel32", MemoryApi::class.java) }

    fun transform(bytes: ByteArray, protect: Boolean): ByteArray = Memory(bytes.size.toLong()).use { memory ->
        val input = DataBlob().apply {
            count = bytes.size
            data = memory
        }
        val output = DataBlob()
        memory.write(0, bytes, 0, bytes.size)
        try {
            val success = if (protect) crypt.CryptProtectData(input, null, null, null, null, 1, output)
                else crypt.CryptUnprotectData(input, null, null, null, null, 1, output)
            check(success) { "Unable to access the Windows login secrets" }
            require(output.count in 1..8192)
            requireNotNull(output.data).getByteArray(0, output.count)
        } finally {
            memory.clear()
            output.data?.let {
                if (output.count > 0) it.clear(output.count.toLong())
                kernel.LocalFree(it)
            }
        }
    }

    @Structure.FieldOrder("count", "data")
    class DataBlob : Structure() {
        @JvmField var count = 0
        @JvmField var data: Pointer? = null
    }

    @Suppress("FunctionNaming", "LongParameterList") // Win32 ABI declarations.
    private interface CryptApi : StdCallLibrary {
        fun CryptProtectData(
            input: DataBlob, description: Pointer?, entropy: DataBlob?, reserved: Pointer?,
            prompt: Pointer?, flags: Int, output: DataBlob,
        ): Boolean

        fun CryptUnprotectData(
            input: DataBlob, description: Pointer?, entropy: DataBlob?, reserved: Pointer?,
            prompt: Pointer?, flags: Int, output: DataBlob,
        ): Boolean
    }

    @Suppress("FunctionNaming")
    private interface MemoryApi : StdCallLibrary {
        fun LocalFree(memory: Pointer): Pointer?
    }
}
