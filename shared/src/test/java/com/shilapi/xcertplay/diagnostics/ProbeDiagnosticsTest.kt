package com.shilapi.xcertplay.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ProbeDiagnosticsTest {
    @Before fun setUp() = ProbeDiagnostics.resetForTest()

    @Test fun emptyStateReportsNone() {
        val lines = ProbeDiagnostics.reportLines(nowMillis = 1_000_000L)
        assertTrue(lines.any { it.startsWith("Touch HID forwarded: none") })
        assertTrue(lines.any { it.startsWith("Decoder snapshot: none") })
        assertTrue(lines.any { it.startsWith("Connection events: none") })
        assertTrue(lines.any { it.contains("highPerformance=unknown") })
    }

    @Test fun touchRateCountsPeakAndWindow() {
        val base = 1_700_000_000_000L
        repeat(30) { ProbeDiagnostics.touchForwarded(base + it) }
        repeat(10) { ProbeDiagnostics.touchForwarded(base + 1_000 + it) }
        val line = ProbeDiagnostics.reportLines(nowMillis = base + 2_000)
            .first { it.startsWith("Touch HID forwarded:") }
        assertTrue(line, line.contains("total=40"))
        assertTrue(line, line.contains("last60s=40"))
        assertTrue(line, line.contains("peakPerSecond60s=30"))
        assertTrue(line, line.contains("avgPerSecond10s=4.0"))
    }

    @Test fun touchBucketsExpireAfterSixtySeconds() {
        val base = 1_700_000_000_000L
        repeat(5) { ProbeDiagnostics.touchForwarded(base) }
        val line = ProbeDiagnostics.reportLines(nowMillis = base + 61_000)
            .first { it.startsWith("Touch HID forwarded:") }
        assertTrue(line, line.contains("total=5"))
        assertTrue(line, line.contains("last60s=0"))
        assertTrue(line, line.contains("peakPerSecond60s=0"))
    }

    @Test fun connectionEventsAreBoundedDedupedAndSanitized() {
        ProbeDiagnostics.connectionEvent("Failed", "cause=UNKNOWN/startup=none/wifiReset=false", 1_000L)
        ProbeDiagnostics.connectionEvent("Failed", "cause=UNKNOWN/startup=none/wifiReset=false", 2_000L)
        val deduped = ProbeDiagnostics.reportLines(nowMillis = 2_500L).joinToString("\n")
        assertEquals(1, deduped.split("cause=UNKNOWN").size - 1)
        repeat(40) { ProbeDiagnostics.connectionEvent("Stage$it", nowMillis = 3_000L + it) }
        ProbeDiagnostics.connectionEvent("Bad Event!", "ssid=Home Net 192.168.1.1", 9_000L)
        val lines = ProbeDiagnostics.reportLines(nowMillis = 10_000L)
            .filter { it.startsWith("Connection events") }
        val joined = lines.joinToString("\n")
        assertFalse(joined.contains("Stage0 "))
        assertTrue(joined.contains("Stage39"))
        assertFalse(joined.contains("Home"))
        assertFalse(joined.contains("192.168"))
        assertTrue(lines.all { it.length < 700 })
    }

    @Test fun wifiLockStateAndDecoderSnapshotAreReported() {
        ProbeDiagnostics.wifiLockState(highPerformanceHeld = true, lowLatencyHeld = true, acquired = true, nowMillis = 5_000L)
        ProbeDiagnostics.wifiLockFailure()
        ProbeDiagnostics.decoderSnapshot(
            name = "c2.qti.hevc.decoder", mime = "video/hevc", width = 2560, height = 1440,
            hardware = true, fpsLower = 1, fpsUpper = 240, operatingRate = 60, nowMillis = 6_000L,
        )
        val lines = ProbeDiagnostics.reportLines(nowMillis = 7_000L)
        assertTrue(lines.any {
            it.contains("highPerformance=held") && it.contains("lowLatency=held") &&
                it.contains("acquires=1") && it.contains("failures=1")
        })
        assertTrue(lines.any {
            it.contains("decoder=c2.qti.hevc.decoder") && it.contains("size=2560x1440") &&
                it.contains("supportedFps=1..240") && it.contains("operatingRate=60")
        })
    }
}
