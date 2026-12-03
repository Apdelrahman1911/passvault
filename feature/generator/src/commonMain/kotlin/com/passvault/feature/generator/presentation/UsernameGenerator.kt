package com.passvault.feature.generator.presentation

import com.passvault.core.crypto.CryptoEngine

class UsernameGenerator(private val crypto: CryptoEngine) {
    suspend fun alphanumeric(length: Int): String {
        require(length in 1..128)
        return buildString { repeat(length) { append(ALPHABET[index(ALPHABET.length)]) } }
    }

    suspend fun pronounceable(): String = listOf("amber", "birch", "cedar", "dawn", "elm", "fern", "lake", "pine")
        .let { words -> words[index(words.size)] + "-" + words[index(words.size)] + index(100) }

    suspend fun plusAddress(user: String, site: String, domain: String) = alias("{user}+{site}.{random}@{domain}",
        user, site, domain)

    suspend fun catchAll(site: String, domain: String) = alias("{site}.{random}@{domain}", "", site, domain)

    suspend fun alias(pattern: String, user: String, site: String, domain: String): String {
        require(site.matches(Regex("[A-Za-z0-9-]+")) && domain.matches(Regex("[A-Za-z0-9.-]+")))
        require(user.matches(Regex("[A-Za-z0-9._-]*")) && "{random}" in pattern)
        return pattern.replace("{site}", site).replace("{user}", user).replace("{domain}", domain)
            .replace("{random}", alphanumeric(8))
    }

    private suspend fun index(bound: Int): Int {
        val limit = 256 - 256 % bound
        var value: Int
        do {
            val bytes = crypto.generateRandom(1).getOrThrow()
            value = bytes[0].toInt() and 255
            bytes.fill(0)
        } while (value >= limit)
        return value % bound
    }

    private companion object {
        const val ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789"
    }
}
