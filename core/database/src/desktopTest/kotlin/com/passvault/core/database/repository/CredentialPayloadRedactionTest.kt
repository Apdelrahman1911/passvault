package com.passvault.core.database.repository

import kotlin.test.Test
import kotlin.test.assertEquals

class CredentialPayloadRedactionTest {
    @Test
    fun `serialized credential payloads redact every field`() {
        val types = CredentialRepositoryImpl::class.java.declaredClasses
            .filter { type -> type.declaredClasses.any { it.simpleName == "\$serializer" } }
        check(types.isNotEmpty())
        for (type in types) {
            val payload = sample(type)
            assertEquals("${type.simpleName}([REDACTED])", payload.toString())
        }
    }

    private fun sample(type: Class<*>): Any = when (type) {
        String::class.java -> "sentinel-secret"
        List::class.java -> listOf("sentinel-secret")
        Boolean::class.javaPrimitiveType -> true
        Int::class.javaPrimitiveType, Int::class.javaObjectType -> 1
        Long::class.javaPrimitiveType, Long::class.javaObjectType -> 1L
        else -> {
            val constructor = type.declaredConstructors.firstOrNull { !it.isSynthetic && it.parameterCount > 0 }
                ?: type.declaredConstructors.single { !it.isSynthetic && it.parameterCount == 0 }
            constructor.isAccessible = true
            constructor.newInstance(*constructor.parameterTypes.map(::sample).toTypedArray())
        }
    }
}
