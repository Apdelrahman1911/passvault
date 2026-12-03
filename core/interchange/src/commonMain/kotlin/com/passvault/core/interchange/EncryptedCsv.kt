package com.passvault.core.interchange

import com.passvault.core.crypto.Argon2Parameters
import com.passvault.core.crypto.CryptoEngine
import okio.Buffer

/** Version 1: magic | version | Argon2id operations and bytes (BE) | salt | nonce | authenticated ciphertext. */
internal object EncryptedCsv {
    private val magic = "PVENC-CSV".encodeToByteArray()
    private const val VERSION = 1
    private const val SALT_SIZE = 16
    private const val NONCE_SIZE = 24
    private val headerSize = magic.size + 1 + 8 + SALT_SIZE

    fun matches(bytes: ByteArray) = bytes.size >= magic.size && magic.indices.all { magic[it] == bytes[it] }

    suspend fun seal(plain: ByteArray, password: ByteArray, crypto: CryptoEngine): ByteArray {
        require(password.isNotEmpty() && plain.size <= MAX_BYTES - headerSize - NONCE_SIZE - 128)
        val params = Argon2Parameters.INTERACTIVE
        val salt = crypto.generateRandom(SALT_SIZE).getOrThrow()
        val header = Buffer().write(magic).writeByte(VERSION).writeInt(params.opsLimit).writeInt(params.memLimit)
            .write(salt).readByteArray()
        val key = crypto.deriveKey(password, salt, params.opsLimit, params.memLimit).getOrThrow()
        val box = try {
            crypto.encrypt(plain, key.key, header).getOrThrow()
        } finally {
            key.clear()
        }
        return try {
            header + box.nonce + box.ciphertext
        } finally {
            box.clear()
        }
    }

    suspend fun open(bytes: ByteArray, password: ByteArray, crypto: CryptoEngine): ByteArray {
        require(password.isNotEmpty() && bytes.size in (headerSize + NONCE_SIZE + 16)..MAX_BYTES && matches(bytes))
        val header = bytes.copyOf(headerSize)
        val input = Buffer().write(header)
        input.skip(magic.size.toLong())
        require(input.readByte().toInt() == VERSION)
        val ops = input.readInt()
        val memory = input.readInt()
        // Version 1 writes one fixed profile. Check it before allocating Argon2 memory.
        require(ops == Argon2Parameters.INTERACTIVE.opsLimit && memory == Argon2Parameters.INTERACTIVE.memLimit)
        val salt = input.readByteArray(SALT_SIZE.toLong())
        val key = crypto.deriveKey(password, salt, ops, memory).getOrThrow()
        return try {
            val nonce = bytes.copyOfRange(headerSize, headerSize + NONCE_SIZE)
            val ciphertext = bytes.copyOfRange(headerSize + NONCE_SIZE, bytes.size)
            crypto.decrypt(ciphertext, nonce, key.key, header).getOrThrow()
        } finally {
            key.clear()
        }
    }
}
