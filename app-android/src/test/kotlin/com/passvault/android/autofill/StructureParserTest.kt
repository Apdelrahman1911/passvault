package com.passvault.android.autofill

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class StructureParserTest {
    @Test
    fun traversalChecksFrontierBeforeAllocatingChildren() {
        StructureParser.checkBounds(32, 4095, 0, 1)
        assertFailsWith<IllegalArgumentException> { StructureParser.checkBounds(33, 34, 0, 0) }
        assertFailsWith<IllegalArgumentException> { StructureParser.checkBounds(1, 4095, 1, 1) }
        assertFailsWith<IllegalArgumentException> { StructureParser.checkBounds(0, 1, 0, Int.MAX_VALUE) }
    }

    @Test
    fun recognizesLoginSignupAndOtpHints() {
        for ((hint, role) in mapOf(
            "username" to FieldRole.USERNAME, "email" to FieldRole.EMAIL,
            "current-password" to FieldRole.CURRENT_PASSWORD, "new-password" to FieldRole.NEW_PASSWORD,
            "one-time-code" to FieldRole.OTP,
        )) assertEquals(role, StructureParser.classify(emptyMap(), listOf(hint), 0))
        assertNull(StructureParser.classify(emptyMap(), emptyList(), 2))
    }

    @Test
    fun changeUsesOneConfirmationAndRejectsAdditionalPasswords() {
        val fields = mutableMapOf<FieldRole, Int>()
        StructureParser.addField(fields, FieldRole.CURRENT_PASSWORD, 1)
        StructureParser.addField(fields, FieldRole.NEW_PASSWORD, 2)
        StructureParser.addField(fields, FieldRole.NEW_PASSWORD, 3)
        assertEquals(3, fields[FieldRole.CONFIRM_PASSWORD])
        assertFailsWith<IllegalArgumentException> { StructureParser.addField(fields, FieldRole.NEW_PASSWORD, 4) }
    }

    @Test
    fun ignoresHiddenReadonlyAndExcludedFields() {
        for (attrs in listOf(mapOf("type" to "hidden"), mapOf("readonly" to ""), mapOf("disabled" to ""))) {
            assertNull(StructureParser.classify(attrs, listOf("username"), 0))
        }
        assertNull(StructureParser.classify(emptyMap(), listOf("off", "email"), 0))
        assertFailsWith<IllegalArgumentException> {
            StructureParser.classify(emptyMap(), listOf("username", "password"), 0)
        }
    }
}
