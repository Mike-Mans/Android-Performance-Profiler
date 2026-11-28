package com.example.profiler

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

// Excerpts of real output from a Pixel 9a (Android 16), 2026-11-25.
class EnergyTest {
    private val battery = """
        Current Battery Service state:
          AC powered: false
          USB powered: false
          Wireless powered: false
          Dock powered: false
          Max charging current: 0
          Charge counter: 4900000
          status: 3
          level: 93
          voltage: 4371
          temperature: 296
    """.trimIndent()

    private val batterystats = """
          Estimated power use (mAh):
            Capacity: 5042, Computed drain: 0, actual drain: 0
            Global
            screen: 2.95 apps: 2.95
          UID u0a305: 6.80 fg: 3.97 (1m 58s 531ms) bg: 0.0685 cached: 0.0619 (1s 863ms)
              screen=2.70 cpu=3.89 cpu:fg=3.77 cpu:bg=0.0645 wifi=0.0214 wifi:fg=0.0207 GPU=0.184 GPU:fg=0.178
              (on battery, screen on) screen=2.70 cpu=3.89
          UID 1000: 2.33 bg: 2.33
              cpu=2.22 cpu:bg=2.22

          Resource Power Manager Stats
          UID u0a999: 1.00
    """.trimIndent()

    @Test fun dumpsysBatteryIsParsed() {
        assertEquals(BatteryStatus(plugged = false, levelPct = 93, temperatureC = 29.6), parseDumpsysBattery(battery))
        assertEquals(true, parseDumpsysBattery(battery.replace("USB powered: false", "USB powered: true")).plugged)
        assertEquals(BatteryStatus(null, null, null), parseDumpsysBattery("unexpected"))
    }

    @Test fun uidIsFormattedLikeBatterystats() {
        assertEquals("u0a305", batteryStatsUid(10305))
        assertEquals("1000", batteryStatsUid(1000))
        assertEquals("u10a5", batteryStatsUid(1_010_005))
    }

    @Test fun targetLineAndComponentsArePicked() {
        val estimate = parseAppEstimate(batterystats, 10305)
        assertEquals(6.80, estimate.reading.value!!, 1e-9)
        // Per-state splits such as cpu:fg are not components.
        assertEquals(listOf("screen" to 2.70, "cpu" to 3.89, "wifi" to 0.0214, "GPU" to 0.184), estimate.components)
    }

    // A row as battery.sql returns it on the Pixel 9a.
    private val charge = mapOf("name" to "batt.charge_uah", "sample_count" to "480",
        "first_offset_ns" to "93173909", "last_offset_ns" to "119736631284",
        "first_value" to "4535000.000000", "last_value" to "4512500.000000",
        "delta" to "-22500.000000", "mean_value" to "4524630.208333")
    private val idleTpu = charge + mapOf("name" to "power.rails.tpu", "delta" to "0.000000")

    @Test fun counterRulesFollowT5() {
        assertNull(counterUnsupportedReason(charge, charging = false, cumulative = true))
        assertNull(counterUnsupportedReason(charge, charging = false, cumulative = false))
        assertEquals("not recorded by this phone", counterUnsupportedReason(null, false, true))
        assertEquals("phone was charging", counterUnsupportedReason(charge, true, true))
        assertEquals("charging state unknown", counterUnsupportedReason(charge, null, true))
        assertEquals("counter did not change during the run", counterUnsupportedReason(idleTpu, false, true))
        assertEquals("not enough samples to measure a change",
            counterUnsupportedReason(charge + ("sample_count" to "1"), false, true))
        assertEquals("invalid data returned by the phone",
            counterUnsupportedReason(charge + ("delta" to "NaN"), false, true))
    }

    @Test fun missingTargetIsUnsupportedNotZero() {
        // u0a999 appears only after the section's blank line, so it must not match.
        val missing = parseAppEstimate(batterystats, 10999)
        assertNull(missing.reading.value)
        assertEquals("no estimate listed for UID u0a999", missing.reading.unsupported)
        assertNull(parseAppEstimate("no section here", 10305).reading.value)
    }
}
