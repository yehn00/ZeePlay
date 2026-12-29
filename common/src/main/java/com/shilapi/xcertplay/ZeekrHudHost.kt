/*
 * DiPlay — Zeekr adaptation. GPLv3 (see LICENSE).
 *
 * Host-side orchestrator for the Zeekr windshield HUD, mirroring the engine's
 * ZeekrHudBridge: shows the CarPlay HUD card/map stream on the HUD display,
 * keeps CarPlayNavigationState in step with the phone's guidance (opening the
 * wanted screen while the phone is actively guiding), and drives the AR-HUD
 * route feed over fdbus. It owns its own pump, so the host only needs start()
 * when a session's sink is ready and stop() when it ends.
 */
package com.shilapi.xcertplay

import android.app.Activity
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.Surface
import com.shilapi.xcertplay.airplay.AirPlayInfoPlist
import com.shilapi.xcertplay.airplay.CarPlayNavigationState
import com.shilapi.xcertplay.airplay.HudScreen
import com.shilapi.xcertplay.hud.ClusterTurnGuidance
import com.shilapi.xcertplay.hud.zeekr.EcarxHudProjection
import com.shilapi.xcertplay.hud.zeekr.ZeekrDisplayRouter
import com.shilapi.xcertplay.hud.zeekr.ZeekrHabHudOutput
import com.shilapi.xcertplay.hud.zeekr.arhud.ZeekrArHudOutput
import com.shilapi.xcertplay.hud.zeekr.arhud.ZeekrArHudRoute
import com.shilapi.xcertplay.media.AndroidMediaSink
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

class ZeekrHudHost(private val activity: Activity, private val sink: AndroidMediaSink) {
    private val stateLock = Any()
    private val arHud = ZeekrArHudOutput { tag, msg -> onArHudDiagnostic(tag, msg) }
    private var presentation: ZeekrHudPresentation? = null
    private var activeDisplayId: Int? = null
    private var activeDisplayWidth = 0
    private var activeDisplayHeight = 0
    @Volatile private var surface: Surface? = null
    private var ticker: ScheduledExecutorService? = null
    @Volatile private var running = false
    private var hab: ZeekrHabHudOutput? = null
    private var nextHabAttemptAt = 0L
    private var habSupported = ZeekrHabHudOutput.supported()
    private var habConsecutiveFailures = 0
    private var habTripped = false
    private var habLastRejectCode: Int? = null
    private var habLastError: String? = null
    private var habLastCreateResult: Long? = null
    private var habLastOpenResult: Int? = null
    private var habDrewGuidance = false
    private var selfTestSuspended = false
    private val habTile by lazy { HudTurnTileView(activity) }
    private val projection by lazy {
        EcarxHudProjection(activity.applicationContext) { msg -> WheelKeyLog.note("HUD $msg") }
    }

    private var lastGuidance: ClusterTurnGuidance? = null
    private var lastTilePositions: List<android.graphics.PointF>? = null
    private var lastLayout: ZeekrHudPresentation.Layout? = null
    private var lastState: String? = null

