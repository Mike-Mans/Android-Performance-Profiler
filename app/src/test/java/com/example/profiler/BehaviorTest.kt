package com.example.profiler

import org.junit.Assert.assertEquals
import org.junit.Test

class BehaviorTest {
    private val idle = BehaviorFeatures(
        videoMah = 0.0, multimediaMw = 5.0, aocMw = 5.0, screenFps = 0.0, gpuMw = 2.0, rssGrowthMib = 0.5,
        rssStepSdMib = 1.0, targetCpuCores = 0.1, deviceCpuCores = 0.9, batteryMw = 1400.0, pssRangeMib = 50.0,
    )
    private val scroll = idle.copy(screenFps = 50.0, gpuMw = 24.0, rssGrowthMib = 150.0, rssStepSdMib = 15.0,
        targetCpuCores = 0.5)
    private val playback = idle.copy(videoMah = 0.4, multimediaMw = 40.0, aocMw = 30.0, screenFps = 60.0)
    private val pageLoad = idle.copy(screenFps = 8.0, rssStepSdMib = 30.0, targetCpuCores = 0.3)

    @Test fun eachActivityFiresOnlyItsDetector() {
        assertEquals(setOf(Workload.IDLE), classify(idle).inferred)
        assertEquals(setOf(Workload.SCROLL), classify(scroll).inferred)
        assertEquals(setOf(Workload.PLAYBACK), classify(playback).inferred)
        assertEquals(setOf(Workload.PAGE_LOAD), classify(pageLoad).inferred)
    }

    @Test fun animationWithoutMemoryGrowthIsNoneOfTheFour() {
        val inference = classify(scroll.copy(rssGrowthMib = 1.0))
        assertEquals("None of the four", inference.summary)
        assertEquals("Does not match fully: missed Idle", validation(inference, "idle"))
    }

    @Test fun severalDetectorsCanFireTogether() {
        val inference = classify(scroll.copy(rssStepSdMib = 30.0))
        assertEquals(setOf(Workload.PAGE_LOAD, Workload.SCROLL), inference.inferred)
        assertEquals("Matches the label", validation(inference, "page_load+scroll"))
        assertEquals("Does not match fully: missed Playback · false alarm Page load",
            validation(inference, "scroll+playback"))
    }

    @Test fun idleCannotBeCombinedWithOtherLabels() {
        assertEquals("page_load+scroll", toggleWorkload("scroll", Workload.PAGE_LOAD))
        assertEquals("idle", toggleWorkload("page_load+scroll", Workload.IDLE))
        assertEquals("scroll", toggleWorkload("idle", Workload.SCROLL))
        assertEquals("scroll", toggleWorkload("scroll", Workload.SCROLL))
    }

    @Test fun missingRailsLeaveOnlyUndecidedDetectorsOpen() {
        fun noRails(f: BehaviorFeatures) = f.copy(multimediaMw = null, aocMw = null, gpuMw = null)
        assertEquals(setOf(Workload.IDLE), classify(noRails(idle)).inferred)  // other checks already say no
        val inference = classify(noRails(scroll))
        assertEquals("Uncertain", inference.summary)
        assertEquals("Does not match fully: unknown Scroll", validation(inference, "scroll"))
    }

    @Test fun decisionPathStopsAtTheDecidingCheck() {
        fun path(f: BehaviorFeatures, workload: Workload) =
            checksOnPath(classify(f).detectors.first { it.workload == workload })
        assertEquals(listOf(true, false, false), path(idle, Workload.SCROLL))     // screen is static
        assertEquals(listOf(true, true, false), path(playback, Workload.PLAYBACK))  // first rail passed
        assertEquals(listOf(true, true, true), path(playback.copy(multimediaMw = 5.0), Workload.PLAYBACK))
    }
}
