package com.passvault.shared.navigation.adapters

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class MigrationControlsTest {
    @Test
    fun translatesVisibleOneBasedColumnsToParserIndices() {
        assertEquals(mapOf("title" to 1, "username" to 0), csvMapping("title=2, username=1").columns)
        assertEquals(emptyMap(), csvMapping("").columns)
    }

    @Test
    fun rejectsUnknownOrDuplicateColumns() {
        for (input in listOf("title=0", "password=x", "bad=1", "title=1,title=2", "title=1,password=1")) {
            assertFailsWith<IllegalArgumentException> { csvMapping(input) }
        }
    }
}
