package com.shilapi.xcertplay

import android.view.KeyEvent
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class DiagnosticLogBufferTest {
    @Before
    fun setUp() {
        DiagnosticLogBuffer.resetForTest(1_000L)
        WheelKeyLog.reset()
        WheelKeyLog.mirror = null
    }

    @After
    fun tearDown() {
        WheelKeyLog.mirror = null
        WheelKeyLog.reset()
        DiagnosticLogBuffer.resetForTest()
    }

    @Test
    fun bootPinnedSurvives5000RollingLogsAndSessionInitResetsIndependently() {
        DiagnosticLogBuffer.record('E', "BOOT", "cold-start-failure-1", nowMillis = 1_100L)
        DiagnosticLogBuffer.record('I', "DISP", "initial-display-state", nowMillis = 1_200L)

        // Flood rolling buffer beyond capacity; bootPinned must remain intact.
        for (i in 1..5000) {
            DiagnosticLogBuffer.record('D', "GEN", "noisy-event-$i", nowMillis = 2_000L + i)
        }

        val (boot1, sess1, roll1) = DiagnosticLogBuffer.snapshots()
        assertTrue(boot1.any { it.message == "cold-start-failure-1" })
        assertTrue(boot1.any { it.message == "initial-display-state" })
        assertEquals(DiagnosticLogBuffer.ROLLING_MAX_ENTRIES, roll1.size)
        assertTrue(sess1.any { it.message == "cold-start-failure-1" })

        // New CarPlay session clears sessionInit without touching bootPinned.
        DiagnosticLogBuffer.beginSession(10_000L)
        DiagnosticLogBuffer.record('W', "HAB", "session2-hab-warn", nowMillis = 10_100L)

        val (boot2, sess2, _) = DiagnosticLogBuffer.snapshots()
        assertTrue(boot2.any { it.message == "cold-start-failure-1" })
        assertFalse(boot2.any { it.message == "session2-hab-warn" })
        assertEquals(1, sess2.size)
        assertEquals("session2-hab-warn", sess2.single().message)
    }

    @Test
    fun rollingCoalescesIdenticalErrorsAndThreadSafetyHolds() {
        repeat(10) { idx ->
            DiagnosticLogBuffer.record('E', "ECX", "same-error", nowMillis = 5_000L + idx * 500L)
        }
        val (_, _, roll) = DiagnosticLogBuffer.snapshots()
        assertEquals(1, roll.size)
        assertEquals(10, roll.single().times)

        val latch = CountDownLatch(4)
        for (t in 0 until 4) {
            thread {
                try {
                    repeat(200) { i ->
                        DiagnosticLogBuffer.record('I', "HOST", "t$t-$i", nowMillis = 20_000L + i)
                    }
                } finally {
                    latch.countDown()
                }
            }
        }
        assertTrue(latch.await(10, TimeUnit.SECONDS))
    }

    @Test
    fun wheelKeyLogPreservesReportAndInvokesMirrorOutsideLock() {
        WheelKeyLog.bound(1_000L)
        val unused = WheelKeyLog.press(KeyEvent.KEYCODE_DPAD_UP, 10, 1, kept = false, detail = null, text = false, nowMillis = 1_100L)
        assertTrue(unused)
        WheelKeyLog.keyReleased(KeyEvent.KEYCODE_DPAD_UP, 10, 1, " (held 420 ms)")

        val mirrored = ArrayList<String>()
        var reentrantReportSucceeded = false
        WheelKeyLog.mirror = { msg ->
            mirrored += msg
            // Proves mirror runs outside WheelKeyLog monitor (another thread reading report() does not deadlock).
            val t = thread {
                reentrantReportSucceeded = WheelKeyLog.report(true, 2_000L).isNotEmpty()
            }
            t.join(2_000L)
        }

        WheelKeyLog.note("Ecarx HUD: push icon=1 turnId=102 dist=50 road=Main", nowMillis = 1_200L)
        WheelKeyLog.note("Ecarx HUD: tla turn=2 dist=50 rc=true bytes=100", nowMillis = 1_250L)
        WheelKeyLog.note("HUD HAB: open failed 780x244 reason=habOpen=-1", nowMillis = 1_300L)

        assertEquals(listOf("HUD HAB: open failed 780x244 reason=habOpen=-1"), mirrored)
        assertTrue(reentrantReportSucceeded)

        val (boot, _, _) = DiagnosticLogBuffer.snapshots()
        assertFalse(boot.any { it.message.startsWith("Ecarx HUD: push") || it.message.startsWith("Ecarx HUD: tla") })
        assertTrue(boot.any { it.tag == "HAB" && it.level == 'E' })

        val report = WheelKeyLog.report(true, 2_000L)
        assertNotNull(report.firstOrNull { it.contains("key ${KeyEvent.KEYCODE_DPAD_UP}/10") && it.contains("held 420 ms") })
    }
}
