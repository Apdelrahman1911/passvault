package com.passvault.core.devtools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Bound nesting before tree allocation and reject duplicate member names, including escaped aliases. */
internal fun parseBoundedJson(input: String): JsonObject {
    val scopes = ArrayDeque<MutableSet<String>>()
    var offset = 0
    while (offset < input.length) {
        when (input[offset]) {
            '{', '[' -> {
                require(scopes.size < 8)
                scopes.addLast(mutableSetOf())
            }
            '}', ']' -> {
                require(scopes.isNotEmpty())
                scopes.removeLast()
            }
            '"' -> {
                val end = stringEnd(input, offset)
                var next = end + 1
                while (next < input.length && input[next].isWhitespace()) next++
                if (input.getOrNull(next) == ':') {
                    val name = Json.parseToJsonElement(input.substring(offset, end + 1)).jsonPrimitive.content
                    require(scopes.lastOrNull()?.add(name) == true)
                }
                offset = end
            }
        }
        offset++
    }
    require(scopes.isEmpty())
    return Json.parseToJsonElement(input).jsonObject
}

private fun stringEnd(input: String, start: Int): Int {
    var position = start + 1
    while (position < input.length && input[position] != '"') {
        if (input[position] == '\\') position++
        position++
    }
    require(position < input.length)
    return position
}
