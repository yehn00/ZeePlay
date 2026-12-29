package com.shilapi.xcertplay.media

import android.util.Log
import java.util.Locale

/** Five-second video counters that separate network/iPhone gaps from decoder throughput. */
internal class VideoStats(
    private val label: String = "",
    private val nanoTime: () -> Long = System::nanoTime,
) {
    private var windowStartNs = nanoTime()
    private var lastArrivalNs = 0L
    private var received = 0
    private var rendered = 0
    private var recoveries = 0
    private var inputWaits = 0
    private var catchUpDrops = 0
    private var surfaceCallbacks = 0
    private var recoveryReason = ""
    private var bytes = 0L
    private var maxArrivalGapNs = 0L
    private var touchSamples = 0
    private var touchLatencySumNs = 0L
    private var maxTouchLatencyNs = 0L
    private val decodeMicros = IntArray(1024)
    private var decodeSamples = 0
    private var late = 0
    private var pacingDelayNanos = 0L
    // Frames queued into the decoder minus frames dequeued from it: how many the decoder is
    // holding back (攒帧). Sampled at each output; reset with the window.
    private var inFlight = 0
    private var inFlightMax = 0
    private var inFlightSum = 0L
    private var inFlightSamples = 0

    @Synchronized fun onReceived(size: Int) {
        val now = nanoTime()
        val gap = now - lastArrivalNs
        if (lastArrivalNs != 0L) maxArrivalGapNs = maxOf(maxArrivalGapNs, gap)
        lastArrivalNs = now
        // Touches only change the main screen; a second stream must not consume their samples.
        val touchLatency = if (label.isEmpty()) TouchLatencyProbe.onFrame(now) else -1L
        if (touchLatency >= 0) {
            touchSamples++
            touchLatencySumNs += touchLatency
            maxTouchLatencyNs = maxOf(maxTouchLatencyNs, touchLatency)
        }
        received++
        bytes += size
    }

    @Synchronized fun onRendered() { rendered++ }

    @Synchronized fun onRecovery(reason: String) {
        recoveries++
        recoveryReason = reason
    }

    @Synchronized fun onInputWait() { inputWaits++ }
    @Synchronized fun onCatchUpDrop() { catchUpDrops++ }
    @Synchronized fun onSurfaceCallback() { surfaceCallbacks++ }

    /** Time from queueing a frame into the decoder to dequeueing its output. */
    @Synchronized fun onDecodeLatency(ns: Long) {
        if (decodeSamples < decodeMicros.size) decodeMicros[decodeSamples++] = (ns / 1000).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
    }

    /** A paced frame left the decoder after its display time and was shown at once. */
    @Synchronized fun onLate() { late++ }

    /** A frame was queued into the decoder. */
    @Synchronized fun onQueued() {
        inFlight++
        inFlightMax = maxOf(inFlightMax, inFlight)
    }

    /** A frame was dequeued from the decoder; samples how many it still holds. */
    @Synchronized fun onDequeued() {
        if (inFlight > 0) inFlight--
        inFlightSum += inFlight
        inFlightSamples++
    }

    /** The decoder was released or replaced; frames it still held will never come out. */
    @Synchronized fun onDecoderReset() {
        inFlight = 0
    }

    /** Smooth video's current display delay ([PacingDelay]). */
    @Synchronized fun onPacingDelay(ns: Long) { pacingDelayNanos = ns }

    private fun decodeSummary(): String {
        if (decodeSamples == 0 && inFlightSamples == 0) return ""
        val delay = if (pacingDelayNanos > 0) " delay=%dms".format(pacingDelayNanos / 1_000_000) else ""
        val held = if (inFlightSamples == 0) "" else
            " heldAvg=%.1f heldMax=%d".format(Locale.US, inFlightSum.toDouble() / inFlightSamples, inFlightMax)
        if (decodeSamples == 0) return held + delay
        val sorted = decodeMicros.copyOf(decodeSamples).also { it.sort() }
        fun percentileMs(p: Int) = sorted[(decodeSamples - 1) * p / 100] / 1000
        return " decode p50=%dms p90=%dms n=%d late=%d".format(
            percentileMs(50), percentileMs(90), decodeSamples, late) + held + delay
    }

    @Synchronized fun logIfDue(): String? {
        val now = nanoTime()
        val elapsedNs = now - windowStartNs
        if (elapsedNs < WINDOW_NS) return null
        val seconds = elapsedNs / 1e9
        if (lastArrivalNs == 0L && received == 0 && rendered == 0 && surfaceCallbacks == 0 && touchSamples == 0 &&
            recoveries == 0 && inputWaits == 0 && catchUpDrops == 0) {
            windowStartNs = now
            return null
        }
        val touchAvgMs = if (touchSamples == 0) -1 else touchLatencySumNs / touchSamples / 1_000_000
        val line = ("video stats$label rx=%.1ffps shown=%.1ffps maxGap=%dms kbps=%d recoveries=%d " +
            "touch2frame avg=%dms max=%dms n=%d touchSendMax=%dms").format(
            received / seconds, rendered / seconds, maxArrivalGapNs / 1_000_000,
            (bytes * 8 / 1000 / seconds).toLong(), recoveries,
            touchAvgMs, maxTouchLatencyNs / 1_000_000, touchSamples, TouchLatencyProbe.maxSendNs / 1_000_000,
        ) + " sinceRx=${if (lastArrivalNs == 0L) -1 else (now - lastArrivalNs) / 1_000_000}ms" +
            " inputWait60ms=$inputWaits catchUpDrops=$catchUpDrops surfaceCallbacks=$surfaceCallbacks" +
            (if (recoveryReason.isEmpty()) "" else " lastRecovery=[$recoveryReason]") + decodeSummary()
        TouchLatencyProbe.maxSendNs = 0
        Log.i(TAG, line)
        windowStartNs = now
        received = 0; rendered = 0; recoveries = 0; bytes = 0; maxArrivalGapNs = 0
        inputWaits = 0; catchUpDrops = 0; surfaceCallbacks = 0; recoveryReason = ""
        touchSamples = 0; touchLatencySumNs = 0; maxTouchLatencyNs = 0
        decodeSamples = 0; late = 0
        inFlightMax = inFlight; inFlightSum = 0; inFlightSamples = 0
        return line
    }

    private companion object {
        const val TAG = "DiPlay-VideoStats"
        const val WINDOW_NS = 5_000_000_000L
    }
}
