package com.passvault.core.crypto

/**
 * Generates cryptographically random compound-word passphrases using [CryptoEngine].
 * Each compound word draws uniformly (via rejection sampling) from 32 adjectives x 32 nouns
 * (10 bits of entropy per compound word).
 */
class PassphraseGenerator(private val cryptoEngine: CryptoEngine) {
    /** Caller owns the returned [CharArray] and must zeroize it after use. */
    suspend fun generate(
        wordCount: Int = DEFAULT_WORD_COUNT,
        separator: String = DEFAULT_SEPARATOR,
    ): Result<CharArray> = runCatching {
        require(wordCount in MIN_WORD_COUNT..MAX_WORD_COUNT) {
            "Word count must be in $MIN_WORD_COUNT..$MAX_WORD_COUNT"
        }
        require(countCodePoints(separator) <= MAX_SEPARATOR_LENGTH) {
            "Separator length must be <= $MAX_SEPARATOR_LENGTH"
        }
        val words = List(wordCount) {
            val adjective = ADJECTIVES[secureRandomIndex(ADJECTIVES.size)]
            val noun = NOUNS[secureRandomIndex(NOUNS.size)]
            adjective + noun.replaceFirstChar { it.uppercaseChar() }
        }
        val totalLen = words.sumOf { it.length } + separator.length * (wordCount - 1).coerceAtLeast(0)
        val buffer = CharArray(totalLen)
        var succeeded = false
        try {
            var offset = 0
            words.forEachIndexed { index, word ->
                if (index > 0 && separator.isNotEmpty()) {
                    separator.toCharArray().copyInto(buffer, offset)
                    offset += separator.length
                }
                word.toCharArray().copyInto(buffer, offset)
                offset += word.length
            }
            succeeded = true
            buffer
        } finally {
            if (!succeeded) buffer.fill('\u0000')
        }
    }

    private suspend fun secureRandomIndex(bound: Int): Int {
        require(bound in 1..MAX_INDEX_BOUND)
        val range = MAX_INDEX_BOUND + 1
        val rejectionLimit = range - (range % bound)
        while (true) {
            val bytes = cryptoEngine.generateRandom(2).getOrThrow()
            try {
                val value = ((bytes[0].toInt() and 0xff) shl 8) or (bytes[1].toInt() and 0xff)
                if (value < rejectionLimit) return value % bound
            } finally {
                cryptoEngine.secureWipe(bytes)
            }
        }
    }

    companion object {
        const val MIN_WORD_COUNT = 6
        const val MAX_WORD_COUNT = 12
        const val DEFAULT_WORD_COUNT = 8
        const val DEFAULT_SEPARATOR = "-"
        const val MAX_SEPARATOR_LENGTH = 4
        const val BITS_PER_COMPOUND_WORD = 10
        private const val MAX_INDEX_BOUND = 65_535

        private fun countCodePoints(text: String): Int {
            var count = 0
            var index = 0
            while (index < text.length) {
                val step = if (text[index].isHighSurrogate() &&
                    index + 1 < text.length &&
                    text[index + 1].isLowSurrogate()
                ) {
                    2
                } else {
                    1
                }
                count++
                index += step
            }
            return count
        }

        fun entropyBits(wordCount: Int): Int =
            wordCount.coerceIn(MIN_WORD_COUNT, MAX_WORD_COUNT) * BITS_PER_COMPOUND_WORD

        private val ADJECTIVES = listOf(
            "amber", "azure", "brave", "breezy", "bright", "calm", "clever", "coral",
            "crisp", "eager", "emerald", "gentle", "golden", "happy", "honest", "ivory",
            "jolly", "kind", "lively", "lunar", "mellow", "misty", "noble", "quiet",
            "rapid", "rosy", "silver", "steady", "sunny", "swift", "vivid", "warm",
        )
        private val NOUNS = listOf(
            "acorn", "anchor", "badger", "beacon", "birch", "canyon", "cedar", "comet",
            "dolphin", "ember", "falcon", "fern", "glacier", "harbor", "heron", "island",
            "jasmine", "lantern", "maple", "meadow", "meteor", "ocean", "orchid", "pebble",
            "pine", "river", "robin", "summit", "thunder", "willow", "zephyr", "zinnia",
        )
    }
}