    private var layoutSkipPending = false
    private var lastTickErrorLogMs = 0L
    private var lastTickStatus = "none"
    private var lastTickAtMs = 0L
    private var presentationError: String? = null
    private var lastArState = "idle"
    private var displayListenerRegistered = false

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = onDisplaysUpdated()
        override fun onDisplayRemoved(displayId: Int) = onDisplaysUpdated()
        override fun onDisplayChanged(displayId: Int) = onDisplaysUpdated()
    }

    /** The compact HAB path does not require an Android presentation display; AR-HUD runs even without both. */
    fun start() {
        val displayResult = ZeekrDisplayRouter.hudDisplayResult(activity)
        val habProbe = ZeekrHabHudOutput.probe()
        synchronized(stateLock) {
            if (running) return
            running = true
            selfTestSuspended = selfTestHold
            habConsecutiveFailures = 0
            habTripped = false
            habLastRejectCode = null
            habLastError = null
            habLastCreateResult = null
            habLastOpenResult = null
            habDrewGuidance = false
            nextHabAttemptAt = 0L
            lastLayout = null
            lastGuidance = null
            lastTilePositions = null
            lastState = null
            layoutSkipPending = false
            presentationError = null
            lastTickStatus = "none"
            lastTickAtMs = 0L
            activeDisplayId = null
            activeDisplayWidth = 0
            activeDisplayHeight = 0
        }
        val display = displayResult.display
        WheelKeyLog.note(displayResult.classification.diagnosticSummary())
        WheelKeyLog.note(habProbe.summaryLine)
        WheelKeyLog.note("HUD host: start display=${display?.displayId ?: "none"} level=${displayResult.classification.level.code} habSupported=$habSupported")
        DiagnosticLogBuffer.recordMilestone("host:${displayResult.classification.level.code}")
        publishHostState()
        publishHabState()
        synchronized(companionLock) { activeHost = this }

        activity.runOnUiThread {
            registerDisplayListener()
            val suspended = synchronized(stateLock) { selfTestSuspended }
            if (!suspended && display != null) showPresentationFor(display)
        }
        synchronized(stateLock) {
            if (!running || ticker != null) return
            ticker = Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "zeekr-hud-host").apply { isDaemon = true }
            }.also {
                it.scheduleWithFixedDelay(
                    { runCatching { tick() }.onFailure(::onTickFailure) },
                    500,
                    700,
                    TimeUnit.MILLISECONDS,
                )
            }
        }
    }

    /** Supply the current CarPlay route geometry for the AR-HUD (null clears it). */
    fun setArRoute(route: ZeekrArHudRoute?) = arHud.setRoute(route)

    /** Release the HUD Presentation, projection and HAB channel while the HUD self-test runs. */
    fun suspendForSelfTest() {
        val old = synchronized(stateLock) {
            if (selfTestSuspended || !running) return
            selfTestSuspended = true
            val oldPres = presentation
            val oldHab = hab
            presentation = null
            hab = null
            habDrewGuidance = false
            activeDisplayId = null
            activeDisplayWidth = 0
            activeDisplayHeight = 0
            lastLayout = null
            lastGuidance = null
            lastTilePositions = null
            lastState = null
            layoutSkipPending = false
            oldPres to oldHab
        }
        runCatching {
            CarPlayNavigationState.setWanted(HudScreen.CARD, false)
            CarPlayNavigationState.setWanted(HudScreen.MAP, false)
        }
        activity.runOnUiThread {
            onSurface(null)
            runCatching { old.first?.dismiss() }
            runCatching { projection.stop() }
            runCatching { old.second?.close() }
        }
        publishHostState()
        publishHabState()
    }

    fun resumeAfterSelfTest() {
        synchronized(stateLock) {
            if (!selfTestSuspended) return
            selfTestSuspended = false
        }
        activity.runOnUiThread {
            val shouldShow = synchronized(stateLock) { running && !selfTestSuspended }
            if (!shouldShow) return@runOnUiThread
            val display = ZeekrDisplayRouter.hudDisplayResult(activity).display
            if (display != null) showPresentationFor(display) else publishHostState()
        }
    }

    fun stop() {
        val hadRunning: Boolean
        val executorToStop: ScheduledExecutorService?
        synchronized(companionLock) { if (activeHost === this) activeHost = null }
        synchronized(stateLock) {
            hadRunning = running
            running = false
            selfTestSuspended = false
            executorToStop = ticker
            ticker = null
            habConsecutiveFailures = 0
            habTripped = false
            habLastRejectCode = null
            habLastError = null
            habLastCreateResult = null
            habLastOpenResult = null
            habDrewGuidance = false
            nextHabAttemptAt = 0L
            lastLayout = null
            lastGuidance = null
            lastTilePositions = null
            lastState = null
            layoutSkipPending = false
            activeDisplayId = null
            activeDisplayWidth = 0
            activeDisplayHeight = 0
        }
        unregisterDisplayListener()
        if (!hadRunning && executorToStop == null) {
            HudDiagnosticsStore.resetHostAndHab()
            return
        }
        executorToStop?.let { executor ->
            executor.execute {
                val toClose = synchronized(stateLock) { hab.also { hab = null } }
                runCatching { toClose?.close() }
            }
            executor.shutdown()
        }
        runCatching { arHud.clear() }
        activity.runOnUiThread {
            val pres = synchronized(stateLock) { presentation.also { presentation = null } }
            onSurface(null)
            runCatching { pres?.dismiss() }
            runCatching { projection.stop() }
        }
        CarPlayNavigationState.reset()
        HudDiagnosticsStore.resetHostAndHab()
    }

    private fun tick() {
        if (!running) return
        if (synchronized(stateLock) { selfTestSuspended }) {
            synchronized(stateLock) {
                lastTickStatus = "selftest"
                lastTickAtMs = System.currentTimeMillis()
            }
            publishHostState()
            return
        }
        // Polled here so the HUD stays current while the CarPlay screen is in the background.
        CarPlayNavigationState.setTurnGuidance(com.shilapi.xcertplay.hud.BydNavigationOutputs.turnGuidanceNow())
        arHud.tick(CarPlayNavigationState.guiding)
        apply()
        CarPlayNavigationState.setHudNightMode(if (ZeekrHudSettings.darkEnabled(activity)) true else null)
        val skipLayout = synchronized(stateLock) {
            layoutSkipPending.also { layoutSkipPending = false }
        }
        if (!skipLayout) applyLayout()
        pushGuidance()
        pushHabFrame()
        synchronized(stateLock) {
            lastTickStatus = "ok"
            lastTickAtMs = System.currentTimeMillis()
        }
        publishHostState()
    }

    private fun onTickFailure(error: Throwable) {
        Log.w(TAG, "HUD host tick failed", error)
        val now = SystemClock.elapsedRealtime()
        val shouldLog = synchronized(stateLock) {
            lastTickStatus = error.javaClass.simpleName
            lastTickAtMs = System.currentTimeMillis()
            if (now - lastTickErrorLogMs >= ERROR_THROTTLE_MILLIS) {
                lastTickErrorLogMs = now
                true
            } else {
                false
            }
        }
        if (shouldLog) {
            WheelKeyLog.note("HUD host: tick failed ${error.javaClass.simpleName}: ${error.message}")
        }
        publishHostState()
    }

    private fun registerDisplayListener() {
        if (displayListenerRegistered) return
        runCatching {
            activity.getSystemService(DisplayManager::class.java)
                ?.registerDisplayListener(displayListener, Handler(Looper.getMainLooper()))
            displayListenerRegistered = true
        }.onFailure { Log.w(TAG, "registerDisplayListener failed", it) }
    }

    private fun unregisterDisplayListener() {
        if (!displayListenerRegistered) return
        runCatching {
            activity.getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(displayListener)
        }
        displayListenerRegistered = false
    }

    private fun onDisplaysUpdated() {
        if (!running || synchronized(stateLock) { selfTestSuspended }) return
        val res = ZeekrDisplayRouter.hudDisplayResult(activity)
        val next = res.display
        val nextSize = next?.let { Point().also(it::getRealSize) }
        val actionNeeded = synchronized(stateLock) {
            if (!running) return
            val current = presentation
            val unchangedActive = current != null && next != null &&
                next.displayId == activeDisplayId &&
                nextSize != null && nextSize.x == activeDisplayWidth && nextSize.y == activeDisplayHeight &&
                next.isValid
            val unchangedAbsent = current == null && next == null
            if (unchangedActive || unchangedAbsent) {
                false
            } else {
                true
            }
        }
        if (!actionNeeded) return
        WheelKeyLog.note(res.classification.diagnosticSummary())
        val oldPres = synchronized(stateLock) {
            if (!running) return
            val old = presentation
            presentation = null
            activeDisplayId = null
            activeDisplayWidth = 0
            activeDisplayHeight = 0
            lastLayout = null
            lastGuidance = null
            lastTilePositions = null
            lastState = null
            layoutSkipPending = true
            old
        }
        if (oldPres != null) {
            onSurface(null)
            runCatching { oldPres.dismiss() }
            activity.runOnUiThread { runCatching { projection.stop() } }
        }
        if (next != null) {
            showPresentationFor(next)
        } else {
            publishHostState()
        }
    }

    private fun showPresentationFor(display: Display) {
        val size = Point().also(display::getRealSize)
        val existing = synchronized(stateLock) {
            if (!running || selfTestSuspended || presentation != null) return
            presentation
        }
        if (existing != null) return
        val p = ZeekrHudPresentation(activity, display) { s -> activity.runOnUiThread { onSurface(s) } }
        p.setOnDismissListener {
            val shouldClear = synchronized(stateLock) {
                if (presentation === p) {
                    presentation = null
                    activeDisplayId = null
                    activeDisplayWidth = 0
                    activeDisplayHeight = 0
                    lastLayout = null
                    lastGuidance = null
                    lastTilePositions = null
                    true
                } else false
            }
            if (shouldClear) {
                onSurface(null)
                publishHostState()
                activity.runOnUiThread { runCatching { projection.stop() } }
            }
        }
        runCatching {
            p.show()
            p.setTilePositions(ZeekrHudSettings.tilePositions(activity))
            synchronized(stateLock) {
                if (!running || selfTestSuspended) {
                    runCatching { p.dismiss() }
                    return
                }
                presentation = p
                activeDisplayId = display.displayId
                activeDisplayWidth = size.x
                activeDisplayHeight = size.y
                presentationError = null
                lastLayout = null
                lastGuidance = null
                lastTilePositions = null
            }
            publishHostState()
            // Ask ECARX to light the HUD panel (placeholder projection), matching the shipped client.
            activity.runOnUiThread {
                val ok = runCatching { projection.start(size.x, size.y) }.getOrDefault(false)
                WheelKeyLog.note("HUD host: projection start=$ok id=${display.displayId} ${size.x}x${size.y}")
            }
        }.onFailure { err ->
            Log.w(TAG, "HUD presentation failed: ${err.message}")
            val errDesc = "${err.javaClass.simpleName}: ${err.message}"
            synchronized(stateLock) { presentationError = err.javaClass.simpleName }
            WheelKeyLog.note("HUD presentation failed id=${display.displayId}: $errDesc")
            publishHostState()
        }
    }

    private fun pushHabFrame() {
        if (!habSupported || synchronized(stateLock) { selfTestSuspended }) return
        val enabled = ZeekrInteractionSettings.hudEnabled(activity)
        if (!enabled) {
            val toClose = synchronized(stateLock) {
                nextHabAttemptAt = 0L
                habDrewGuidance = false
                hab.also { hab = null }
            }
            toClose?.close()
            publishHabState()
            return
        }
        val guidance = CarPlayNavigationState.turnGuidance
        val now = SystemClock.elapsedRealtime()
        var needStart = false
        synchronized(stateLock) {
            if (habTripped) return
            if (hab?.available != true && now >= nextHabAttemptAt) {
                nextHabAttemptAt = now + HAB_RETRY_MILLIS
                needStart = true
            }
        }
        if (needStart) {
            val stale = synchronized(stateLock) { hab.also { hab = null } }
            runCatching { stale?.close() }
            val candidate = runCatching {
                ZeekrHabHudOutput(
                    onLog = { msg -> WheelKeyLog.note(msg) },
                    onRejected = ::onHabRejected,
                    onFrameAccepted = ::onHabFrameAccepted,
                )
            }.getOrNull()
            val opened = candidate?.let { runCatching { it.start() }.getOrDefault(false) } == true
            val rawCreate = candidate?.lastCreateResult
            val rawOpen = candidate?.lastOpenResult
            if (opened && candidate != null) {
                synchronized(stateLock) {
                    hab = candidate
                    habDrewGuidance = false
                    habLastError = null
                    habLastCreateResult = rawCreate
                    habLastOpenResult = rawOpen
                }
                WheelKeyLog.note("HUD HAB: opened")
            } else {
                runCatching { candidate?.close() }
                val failReason = candidate?.lastFailureReason ?: "open_fail"
                val trippedNow: Boolean
                val countNow: Int
                synchronized(stateLock) {
                    hab = null
                    habDrewGuidance = false
                    habLastCreateResult = rawCreate
                    habLastOpenResult = rawOpen
                    habConsecutiveFailures++
                    countNow = habConsecutiveFailures
                    habLastError = failReason
                    if (habConsecutiveFailures >= HAB_MAX_CONSECUTIVE_FAILURES) {
                        habTripped = true
                        trippedNow = true
                    } else {
                        trippedNow = false
                    }
                }
                if (trippedNow) {
                    WheelKeyLog.note("HUD HAB: tripped after $countNow consecutive failures ($failReason)")
                } else {
                    WheelKeyLog.note("HUD HAB: unavailable ($failReason); Presentation unchanged")
                }
            }
            publishHabState()
        }
        val (output, layout, shouldDraw) = synchronized(stateLock) {
            val drawNow = when {
                guidance != null -> {
                    habDrewGuidance = true
                    true
                }
                habDrewGuidance -> {
                    habDrewGuidance = false
                    true
                }
                else -> false
            }
            Triple(hab, lastLayout, drawNow)
        }
        if (!shouldDraw || output == null || layout == null) return
        activity.runOnUiThread {
            if (!running || !output.available) return@runOnUiThread
            val width = output.width
            val height = output.height
            val size = (height * layout.sizePercent / 100).coerceAtLeast(1)
            habTile.positions = ZeekrHudSettings.tilePositions(activity)
            habTile.setGuidance(guidance)
            habTile.layout(0, 0, size, size)
            output.drawFrame { canvas ->
                canvas.translate(
                    width * layout.xPercent / 100f - size / 2f,
                    height * layout.yPercent / 100f - size / 2f,
                )
                habTile.draw(canvas)
            }
        }
    }

    private fun onHabRejected(code: Int) {
        val trippedNow: Boolean
        val countNow: Int
        synchronized(stateLock) {
            habLastRejectCode = code
            habLastError = "send=$code"
            habConsecutiveFailures++
            countNow = habConsecutiveFailures
            if (habConsecutiveFailures >= HAB_MAX_CONSECUTIVE_FAILURES) {
                habTripped = true
                trippedNow = true
            } else {
                trippedNow = false
            }
        }
        if (trippedNow) {
            WheelKeyLog.note("HUD HAB: tripped after $countNow frame rejections (last=$code)")
        }
        publishHabState()
    }

    private fun onHabFrameAccepted() {
        val changed = synchronized(stateLock) {
            val prev = habConsecutiveFailures
            habConsecutiveFailures = 0
            habLastError = null
            prev != 0
        }
        if (changed) publishHabState()
    }

    /** Compact mode: hand the latest turn to ZeePlay's own tile (null blanks it). */
    private fun pushGuidance() {
        val next = if (ZeekrHudSettings.compactEnabled(activity)) CarPlayNavigationState.turnGuidance else null
        val positions = ZeekrHudSettings.tilePositions(activity)
        val changed = synchronized(stateLock) {
            if (next == lastGuidance && positions == lastTilePositions) return@synchronized false
            lastGuidance = next
            lastTilePositions = positions
            true
        }
        if (!changed) return
        activity.runOnUiThread {
            val pres = synchronized(stateLock) { presentation } ?: return@runOnUiThread
            pres.setTilePositions(positions)
            pres.setGuidance(next)
        }
    }

    /** Live placement from the settings sliders; no reconnect needed. */
    private fun applyLayout() {
        val mode = ZeekrHudSettings.mode(activity)
        val (panelW, panelH) = synchronized(stateLock) { activeDisplayWidth to activeDisplayHeight }
        val stream = when (mode) {
            ZeekrHudSettings.MODE_CARD -> AirPlayInfoPlist.CARD_WIDTH to AirPlayInfoPlist.CARD_HEIGHT
            ZeekrHudSettings.MODE_COMPACT -> 1 to 1 // square tile
            else -> if (panelW > 0 && panelH > 0) ZeekrHudSettings.mapStreamSize(activity, panelW, panelH)
            else ZeekrHudSettings.mapStreamSize(activity)
        }
        val next = ZeekrHudPresentation.Layout(
            stream.first, stream.second,
            ZeekrHudSettings.layoutSizePercent(activity, mode),
            ZeekrHudSettings.layoutXPercent(activity, mode),
            ZeekrHudSettings.layoutYPercent(activity, mode),
        )
        val changed = synchronized(stateLock) {
            if (next == lastLayout) return@synchronized false
            lastLayout = next
            true
        }
        if (!changed) return
        val name = when (mode) { ZeekrHudSettings.MODE_CARD -> "card"; ZeekrHudSettings.MODE_COMPACT -> "compact"; else -> "map" }
        WheelKeyLog.note("HUD host: layout $name ${next.streamWidth}x${next.streamHeight} size=${next.sizePercent}% x=${next.xPercent}% y=${next.yPercent}%")
        val compact = mode == ZeekrHudSettings.MODE_COMPACT
        activity.runOnUiThread {
            val pres = synchronized(stateLock) { presentation } ?: return@runOnUiThread
            pres.setCompact(compact)
            pres.applyLayout(next)
        }
    }

    private fun apply() {
        val guiding = CarPlayNavigationState.guiding
        val hasPresentation = synchronized(stateLock) { presentation != null }
        // One HUD surface and one mode: CarPlay map, CarPlay turn card, or ZeePlay's compact tile
        // (the tile needs no CarPlay stream). Never request a CarPlay video stream without a surface.
        val card = ZeekrHudSettings.cardEnabled(activity)
        val map = !card && ZeekrHudSettings.mapEnabled(activity)
        CarPlayNavigationState.setWanted(HudScreen.CARD, guiding && card && hasPresentation)
        CarPlayNavigationState.setWanted(HudScreen.MAP, guiding && map && hasPresentation)
        val state = "guiding=$guiding owns=${CarPlayNavigationState.phoneOwnsGuidance} " +
            "route=${CarPlayNavigationState.routeGuidanceActive} pres=$hasPresentation card=$card map=$map " +
            "compact=${ZeekrHudSettings.compactEnabled(activity)} " +
            "sessions(card=${CarPlayNavigationState.hasSession(HudScreen.CARD)} " +
            "map=${CarPlayNavigationState.hasSession(HudScreen.MAP)}) surface=${surface != null}"
        val changed = synchronized(stateLock) {
            if (state == lastState) false else { lastState = state; true }
        }
        if (changed) WheelKeyLog.note("HUD host: $state")
    }

    private fun onArHudDiagnostic(tag: String, msg: String) {
        Log.i(TAG, "$tag: $msg")
        val concise = when {
            msg.startsWith("inactive:") -> "inactive"
            msg.contains("submitted") -> "active"
            msg.contains("waiting") -> "wait"
            msg.contains("rejected") -> "rejected"
            else -> msg.take(24)
        }
        synchronized(stateLock) { lastArState = concise }
    }

    private fun publishHostState() {
        val (isRun, hasPres, pErr, tStat, tAt, ar) = synchronized(stateLock) {
            HostSnap(running, presentation != null, presentationError, lastTickStatus, lastTickAtMs, lastArState)
        }
        HudDiagnosticsStore.updateHostState(isRun, hasPres, pErr, tStat, tAt, ar)
    }

    private fun publishHabState() {
        val (isOpen, fails, reject, tripped, err, rawCreate, rawOpen) = synchronized(stateLock) {
            HabSnap(
                hab?.available == true, habConsecutiveFailures, habLastRejectCode, habTripped, habLastError,
                habLastCreateResult, habLastOpenResult,
            )
        }
        HudDiagnosticsStore.updateHabState(isOpen, fails, reject, tripped, err, rawCreate, rawOpen)
    }

    private data class HostSnap(
        val running: Boolean,
        val pres: Boolean,
        val presErr: String?,
        val tickStatus: String,
        val tickAtMs: Long,
        val arState: String,
    )

    private data class HabSnap(
        val open: Boolean,
        val fails: Int,
        val rejectCode: Int?,
        val tripped: Boolean,
        val err: String?,
        val rawCreate: Long?,
        val rawOpen: Int?,
    )

    private fun onSurface(s: Surface?) {
        val prev = surface
        surface = s
        if (s != null) {
            for (type in screenTypes()) sink.setSurface(type, s)
        } else if (prev != null) {
            // Release the gone surface from both HUD streams, not only the current mode's: switching to the
            // compact tile hides the SurfaceView after the mode changed, and a card/map stream left holding
            // the destroyed surface kept failing to configure its decoder and requesting keyframes.
            for (type in ALL_HUD_STREAM_TYPES) sink.clearSurface(type, prev)
        }
    }

    private fun screenTypes(): List<Int> = buildList {
        // Mutually exclusive on the single HUD surface; the turn card has priority over the map.
        if (ZeekrHudSettings.cardEnabled(activity)) add(AirPlayInfoPlist.STREAM_TYPE_CARD_SCREEN)
        else if (ZeekrHudSettings.mapEnabled(activity)) add(AirPlayInfoPlist.STREAM_TYPE_MAP_SCREEN)
    }

    companion object {
        private val companionLock = Any()
        @Volatile private var activeHost: ZeekrHudHost? = null
        @Volatile private var selfTestHold = false

        /** Suspend the active host while the settings HUD self-test owns the displays and projection. */
        fun beginSelfTestHold() {
            val host = synchronized(companionLock) {
                selfTestHold = true
                activeHost
            }
            host?.suspendForSelfTest()
        }

        fun endSelfTestHold() {
            val host = synchronized(companionLock) {
                selfTestHold = false
                activeHost
            }
            host?.resumeAfterSelfTest()
        }

        private const val TAG = "Zeekr-HUD"
        private const val HAB_RETRY_MILLIS = 3_000L
        private const val HAB_MAX_CONSECUTIVE_FAILURES = 3
        private const val ERROR_THROTTLE_MILLIS = 30_000L
        private val ALL_HUD_STREAM_TYPES =
            listOf(AirPlayInfoPlist.STREAM_TYPE_CARD_SCREEN, AirPlayInfoPlist.STREAM_TYPE_MAP_SCREEN)
    }
}
