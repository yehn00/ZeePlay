package com.shilapi.xcertplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ZeekrPerformanceTimerTest {
    @Test fun zeroTo100AutoArmsLaunchesAndInterpolatesExactTime() {
        val timer = PerformanceTimer(PerfMode.ZERO_TO_100)
        // Stationary speed <= 1.0 auto-arms.
        var snap = timer.onSpeedSample(0.0, 1_000L)
        assertEquals(PerfPhase.ARMED, snap.phase)

        // Small creep <= 2.0 stays armed.
        snap = timer.onSpeedSample(1.8, 1_200L)
        assertEquals(PerfPhase.ARMED, snap.phase)

        // Constant acceleration of 20 km/h per second from 0 km/h:
        // crosses 2 km/h at t=1100ms, crosses 100 km/h at t=6000ms -> elapsed = 4900ms.
        // Wait: use clean exact trajectory after t=1000ms.
        timer.reset()
        snap = timer.onSpeedSample(0.0, 2_000L)
        assertEquals(PerfPhase.ARMED, snap.phase)
        for (i in 1..6) {
            val ts = 2_000L + i * 1_000L
            val v = i * 20.0
            snap = timer.onSpeedSample(v, ts)
        }
        assertEquals(PerfPhase.FINISHED, snap.phase)
        val result = snap.lastResult!!
        assertEquals(PerfMode.ZERO_TO_100, result.mode)
        // Launch crossed 2.0 km/h at 2100ms, target 100 km/h hit at 7000ms => 4900ms.
        assertEquals(4_900L, result.elapsedMs)
        assertEquals(100.0, result.trapSpeedKmh, 0.001)
        // Integrated distance from v=2 to 100 km/h over 4.9s: avg=51/3.6 m/s * 4.9s = 69.4167m
        assertEquals((51.0 / 3.6) * 4.9, result.distanceM, 0.25)
        assertTrue(result.avgAccelG in 0.5..0.65)
    }

    @Test fun zeroTo60InterpolatesBetweenSamples() {
        val timer = PerformanceTimer(PerfMode.ZERO_TO_60)
        assertEquals(PerfPhase.ARMED, timer.onSpeedSample(0.5, 1_000L).phase)
        // Crossing 2 km/h at 1000 + (1.5 / 19.5) * 1000 ≈ 1076.92ms
        timer.onSpeedSample(20.0, 2_000L)
        timer.onSpeedSample(50.0, 3_000L)
        // Crossing 60 km/h between 50@3000 and 70@4000 => 3500ms
        val snap = timer.onSpeedSample(70.0, 4_000L)
        assertEquals(PerfPhase.FINISHED, snap.phase)
        val expectedLaunch = 1_000.0 + (2.0 - 0.5) / (20.0 - 0.5) * 1_000.0
        val expectedMs = (3_500.0 - expectedLaunch)
        assertEquals(expectedMs, snap.lastResult!!.elapsedMs.toDouble(), 2.0)
        assertEquals(60.0, snap.lastResult!!.trapSpeedKmh, 0.001)
    }

    @Test fun quarterMileIntegrates400MetersAtConstantSpeed() {
        val timer = PerformanceTimer(PerfMode.QUARTER_MILE)
        assertEquals(PerfPhase.ARMED, timer.onSpeedSample(0.0, 1_000L).phase)
        // Jump straight to 144 km/h (40 m/s): launches at t=1000 + (2/144)*1000 ≈ 1013.9ms.
        // Simpler: launch with 36 km/h (10 m/s), then cruise at 144 km/h (40 m/s).
        timer.onSpeedSample(36.0, 2_000L)
        var snap: PerfSnapshot? = null
        var t = 2_000L
        repeat(15) {
            t += 1_000L
            snap = timer.onSpeedSample(144.0, t)
            if (snap!!.phase == PerfPhase.FINISHED) return@repeat
        }
        assertNotNull(snap)
        assertEquals(PerfPhase.FINISHED, snap!!.phase)
        val result = snap!!.lastResult!!
        assertEquals(400.0, result.distanceM, 0.001)
        assertEquals(144.0, result.trapSpeedKmh, 0.1)
        assertTrue(result.elapsedMs in 10_000L..12_500L)
    }

    @Test fun braking100To0ComputesDistanceAndTime() {
        val timer = PerformanceTimer(PerfMode.BRAKE_100_TO_0)
        // Below 100 stays IDLE.
        assertEquals(PerfPhase.IDLE, timer.onSpeedSample(80.0, 1_000L).phase)
        // Reaches 104 km/h -> auto-arms.
        assertEquals(PerfPhase.ARMED, timer.onSpeedSample(104.0, 2_000L).phase)
        // Constant decel: 100 km/h at 3000ms, 50 at 4500ms, 0 at 6000ms => 3.0s, distance = (50/3.6)*3 = 41.67m
        assertEquals(PerfPhase.ARMED, timer.onSpeedSample(100.0, 3_000L).phase)
        assertEquals(PerfPhase.RUNNING, timer.onSpeedSample(50.0, 4_500L).phase)
        val snap = timer.onSpeedSample(0.0, 6_000L)
        assertEquals(PerfPhase.FINISHED, snap.phase)
        val result = snap.lastResult!!
        assertEquals(3_000L, result.elapsedMs)
        assertEquals((50.0 / 3.6) * 3.0, result.distanceM, 0.25)
        assertEquals(104.0, result.peakSpeedKmh, 0.001)
        assertTrue(result.avgAccelG in 0.9..1.0)
    }

    @Test fun invalidNonMonotonicAndStaleReadingsAreRejected() {
        val timer = PerformanceTimer(PerfMode.ZERO_TO_100)
        assertTrue(timer.onSpeedSample(null, 1_000L).sampleStale)
        assertTrue(timer.onSpeedSample(Double.NaN, 1_100L).sampleStale)
        assertTrue(timer.onSpeedSample(Double.POSITIVE_INFINITY, 1_200L).sampleStale)
        assertTrue(timer.onSpeedSample(-5.0, 1_300L).sampleStale)
        assertTrue(timer.onSpeedSample(400.0, 1_400L).sampleStale)
        assertEquals(PerfPhase.IDLE, timer.phase)

        // Valid arm & launch.
        assertEquals(PerfPhase.ARMED, timer.onSpeedSample(0.0, 2_000L).phase)
        assertEquals(PerfPhase.RUNNING, timer.onSpeedSample(20.0, 2_500L).phase)

        // Non-monotonic timestamp ignored.
        val nonMono = timer.onSpeedSample(120.0, 2_400L)
        assertTrue(nonMono.sampleStale)
        assertEquals(PerfPhase.RUNNING, nonMono.phase)
        assertNull(nonMono.lastResult)

        // Huge stale gap (> 2000ms) while running must NOT finish run.
        val staleGap = timer.onSpeedSample(120.0, 6_000L)
        assertTrue(staleGap.sampleStale)
        assertEquals(PerfPhase.RUNNING, staleGap.phase)
        assertNull(staleGap.lastResult)

        // checkStaleness flags timeout when samples stop arriving.
        val timedOut = timer.checkStaleness(6_000L)
        assertTrue(timedOut.sampleStale)
    }
}
