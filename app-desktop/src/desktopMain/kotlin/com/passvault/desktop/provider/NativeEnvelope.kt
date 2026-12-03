package com.passvault.desktop.provider

import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/** Native-messaging JSON framing shared by stdio and the Unix-domain relay. */
internal object NativeEnvelope {
    private const val MAX_BYTES = 65536

    fun read(input: InputStream): String {
        val stream = DataInputStream(input)
        val header = ByteArray(Int.SIZE_BYTES)
        stream.readFully(header)
        val size = ByteBuffer.wrap(header).order(ByteOrder.nativeOrder()).int
        require(size in 1..MAX_BYTES)
        val payload = ByteArray(size)
        stream.readFully(payload)
        val json = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(payload)).toString()
        validateKeys(json)
        return json
    }

    // Reject duplicate JSON keys before the metadata parser can silently pick the last one.
    fun validateKeys(json: String, maxDepth: Int = 4) {
        val scopes = ArrayDeque<MutableSet<String>>()
        for (match in tokens.findAll(json)) {
            when (match.value.first()) {
                '{', '[' -> scopes.addLast(mutableSetOf())
                '}', ']' -> scopes.removeLast()
                '"' -> if (match.value.endsWith(':')) {
                    val key = match.value.dropLast(1).trimEnd()
                    require('\\' !in key && scopes.last().add(key))
                }
            }
            require(scopes.size <= maxDepth)
        }
        require(scopes.isEmpty())
    }

    private val tokens = Regex("""[{}\[\]]|"(?:[^"\\]++|\\.)*+"(?:\s*:)?""")

    fun write(output: OutputStream, json: String) {
        require(json.length in 1..MAX_BYTES)
        val bytes = json.toByteArray(StandardCharsets.UTF_8)
        require(bytes.size <= MAX_BYTES)
        output.write(ByteBuffer.allocate(Int.SIZE_BYTES).order(ByteOrder.nativeOrder()).putInt(bytes.size).array())
        output.write(bytes)
        output.flush()
    }
}
