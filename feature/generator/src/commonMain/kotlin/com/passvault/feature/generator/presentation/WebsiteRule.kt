package com.passvault.feature.generator.presentation

internal val domainPattern = Regex("""(?:[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?\.)+[a-zA-Z]{2,63}""")

data class WebsiteRule(
    val domain: String = "",
    val minimum: String = "16",
    val maximum: String = "64",
    val required: String = "",
    val forbidden: String = "",
) {
    override fun toString() = "WebsiteRule([REDACTED])"

    val valid: Boolean get() {
        val low = minimum.toIntOrNull() ?: return false
        val high = maximum.toIntOrNull() ?: return false
        return domain.matches(domainPattern) && low in 8..high && high <= 128 &&
            ('!'..'~').any { it !in forbidden } &&
            required.all { it.code in 33..126 && it !in forbidden } && required.toSet().size <= high
    }
}

internal suspend fun WebsiteRule.generate(preferredLength: Int, randomIndex: suspend (Int) -> Int): String {
    require(valid)
    val alphabet = ('!'..'~').filterNot { it in forbidden }
    require(alphabet.isNotEmpty())
    val mandatory = required.toSet()
    val length = preferredLength.coerceIn(minimum.toInt(), maximum.toInt()).coerceAtLeast(mandatory.size)
    val output = CharArray(length)
    try {
        mandatory.forEachIndexed { index, character -> output[index] = character }
        for (index in mandatory.size until length) output[index] = alphabet[randomIndex(alphabet.size)]
        for (index in output.lastIndex downTo 1) {
            val other = randomIndex(index + 1)
            val temporary = output[index]
            output[index] = output[other]
            output[other] = temporary
        }
        return output.concatToString()
    } finally {
        output.fill(Char.MIN_VALUE)
    }
}
