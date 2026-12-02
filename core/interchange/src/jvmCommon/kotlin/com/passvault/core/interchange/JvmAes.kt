package com.passvault.core.interchange

import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

internal actual fun aesTransform(input: ByteArray, seed: ByteArray, rounds: Int) {
    val cipher = Cipher.getInstance("AES/ECB/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(seed, "AES"))
    repeat(rounds) { require(cipher.update(input, 0, input.size, input) == input.size) }
}

internal actual fun decryptAes(key: ByteArray, iv: ByteArray, encrypted: ByteArray): ByteArray =
    Cipher.getInstance("AES/CBC/PKCS5Padding").run {
        init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        doFinal(encrypted)
    }

internal actual fun exportDenied(message: String): Nothing = throw SecurityException(message)
