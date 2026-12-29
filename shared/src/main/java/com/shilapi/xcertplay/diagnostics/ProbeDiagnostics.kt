package com.shilapi.xcertplay.diagnostics

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Probe measurements for the diagnostic report (settings page view/export): forwarded touch rate,
 * connection stage events, Wi-Fi lock state and the last decoder snapshot.
 *
 * Collection only: nothing here changes defaults, retries or recovery, and nothing logs per event.
 * State is bounded (a 60-second touch bucket ring, the last [MAX_CONNECTION_EVENTS] events, one
 * decoder snapshot) and holds no SSID, password, address or device identifier: callers pass stage
 * and enum names, and every token is reduced to `[A-Za-z0-9._/+-]` before it is kept. Report lines
 * still pass through the report's redactor like every other line.
 */
object ProbeDiagnostics {
    private const val MAX_CONNECTION_EVENTS = 32
    private const val TOUCH_BUCKET_SECONDS = 60

    private data class ConnectionEvent(val atMillis: Long, val line: String)

    private val connectionEvents = ArrayDeque<ConnectionEvent>()
    private val touchBuckets = LongArray(TOUCH_BUCKET_SECONDS)
    private val touchBucketSeconds = LongArray(TOUCH_BUCKET_SECONDS) { Long.MIN_VALUE }
    private var touchForwardedTotal = 0L
    private var touchLastMillis = 0L

    private var wifiHighPerformanceHeld: Boolean? = null
    private var wifiLowLatencyHeld: Boolean? = null
    private var wifiStateSinceMillis = 0L
    private var wifiAcquireCount = 0
    private var wifiReleaseCount = 0
    private var wifiFailureCount = 0

    private var decoderLine: String? = null
    private var decoderAtMillis = 0L

    /** One touch HID report actually forwarded to the iPhone; counted, never logged per event. */
    @Synchronized
    fun touchForwarded(nowMillis: Long = System.currentTimeMillis()) {
        touchLastMillis = nowMillis
        touchForwardedTotal++
        val second = nowMillis / 1_000
        val slot = ((second % TOUCH_BUCKET_SECONDS) + TOUCH_BUCKET_SECONDS).toInt() % TOUCH_BUCKET_SECONDS
        if (touchBucketSeconds[slot] != second) {
            touchBucketSeconds[slot] = second
            touchBuckets[slot] = 0
        }
        touchBuckets[slot]++
    }

    /**
     * One connection stage transition or session end. [event] and [detail] must be stage/enum
     * names, never a peer name, address or free-form message.
     */
    @Synchronized
    fun connectionEvent(event: String, detail: String? = null, nowMillis: Long = System.currentTimeMillis()) {
        // Defence in depth: a detail naming a credential or network is dropped whole, never kept.
        val safeDetail = detail?.takeUnless { SECRET_KEY.containsMatchIn(it) }
        val line = token(event) + (safeDetail?.let { " ${token(it)}" } ?: "")
        if (connectionEvents.lastOrNull()?.line == line) return
        connectionEvents.addLast(ConnectionEvent(nowMillis, line))
        while (connectionEvents.size > MAX_CONNECTION_EVENTS) connectionEvents.removeFirst()
    }

    /** The Wi-Fi performance lock state after an acquire or release; null means not applicable. */
    @Synchronized
    fun wifiLockState(
        highPerformanceHeld: Boolean?,
        lowLatencyHeld: Boolean?,
        acquired: Boolean,
        nowMillis: Long = System.currentTimeMillis(),
    ) {
        wifiHighPerformanceHeld = highPerformanceHeld
        wifiLowLatencyHeld = lowLatencyHeld
        wifiStateSinceMillis = nowMillis
        if (acquired) wifiAcquireCount++ else wifiReleaseCount++
    }

    @Synchronized
    fun wifiLockFailure() {
        wifiFailureCount++
    }

