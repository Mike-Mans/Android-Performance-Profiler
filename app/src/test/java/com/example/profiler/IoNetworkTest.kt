package com.example.profiler

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class IoNetworkTest {
    private fun row(bytes: String) = mapOf("start_ns" to "0", "end_ns" to "250000000", "rx" to bytes)

    @Test fun bytesBecomeARatePerSecond() =
        assertEquals(8.0, rateSeries(MetricTable(listOf(row("2000"))), "rx", 1e3)!!.single().value, 1e-9)

    @Test fun malformedRowsAreNotPlotted() =
        assertNull(rateSeries(MetricTable(listOf(row("2000"), row("x"))), "rx", 1e3))
}
