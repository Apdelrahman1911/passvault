package com.passvault.core.crypto

/** Generates cryptographically random usernames and email aliases using [CryptoEngine]. */
class UsernameGenerator(private val crypto: CryptoEngine) {
    suspend fun alphanumeric(length: Int): String {
        require(length in 1..MAX_LENGTH)
        return buildString { repeat(length) { append(ALPHABET[index(ALPHABET.length)]) } }
    }

    suspend fun pronounceable(): String = WORDS.let { words ->
        words[index(words.size)] + "-" + words[index(words.size)] + index(100)
    }

    suspend fun plusAddress(user: String, site: String, domain: String): String =
        alias("{user}+{site}.{random}@{domain}", user, site, domain)

    suspend fun catchAll(site: String, domain: String): String =
        alias("{site}.{random}@{domain}", "", site, domain)

    suspend fun alias(pattern: String, user: String, site: String, domain: String): String {
        require(SITE_PATTERN.matches(site) && DOMAIN_PATTERN.matches(domain))
        require(USER_PATTERN.matches(user) && RANDOM_TOKEN in pattern)
        return pattern
            .replace("{site}", site)
            .replace("{user}", user)
            .replace("{domain}", domain)
            .replace(RANDOM_TOKEN, alphanumeric(8))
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
        const val MAX_LENGTH = 128
        const val ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789"
        const val RANDOM_TOKEN = "{random}"
        val WORDS = listOf("amber", "birch", "cedar", "dawn", "elm", "fern", "lake", "pine")
        val SITE_PATTERN = Regex("[A-Za-z0-9-]+")
        val DOMAIN_PATTERN = Regex("[A-Za-z0-9.-]+")
        val USER_PATTERN = Regex("[A-Za-z0-9._-]*")
    }
}