    /** The decoder a video stream configured with, including its advertised frame-rate range. */
    @Synchronized
    fun decoderSnapshot(
        name: String,
        mime: String,
        width: Int,
        height: Int,
        hardware: Boolean?,
        fpsLower: Int?,
        fpsUpper: Int?,
        operatingRate: Int,
        nowMillis: Long = System.currentTimeMillis(),
    ) {
        decoderAtMillis = nowMillis
        decoderLine = "decoder=${token(name)} mime=${token(mime)} size=${width}x$height " +
            "hardware=${hardware ?: "unknown"} supportedFps=${fpsLower ?: "?"}..${fpsUpper ?: "?"} " +
            "operatingRate=$operatingRate"
    }

    @Synchronized
    fun reportLines(nowMillis: Long = System.currentTimeMillis()): List<String> =
        listOf(touchLine(nowMillis), wifiLine(), decoderReportLine()) + connectionLines()

    private fun touchLine(nowMillis: Long): String {
        if (touchForwardedTotal == 0L) return "Touch HID forwarded: none since app start"
        val nowSecond = nowMillis / 1_000
        var lastMinute = 0L
        var peakPerSecond = 0L
        var lastTenSeconds = 0L
        for (slot in touchBuckets.indices) {
            val age = nowSecond - touchBucketSeconds[slot]
            if (age in 0 until TOUCH_BUCKET_SECONDS) {
                lastMinute += touchBuckets[slot]
                peakPerSecond = maxOf(peakPerSecond, touchBuckets[slot])
                if (age < 10) lastTenSeconds += touchBuckets[slot]
            }
        }
        return "Touch HID forwarded: total=$touchForwardedTotal last60s=$lastMinute " +
            "peakPerSecond60s=$peakPerSecond avgPerSecond10s=${"%.1f".format(Locale.US, lastTenSeconds / 10.0)} " +
            "lastAt=${stamp(touchLastMillis)}"
    }

    private fun wifiLine(): String =
        "Wi-Fi performance lock: highPerformance=${held(wifiHighPerformanceHeld)} " +
            "lowLatency=${held(wifiLowLatencyHeld)} since=${stamp(wifiStateSinceMillis)} " +
            "acquires=$wifiAcquireCount releases=$wifiReleaseCount failures=$wifiFailureCount"

    private fun held(value: Boolean?): String = when (value) {
        true -> "held"
        false -> "released"
        null -> "unknown"
    }

    private fun decoderReportLine(): String =
        decoderLine?.let { "Decoder snapshot: $it at=${stamp(decoderAtMillis)}" }
            ?: "Decoder snapshot: none recorded since app start"

    // Chunked so no line reaches the report redactor's length cap and loses its newest events.
    private fun connectionLines(): List<String> =
        if (connectionEvents.isEmpty()) {
            listOf("Connection events: none recorded since app start")
        } else {
            connectionEvents.chunked(4).mapIndexed { index, chunk ->
                val prefix = if (index == 0) "Connection events (oldest first): " else "Connection events: "
                prefix + chunk.joinToString("; ") { "${stamp(it.atMillis)} ${it.line}" }
            }
        }

    private fun stamp(millis: Long): String =
        if (millis == 0L) "never" else SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(millis))

    private fun token(value: String): String =
        value.replace(IPV4, "ip").replace(Regex("[^A-Za-z0-9._/+=-]"), "_").take(96).ifEmpty { "unknown" }

    // Key=value forms only, so enum names like CHOSEN_IPHONE_NOT_PAIRED survive.
    private val SECRET_KEY = Regex("(?i)(ssid|pass(word|phrase)?|token|private.?key|certificate|pair.?record)\\s*=")
    private val IPV4 = Regex("(?<![0-9])(?:[0-9]{1,3}\\.){3}[0-9]{1,3}(?![0-9])")

    @Synchronized
    internal fun resetForTest() {
        connectionEvents.clear()
        touchBuckets.fill(0)
        touchBucketSeconds.fill(Long.MIN_VALUE)
        touchForwardedTotal = 0
        touchLastMillis = 0
        wifiHighPerformanceHeld = null
        wifiLowLatencyHeld = null
        wifiStateSinceMillis = 0
        wifiAcquireCount = 0
        wifiReleaseCount = 0
        wifiFailureCount = 0
        decoderLine = null
        decoderAtMillis = 0
    }
}
