package com.passvault.core.database.repository

import com.passvault.core.crypto.DesktopCryptoEngine
import com.passvault.core.database.item.ItemEnvelopeCipher
import com.passvault.core.database.item.ItemPurpose
import java.io.File
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertTrue

class TypedSodiumRuntimeTest {
    @Test
    fun `repeated concurrent envelope operations use at most one native loader directory`() = runTest {
        fun loaderDirectories() = File(System.getProperty("java.io.tmpdir")).listFiles().orEmpty()
            .filter { it.isDirectory && it.name.startsWith("resource-loader") }.map { it.name }.toSet()
        val before = loaderDirectories()
        val envelopeCipher = ItemEnvelopeCipher(DesktopCryptoEngine())
        val key = ByteArray(32) { 0x42 }
        val payload = "typed benchmark fixture".encodeToByteArray()
        val purpose = ItemPurpose.STATE
        try {
            coroutineScope {
                List(24) { revision -> async {
                    val encrypted = envelopeCipher.encrypt(key, "vault", purpose, "item", revision.toString(), payload)
                    try {
                        val result = envelopeCipher.decrypt(
                            key, "vault", purpose, "item", revision.toString(), encrypted.nonce, encrypted.ciphertext,
                        )
                        assertContentEquals(payload, result)
                        result.fill(0)
                    } finally {
                        encrypted.clear()
                    }
                } }.awaitAll()
            }
            assertTrue((loaderDirectories() - before).size <= 1)
        } finally {
            key.fill(0)
        }
    }
}
