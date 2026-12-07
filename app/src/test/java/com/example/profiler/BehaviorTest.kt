package com.example.profiler

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BehaviorTest {
    private val span = 20_000_000_000L  // 80 bins; the middle 10 s (40 bins) are used

    /** Every bin gets the same values; [early] replaces them in the first 5 s, which must be ignored. */
    private fun run(
        targetNs: Long = 10_000_000, mediaNs: Long = 0, displayFrames: Int = 0, sdk: Int? = 36,
        early: Long? = null, framesTable: MetricTable? = null,
    ): Inference {
        val starts = (0 until 80).map { it * 250_000_000L }
        val activity = MetricTable(starts.map { start ->
            val target = if (early != null && start < 5_000_000_000L) early else targetNs
            mapOf("start_ns" to "$start", "end_ns" to "${start + 250_000_000L}",
                "target_cpu_ns" to "$target", "display_cpu_ns" to "1000000",
                "media_cpu_ns" to "$mediaNs", "audio_cpu_ns" to "0", "device_cpu_ns" to "$target")
        })
        val frames = framesTable ?: MetricTable(starts.map { start ->
            mapOf("start_ns" to "$start", "display_frames" to "$displayFrames")
        })
        return inferBehavior(activity, frames, span, sdk)
    }

    @Test fun mediaDecodingMeansPlayback() =
        assertEquals(Workload.PLAYBACK, run(mediaNs = 50_000_000, displayFrames = 15).inferred)

    @Test fun continuousScreenUpdatesMeanScroll() =
        assertEquals(Workload.SCROLL, run(displayFrames = 12).inferred)  // 48 updates/s

    @Test fun occasionalScreenUpdatesMeanPageLoad() =
        assertEquals(Workload.PAGE_LOAD, run(displayFrames = 2).inferred)  // 8 updates/s

    @Test fun staticScreenAndLowCpuMeansIdle() {
        val inference = run(early = 200_000_000)  // busy only while switching apps
        assertEquals(Workload.IDLE, inference.inferred)
        assertEquals(0.04, inference.features!!.targetCpuCores, 1e-9)
    }

    @Test fun staticScreenWithBusyCpuIsUncertain() =
        assertNull(run(targetNs = 100_000_000).inferred)  // 0.4 cores

    @Test fun withoutFrameDataOnlyPlaybackCanBeInferred() {
        assertNull(run(displayFrames = 12, sdk = 30).inferred)
        assertNull(run(displayFrames = 12, framesTable = MetricTable(emptyList(), "Unavailable")).inferred)
        assertEquals(Workload.PLAYBACK, run(mediaNs = 50_000_000, sdk = 30).inferred)
    }

    @Test fun tooShortForTheWindowHasNoFeatures() {
        val activity = MetricTable(listOf(mapOf("start_ns" to "0", "target_cpu_ns" to "1")))
        val inference = inferBehavior(activity, MetricTable(emptyList()), 9_000_000_000L, 36)
        assertNull(inference.features)
        assertNull(inference.inferred)
    }

    @Test fun validationComparesWithTheLabel() {
        assertEquals("Matches the label", validation(run(displayFrames = 12), "scroll"))
        assertEquals("Does not match the label", validation(run(displayFrames = 12), "idle"))
        assertEquals("Not checked: no inference", validation(run(targetNs = 100_000_000), "idle"))
    }
}
