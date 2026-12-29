package com.shilapi.xcertplay

import android.content.Context
import android.os.SystemClock
import android.util.Log

/**
 * Zeekr 001 — ECARX "navigation guidance active" announce (zeekr edition only).
 *
 * Feeding turn-by-turn through INaviInteraction (see ZeekrEcarxHudOutput) draws the DIM
 * cluster TBT card, but the windshield HUD / ZID navi state only switches into its
 * "navigation is running" mode once the active navi app ALSO announces a guidance status
 * over ICarFunction. The stock ZeekrBaseMap does this in OutsideDataAdaptProxy.sendNaviStatus,
 * separately from its DimInteraction calls:
 *
 *     Car.create(ctx).getICarFunction()
 *         .setBytesFunctionValue(SETTING_FUNC_GUIDANCE_STATUS_UPDATE_INFO,   // 1342245632
 *                                Integer.MIN_VALUE,                          // 0x80000000 (global)
 *                                new Gson().toJson(idtGuidanceStatusUpdate).getBytes())
 *
 * Payload is the UTF-8 JSON of a `com.zeekr.soa.adcu.v3.m14.model.IdtGuidanceStatusUpdate`
 * (confirmed from the stock ZeekrBaseMap sources). That POJO and its BaseUint8/32/64 + NameType
 * wrappers are PRIVATE to ZeekrBaseMap — not framework/boot-classpath — so we cannot reflectively
 * reuse them. We reproduce the exact on-wire JSON by hand instead. No @SerializedName anywhere,
 * so Gson uses the raw field names; the numeric wrappers serialize as {"value":N}, NameType as
 * {"isValidate":true,"value":"..."}. The stock `new IdtGuidanceStatusUpdate(new byte[0])` leaves
 * every field non-null (zero defaults) with isValidate=false, then the builder overwrites five —
 * so the full object below is byte-for-byte what the working stock map emits when guidance starts.
 *
 * vGuidanceStatus = 1 while guiding, 0 when it stops. We keep a stable synthetic route identity
 * (vNaviId="zeeplay", vRouteUuid=1) so the receiver has a consistent route to track.
 *
 * Clean-room: reflection-only against the sanctioned ECARX framework API; no vendor code copied,
 * no protected binary touched. Every send logs funcId, the exact bytes and the boolean return to
 * WheelKeyLog so activation is verifiable on the car without a laptop.
 */
