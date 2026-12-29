package com.shilapi.xcertplay.diagnostics

/**
 * Lightweight, non-blocking connection and video-stream snapshot for the diagnostic QR summary.
 * Lives in :shared so AirPlay/CarPlay components can report read-only state without depending on :common.
 * Never stores SSID, passwords, MACs, IP addresses, or device/peer names.
 */
object HudLinkDiagnostics {
    data class StreamSnapshot(
        val active: Boolean = false,
        val width: Int = 0,
        val height: Int = 0,
    )

    data class Snapshot(
        val link: String = "NONE",
        val stage: String = "IDLE",
        val hotspotBackend: String = "NONE",
        val connectDurationMs: Long = 0L,
        val disconnectCount: Int = 0,
        val mainStream: StreamSnapshot = StreamSnapshot(),
        val cardStream: StreamSnapshot = StreamSnapshot(),
        val mapStream: StreamSnapshot = StreamSnapshot(),
    )

    @Volatile private var link = "NONE"
    @Volatile private var stage = "IDLE"
    @Volatile private var hotspotBackend = "NONE"
    @Volatile private var connectStartedAtMs = 0L
    @Volatile private var lastConnectDurationMs = 0L
    @Volatile private var disconnectCount = 0
    @Volatile private var mainStream = StreamSnapshot()
    @Volatile private var cardStream = StreamSnapshot()
    @Volatile private var mapStream = StreamSnapshot()

    @Synchronized
    fun onControllerStart(isWired: Boolean, nowMs: Long = System.currentTimeMillis()) {
        link = if (isWired) "USB" else "WCP"
        stage = "START"
        connectStartedAtMs = nowMs
    }

    @Synchronized
    fun onStatusStage(stageName: String, backend: String? = null) {
        stage = shortStage(stageName)
        if (!backend.isNullOrBlank()) hotspotBackend = token(backend)
    }

    @Synchronized
    fun onSessionActive(nowMs: Long = System.currentTimeMillis()) {
        stage = "ACT"
        if (connectStartedAtMs > 0L) {
            lastConnectDurationMs = (nowMs - connectStartedAtMs).coerceAtLeast(0L)
        }
    }

    @Synchronized
    fun onSessionEnded() {
        disconnectCount++
        stage = "END"
        mainStream = mainStream.copy(active = false)
        cardStream = cardStream.copy(active = false)
        mapStream = mapStream.copy(active = false)
    }

    @Synchronized
    fun onTransportError() {
        disconnectCount++
        stage = "ERR"
    }

    @Synchronized
    fun onScreenStream(type: Int, active: Boolean, width: Int = 0, height: Int = 0) {
        fun update(prev: StreamSnapshot): StreamSnapshot = StreamSnapshot(
            active = active,
            width = if (width > 0) width else prev.width,
            height = if (height > 0) height else prev.height,
        )
        when (type) {
            110 -> mainStream = update(mainStream)
            1111 -> cardStream = update(cardStream)
            1112 -> mapStream = update(mapStream)
        }
    }

    @Synchronized
    fun onScreenDimensions(type: Int, width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        when (type) {
            110 -> mainStream = mainStream.copy(width = width, height = height)
            1111 -> cardStream = cardStream.copy(width = width, height = height)
            1112 -> mapStream = mapStream.copy(width = width, height = height)
        }
    }

    fun snapshot(): Snapshot = Snapshot(
        link = link,
        stage = stage,
        hotspotBackend = hotspotBackend,
        connectDurationMs = lastConnectDurationMs,
        disconnectCount = disconnectCount,
        mainStream = mainStream,
        cardStream = cardStream,
        mapStream = mapStream,
    )

    private fun shortStage(raw: String): String = when (raw) {
        "DiscoveringMfi", "WaitingForMfi", "RequestingMfiPermission", "MfiReady" -> "MFI"
        "StartingHotspot", "HotspotReady" -> "AP"
        "WaitingForPairedIphone", "ConnectingBluetooth", "RunningWireless" -> "BT"
        "WirelessActive" -> "W_ACT"
        "WirelessActiveFallback" -> "W_FB"
        "DiscoveringIphone", "WaitingForIphone", "IphoneNotListed",
        "RequestingIphonePermission", "WaitingForReenumeration", "SelectingConfiguration",
        "OpeningDataPaths" -> "USB"
        "Pairing", "ConnectingControl" -> "PAIR"
        "AttachingNetwork" -> "NET"
        "RunningControl" -> "CTRL"
        "ControlEnded" -> "END"
        "Failed" -> "FAIL"
        else -> token(raw).take(10)
    }

    private fun token(value: String): String =
        value.replace(Regex("[^A-Za-z0-9._+-]"), "_").take(24).ifEmpty { "NONE" }

    @Synchronized
    internal fun resetForTest() {
        link = "NONE"
        stage = "IDLE"
        hotspotBackend = "NONE"
        connectStartedAtMs = 0L
        lastConnectDurationMs = 0L
        disconnectCount = 0
        mainStream = StreamSnapshot()
        cardStream = cardStream.copy(active = false, width = 0, height = 0)
        mapStream = mapStream.copy(active = false, width = 0, height = 0)
    }
}
