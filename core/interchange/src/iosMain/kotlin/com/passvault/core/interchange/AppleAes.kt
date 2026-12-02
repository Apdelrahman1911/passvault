@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.passvault.core.interchange

import kotlinx.cinterop.ULongVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.CoreCrypto.CCCrypt
import platform.CoreCrypto.CCCryptorCreate
import platform.CoreCrypto.CCCryptorRefVar
import platform.CoreCrypto.CCCryptorRelease
import platform.CoreCrypto.CCCryptorUpdate
import platform.CoreCrypto.kCCAlgorithmAES
import platform.CoreCrypto.kCCDecrypt
import platform.CoreCrypto.kCCEncrypt
import platform.CoreCrypto.kCCOptionECBMode
import platform.CoreCrypto.kCCOptionPKCS7Padding

internal actual fun aesTransform(input: ByteArray, seed: ByteArray, rounds: Int): Unit = memScoped {
    val cryptor = alloc<CCCryptorRefVar>()
    val moved = alloc<ULongVar>()
    seed.usePinned {
        check(CCCryptorCreate(kCCEncrypt, kCCAlgorithmAES, kCCOptionECBMode, it.addressOf(0),
            seed.size.toULong(), null, cryptor.ptr) == 0)
    }
    try {
        val size = input.size.toULong()
        input.usePinned {
            val pointer = it.addressOf(0)
            repeat(rounds) {
                check(CCCryptorUpdate(cryptor.value, pointer, size, pointer, size, moved.ptr) == 0)
                check(moved.value == size)
            }
        }
    } finally {
        CCCryptorRelease(cryptor.value)
    }
}

internal actual fun decryptAes(key: ByteArray, iv: ByteArray, encrypted: ByteArray): ByteArray = memScoped {
    require(key.size == 32 && iv.size == 16 && encrypted.isNotEmpty())
    val moved = alloc<ULongVar>()
    val result = ByteArray(encrypted.size + 16)
    key.usePinned { k ->
        iv.usePinned { v ->
            encrypted.usePinned { input ->
                result.usePinned { out ->
                    require(CCCrypt(kCCDecrypt, kCCAlgorithmAES, kCCOptionPKCS7Padding, k.addressOf(0),
                        key.size.toULong(), v.addressOf(0), input.addressOf(0), encrypted.size.toULong(),
                        out.addressOf(0), result.size.toULong(), moved.ptr) == 0)
                }
            }
        }
    }
    result.copyOf(moved.value.toInt()).also { result.fill(0) }
}

class SecurityException(message: String) : RuntimeException(message)

internal actual fun exportDenied(message: String): Nothing = throw SecurityException(message)
