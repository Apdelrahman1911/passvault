package com.passvault.feature.health.presentation

import com.passvault.core.testing.benchmark
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

class PasswordHealthScaleBenchmarkTest {
    @Test
    fun analyze() = runBlocking {
        for (size in listOf(1_000, 5_000)) {
            val credentials = List(size) { i ->
                healthInput("credential-$i", "Synthetic!${i * 7919 % (size / 2)}")
            }
            try {
                benchmark("health_analysis", size, 15_000) {
                    val result = buildHealthAnalysis(credentials, TEST_NOW)
                    assertEquals(size, result.totalAnalyzed)
                    assertEquals(size / 2, result.duplicatePasswords.size)
                }
            } finally {
                credentials.forEach { it.password?.clear() }
            }
        }
    }
}
