package com.passvault.core.testing

/** Desktop wall-clock measurements. Setup runs before each timer, including the warm-up. */
suspend fun benchmark(
    operation: String,
    rows: Int,
    ceilingMs: Long,
    bytes: () -> Long = { 0 },
    setup: suspend () -> Unit = {},
    action: suspend () -> Unit,
) {
    setup()
    action()
    val runtime = Runtime.getRuntime()
    fun usedHeap() = runtime.totalMemory() - runtime.freeMemory()
    val deltas = mutableListOf<Long>()
    val times = List(5) {
        setup()
        val heap = usedHeap()
        val start = System.nanoTime()
        action()
        val elapsed = (System.nanoTime() - start) / 1_000_000.0
        deltas += usedHeap() - heap
        elapsed
    }.sorted()
    val median = times[2]
    val rate = bytes() / 1_000.0 / median
    println(
        """{"operation":"$operation","rows":$rows,"p50_ms":$median,"p95_ms":${times.last()},""" +
            """"median_heap_delta_bytes":${deltas.sorted()[2]},"MB_per_s":$rate}""",
    )
    check(times.last() <= ceilingMs) { "$operation p95 exceeded ${ceilingMs}ms: $times" }
}
