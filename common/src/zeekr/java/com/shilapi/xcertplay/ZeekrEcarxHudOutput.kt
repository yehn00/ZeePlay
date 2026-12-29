package com.shilapi.xcertplay

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import com.shilapi.xcertplay.hud.ClusterTurnGuidance

/**
 * Zeekr 001 HUD + cluster navigation output via the ECARX adaptapi (zeekr edition only).
 *
 * The 001 windshield HUD and the cluster TBT widget live on a QNX guest that is only
 * reachable through the vendor's sanctioned ECARX DimInteraction / INaviInteraction API
 * (the raw HAB camera channel a normal app cannot open). The stock Zeekr base map drives
 * them the same way we mirror here:
 *
 *   DimInteraction.create(context)  ->  getNaviInteraction()         (no permission, no focus call)
 *   per update:  notifyTurnByTurnStarted()  ->  updateNavigationInfo(info)
 *   on stop:     notifyTurnByTurnStopped()
 *
 * Diagnostics go to the in-app report (WheelKeyLog) and [HudDiagnosticSink] so the HUD can be
 * debugged on the car without a laptop.
 */
internal class ZeekrEcarxHudOutput(
    private val context: Context,
    private val dimGateway: EcarxDimGateway = ReflectionEcarxDimGateway(context.applicationContext),
    private val guidanceStatus: ZeekrEcarxGuidanceStatus = ZeekrEcarxGuidanceStatus(context.applicationContext),
    private val diagSink: HudDiagnosticSink = HudDiagnosticsStore,
    private val nowMs: () -> Long = { SystemClock.uptimeMillis() },
    private val log: (String) -> Unit = { WheelKeyLog.note(it) },
    private val dumpDiagnostics: () -> String? = {
        ZeekrEcarxDiagnostics.dumpOnce(context.applicationContext.classLoader, log)
    },
    private val postToWorker: ((() -> Unit) -> Unit)? = null,
    private val quitWorker: (() -> Unit)? = null,
) : WindshieldHud {

    private var thread: HandlerThread? = null
    private var workerHandler: Handler? = null
    private val runOnWorker: (() -> Unit) -> Unit = postToWorker ?: run {
        val ht = HandlerThread("zeekr-ecarx-hud").apply { start() }
        val h = Handler(ht.looper)
        thread = ht
        workerHandler = h
        { block -> h.post(block) }
    }

    private var dim: Any? = null
    private var navi: EcarxDimGateway.NaviHandle? = null
    @Volatile private var connected = false
    @Volatile private var released = false
    private var connecting = false
    private var nextConnectAttemptAt = 0L
    private var nextBindAttemptAt = 0L
    private var tbtStarted = false
    private var guidanceActive = false
    private var announced = false
    private var diagDumped = false
    private var lastTurnId = Int.MIN_VALUE
    private var lastLogMs = 0L
    private var lastGuidance: ClusterTurnGuidance? = null
    private var lastDimError: String? = null
    private var lastDimErrorAtMs = 0L
    private var lastProbeSummary: String? = null

    override fun update(guidance: ClusterTurnGuidance?) {
        if (released) return
        if (!announced) {
            announced = true
            log("Ecarx HUD: guidance wired (guidance=${guidance != null})")
        }
        runOnWorker { render(guidance) }
    }

    override fun release() {
        released = true
        runOnWorker {
            val n = navi
            if (connected && tbtStarted && n != null) {
                safe("tbtStop") { n.notifyTbtStopped() }
            }
            tbtStarted = false
            guidanceActive = false
            lastTurnId = Int.MIN_VALUE
            lastGuidance = null
            safe("guidanceStop") { guidanceStatus.setActive(false) }
            safe("guidanceRelease") { guidanceStatus.release() }
            safe("disconnect") { dim?.let { dimGateway.disconnectDim(it) } }
            dim = null
            navi = null
            connected = false
            connecting = false
            publishDiag()
        }
        if (quitWorker != null) quitWorker.invoke() else thread?.quitSafely()
    }

    private fun render(guidance: ClusterTurnGuidance?) {
        if (released) return
        if (!diagDumped) {
            diagDumped = true
            lastProbeSummary = runCatching { dumpDiagnostics() }.getOrNull()
        }
        if (guidance == null) {
            lastGuidance = null
            val n = navi
            if (tbtStarted && n != null) {
                safe("tbtStop") { n.notifyTbtStopped() }
                tbtStarted = false
                lastTurnId = Int.MIN_VALUE
                log("Ecarx HUD: tbt stopped (no guidance)")
            }
            if (guidanceActive) {
                guidanceActive = false
                guidanceStatus.setActive(false)
            }
            publishDiag()
            return
        }

        lastGuidance = guidance
        // ICarFunction channel runs independently of DIM navi readiness.
        guidanceActive = true
        guidanceStatus.setActive(true)
        guidanceStatus.updateTurn(ZeekrEcarxTurnId.tla(guidance), guidance.distanceMeters, guidance.road)

        // DIM channel (independent from ICarFunction).
        ensureConnecting()
        renderDim(guidance)
        publishDiag()
    }

    private fun renderDim(guidance: ClusterTurnGuidance) {
        val n = navi ?: return
        if (!tbtStarted) {
            if (safe("tbtStart") { n.notifyTbtStarted() }) {
                tbtStarted = true
            }
        }
        val turnId = ZeekrEcarxTurnId.of(guidance)
        safe("navInfo") { n.updateNavigationInfo(turnId, guidance.distanceMeters.toLong(), guidance.road) }
        val now = nowMs()
        if (turnId != lastTurnId || now - lastLogMs > HEARTBEAT_MS) {
            lastTurnId = turnId
            lastLogMs = now
            log("Ecarx HUD: push icon=${guidance.icon} turnId=$turnId dist=${guidance.distanceMeters} road=${guidance.road}")
        }
    }

    private fun ensureConnecting() {
        if (connected || released) return
        val now = nowMs()
        if (!connecting && dim == null && now >= nextConnectAttemptAt) {
            connecting = true
            nextConnectAttemptAt = now + CONNECT_COOLDOWN_MS
            var connectedSynchronously = false
            try {
                val instance = dimGateway.createDim(
                    onConnected = {
                        if (dim == null) {
                            connectedSynchronously = true
                        } else {
                            runOnWorker {
                                if (released) return@runOnWorker
                                bindNavi(force = true)
                                val pending = lastGuidance
                                if (connected && pending != null) renderDim(pending)
                                publishDiag()
                            }
                        }
                    },
                    onDisconnected = {
                        runOnWorker {
                            if (released) return@runOnWorker
                            connected = false
                            navi = null
                            tbtStarted = false
                            lastTurnId = Int.MIN_VALUE
                            connecting = false
                            nextBindAttemptAt = 0L
                            publishDiag()
                        }
                    },
                )
                if (instance == null) {
                    connecting = false
                    logDimFailure("DimInteraction.create_null")
                } else {
                    dim = instance
                    if (connectedSynchronously) {
                        bindNavi(force = true)
                    }
                }
            } catch (t: Throwable) {
                connecting = false
                dim = null
                logDimFailure(describeEcarxFailure(t))
            }
        }
        if (navi == null && dim != null) bindNavi(force = false)
    }

    private fun bindNavi(force: Boolean) {
        if (connected || released) return
        val instance = dim ?: return
        val now = nowMs()
        if (!force && now < nextBindAttemptAt) return
        nextBindAttemptAt = now + BIND_COOLDOWN_MS
        try {
            val handle = dimGateway.getNaviInteraction(instance)
            if (handle == null) {
                logDimFailure("getNaviInteraction_null")
                return
            }
            navi = handle
            connected = true
            connecting = false
            lastDimError = null
            Log.i(TAG, "ECARX HUD connected, navi ready")
            log("Ecarx HUD: connected, navi ready")
        } catch (t: Throwable) {
            logDimFailure(describeEcarxFailure(t))
        }
    }

    private fun logDimFailure(desc: String) {
        val now = nowMs()
        if (desc != lastDimError || now - lastDimErrorAtMs >= ERROR_THROTTLE_MS) {
            lastDimError = desc
            lastDimErrorAtMs = now
            Log.w(TAG, "ECARX DIM error: $desc")
            log("Ecarx HUD: DIM failed ($desc)")
        } else {
            lastDimError = desc
        }
    }

    private inline fun safe(what: String, block: () -> Unit): Boolean =
        try {
            block()
            true
        } catch (t: Throwable) {
            val desc = describeEcarxFailure(t)
            Log.w(TAG, "$what failed: $desc")
            logDimFailure("$what:$desc")
            false
        }

    private fun publishDiag() {
        val dimState = when {
            connected -> "conn"
            connecting -> "conng"
            dim != null -> "wait"
            lastDimError != null -> "fail"
            else -> "idle"
        }
        val carErr = guidanceStatus.lastError
        val combinedErr = when {
            carErr != null && lastDimError != null -> "car:$carErr | dim:$lastDimError"
            carErr != null -> carErr
            else -> lastDimError
        }
        diagSink.updateEcarxState(
            carOk = guidanceStatus.hasCar,
            fnOk = guidanceStatus.hasCarFunction,
            dimCreated = dim != null,
            dimState = dimState,
            naviBound = navi != null,
            tbtStarted = tbtStarted,
            guidanceActive = guidanceStatus.isActiveSent,
            func1Supported = guidanceStatus.func1Supported,
            func2Supported = guidanceStatus.func2Supported,
            lastError = combinedErr,
            probeSummary = lastProbeSummary,
        )
    }

    private companion object {
        private const val TAG = "Zeekr-EcarxHUD"
        private const val CONNECT_COOLDOWN_MS = 5_000L
        private const val BIND_COOLDOWN_MS = 3_000L
        private const val HEARTBEAT_MS = 3_000L
        private const val ERROR_THROTTLE_MS = 30_000L
    }
}