internal class ZeekrEcarxGuidanceStatus(
    context: Context,
    private val gateway: EcarxGuidanceGateway = ReflectionEcarxGuidanceGateway(context.applicationContext),
    private val nowMs: () -> Long = { SystemClock.uptimeMillis() },
    private val log: (String) -> Unit = { WheelKeyLog.note(it) },
    private val probeSupport: (Any, EcarxGuidanceGateway) -> Map<Int, Boolean?>? = { fn, gw ->
        ZeekrEcarxDiagnostics.probeFunctionSupportOnce(fn, gw, log = log)
    },
) {
    private var car: Any? = null
    private var carFunction: Any? = null
    private var nextResolveAtMs = 0L
    private var lastSent = -1
    private var lastTla: String? = null
    private var lastTlaLogMs = 0L

    private var lastResolveError: String? = null
    private var lastResolveErrorAtMs = 0L
    private var lastActiveOutcomeKey: String? = null
    private var lastActiveOutcomeAtMs = 0L
    private var lastTlaFailureKey: String? = null
    private var lastTlaFailureAtMs = 0L

    var func1Supported: Boolean? = null
        private set
    var func2Supported: Boolean? = null
        private set
    var lastError: String? = null
        private set
    val hasCar: Boolean get() = car != null
    val hasCarFunction: Boolean get() = carFunction != null
    val isActiveSent: Boolean get() = lastSent == 1

    /** Announce guidance active (1) or stopped (0). No-op if already in that state or idle when stopping. */
    fun setActive(active: Boolean) {
        val want = if (active) 1 else 0
        if (!active) {
            lastTla = null
            // Never emit a spurious vGuidanceStatus=0 while idle if we never activated guidance.
            if (lastSent != 1) return
        }
        if (want == lastSent) return
        val fn = ensureCarFunction() ?: return
        val json = payload(want)
        val bytes = json.toByteArray(Charsets.UTF_8)
        var failure: Throwable? = null
        val rc = try {
            gateway.setBytesFunctionValue(fn, FUNC_GUIDANCE_STATUS, ZONE_GLOBAL, bytes)
        } catch (t: Throwable) {
            failure = t
            null
        }
        val accepted = (rc as? Boolean) == true
        if (accepted) {
            lastSent = want
            lastError = null
        } else {
            lastError = failure?.let(::describeEcarxFailure) ?: "active_rc=$rc"
        }
        val outcomeKey = if (failure != null) "err:${describeEcarxFailure(failure)}" else "rc:$rc:$want"
        val now = nowMs()
        if (accepted || outcomeKey != lastActiveOutcomeKey || now - lastActiveOutcomeAtMs >= ERROR_THROTTLE_MS) {
            lastActiveOutcomeKey = outcomeKey
            lastActiveOutcomeAtMs = now
            if (failure != null) {
                val desc = describeEcarxFailure(failure)
                Log.w(TAG, "guidance-status send failed: $desc")
                log("Ecarx HUD: guidance-status send FAILED $desc")
            } else {
                log("Ecarx HUD: guidance-status active=$active funcId=$FUNC_GUIDANCE_STATUS rc=$rc bytes=${bytes.size}")
            }
        }
    }

    fun release() {
        if (lastSent == 1) {
            runCatching { setActive(false) }
        }
        car?.let { instance ->
            runCatching { gateway.disconnectCar(instance) }
                .onFailure { Log.w(TAG, "Car disconnect failed: ${describeEcarxFailure(it)}") }
        }
        gateway.invalidateCache()
        car = null
        carFunction = null
        nextResolveAtMs = 0L
        lastSent = -1
        lastTla = null
        lastResolveError = null
        lastResolveErrorAtMs = 0L
        lastActiveOutcomeKey = null
        lastActiveOutcomeAtMs = 0L
        lastTlaFailureKey = null
        lastTlaFailureAtMs = 0L
    }

    /**
     * Exact Gson serialization of IdtGuidanceStatusUpdate as the stock map emits it.
     * Field order follows the class declaration order (irrelevant to the JSON parser).
     */
    private fun payload(status: Int): String =
        "{" +
            "\"isValidate\":false," +
            "\"vGuidanceStatus\":{\"value\":$status}," +
            "\"vGuidanceStatusType\":{\"value\":0}," +
            "\"vMemoryRouteFlag\":{\"value\":0}," +
            "\"vMileageDist\":{\"value\":0}," +
            "\"vNaviId\":{\"isValidate\":true,\"value\":\"$NAVI_ID\"}," +
            "\"vParentRouteUuid\":{\"value\":0}," +
            "\"vReasonCode\":{\"value\":0}," +
            "\"vRouteUuid\":{\"value\":$ROUTE_UUID}," +
            "\"vStraightDist\":{\"value\":0}" +
            "}"

    /**
     * Push the turn-by-turn main action (arrow + distance + road name) to the windshield HUD via
     * ICarFunction SETTING_FUNC_TLA_MAIN_ACTION_INFO. Payload is the exact Gson JSON of the stock
     * IdtTLAMainAction (full object, {"value":N} wrappers), only vFirstTurn / vFirstTurnDis /
     * vCurrRoadNameNavingSeN carry data; the rest stay at the byte[0] defaults the stock map emits.
     * [turnType] is the ECARX TurnType code (see ZeekrEcarxTurnId.tla).
     */
    fun updateTurn(turnType: Int, distanceMeters: Int, road: String) {
        val key = "$turnType|$distanceMeters|$road"
        if (key == lastTla) return
        val fn = ensureCarFunction() ?: return
        val json = tlaPayload(turnType, distanceMeters, road)
        val bytes = json.toByteArray(Charsets.UTF_8)
        var failure: Throwable? = null
        val rc = try {
            gateway.setBytesFunctionValue(fn, FUNC_TLA_MAIN_ACTION, ZONE_GLOBAL, bytes)
        } catch (t: Throwable) {
            failure = t
            null
        }
        val accepted = (rc as? Boolean) == true
        val now = nowMs()
        if (accepted) {
            lastTla = key
            lastTlaFailureKey = null
            lastError = null
            if (now - lastTlaLogMs > TLA_HEARTBEAT_MS) {
                lastTlaLogMs = now
                log("Ecarx HUD: tla turn=$turnType dist=$distanceMeters rc=$rc bytes=${bytes.size}")
            }
            return
        }
        val failKey = failure?.let(::describeEcarxFailure) ?: "rc:$rc"
        lastError = if (failure != null) failKey else "tla_rc=$rc"
        if (failKey != lastTlaFailureKey || now - lastTlaFailureAtMs >= ERROR_THROTTLE_MS) {
            lastTlaFailureKey = failKey
            lastTlaFailureAtMs = now
            if (failure != null) {
                Log.w(TAG, "tla send failed: $failKey")
                log("Ecarx HUD: tla send FAILED $failKey")
            } else {
                log("Ecarx HUD: tla turn=$turnType dist=$distanceMeters rc=$rc bytes=${bytes.size}")
            }
        }
    }

    /** Full IdtTLAMainAction Gson JSON; only first-turn fields carry data. */
    private fun tlaPayload(turn: Int, dist: Int, road: String): String =
        "{" +
            "\"isValidate\":false," +
            "\"vChargeStationRemain\":{\"isValidate\":false}," +
            "\"vCrossOutCntSeN\":{\"value\":0}," +
            "\"vCurLinkIdxSeN\":{\"value\":0}," +
            "\"vCurLinkSpeed\":{\"value\":0}," +
            "\"vCurSegIdxSeN\":{\"value\":0}," +
            "\"vCurrRoadNameNavingSeN\":{\"isValidate\":true,\"value\":\"${jsonEscape(road)}\"}," +
            "\"vFirstTurn\":{\"value\":$turn}," +
            "\"vFirstTurnDis\":{\"value\":$dist}," +
            "\"vLinkRemainDistSeN\":{\"value\":0}," +
            "\"vPathIDSeN\":{\"value\":0}," +
            "\"vRoadLevelForNavingSeN\":{\"value\":0}," +
            "\"vRoundaboutOutAngle\":{\"value\":0}," +
            "\"vRouteRemain\":{\"isValidate\":true,\"vRemainDist\":{\"value\":0},\"vRemainTime\":{\"value\":0}}," +
            "\"vSecondTurn\":{\"value\":0}," +
            "\"vSecondTurnDis\":{\"value\":0}," +
            "\"vViaRemain\":{\"isValidate\":false}" +
            "}"

    private fun jsonEscape(s: String): String {
        val sb = StringBuilder(s.length)
        for (c in s) when (c) {
            '\\' -> sb.append("\\\\")
            '"' -> sb.append("\\\"")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            else -> if (c < ' ') sb.append("\\u%04x".format(c.code)) else sb.append(c)
        }
        return sb.toString()
    }

    private fun ensureCarFunction(): Any? {
        carFunction?.let { return it }
        val now = nowMs()
        if (now < nextResolveAtMs) return null
        nextResolveAtMs = now + RESOLVE_COOLDOWN_MS

        var failure: Throwable? = null
        var resolvedFn: Any? = null
        try {
            var currentCar = car
            if (currentCar != null) {
                resolvedFn = gateway.getICarFunction(currentCar)
                if (resolvedFn == null) {
                    runCatching { gateway.disconnectCar(currentCar) }
                    car = null
                    currentCar = null
                }
            }
            if (currentCar == null) {
                currentCar = gateway.createCar()
                car = currentCar
                if (currentCar != null) {
                    resolvedFn = gateway.getICarFunction(currentCar)
                }
            }
        } catch (t: Throwable) {
            failure = t
        }

        if (resolvedFn != null) {
            carFunction = resolvedFn
            lastResolveError = null
            lastError = null
            probeSupport(resolvedFn, gateway)?.let { support ->
                func1Supported = support[FUNC_GUIDANCE_STATUS]
                func2Supported = support[FUNC_TLA_MAIN_ACTION]
            }
            return resolvedFn
        }

        val errKey = when {
            failure != null -> describeEcarxFailure(failure)
            car == null -> "Car.create_null"
            else -> "getICarFunction_null"
        }
        lastError = errKey
        if (errKey != lastResolveError || now - lastResolveErrorAtMs >= ERROR_THROTTLE_MS) {
            lastResolveError = errKey
            lastResolveErrorAtMs = now
            Log.w(TAG, "ICarFunction resolve failed: $errKey")
            log("Ecarx HUD: ICarFunction resolve failed ($errKey)")
        }
        return null
    }

    companion object {
        private const val TAG = "Zeekr-EcarxGuide"
        const val FUNC_GUIDANCE_STATUS = 1342245632   // INavigation.SETTING_FUNC_GUIDANCE_STATUS_UPDATE_INFO
        const val FUNC_TLA_MAIN_ACTION = 1342243328   // INavigation.SETTING_FUNC_TLA_MAIN_ACTION_INFO
        const val ZONE_GLOBAL = -2147483648           // 0x80000000, Integer.MIN_VALUE
        private const val NAVI_ID = "zeeplay"
        private const val ROUTE_UUID = 1
        private const val RESOLVE_COOLDOWN_MS = 5_000L
        private const val TLA_HEARTBEAT_MS = 3_000L
        private const val ERROR_THROTTLE_MS = 30_000L
    }
}
