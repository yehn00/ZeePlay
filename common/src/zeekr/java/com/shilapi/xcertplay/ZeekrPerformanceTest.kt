package com.shilapi.xcertplay

import android.app.Activity
import android.app.Dialog
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.Keep
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToLong
import kotlin.math.sqrt

/** Test modes supported by [PerformanceTimer]. */
enum class PerfMode(
    val label: String,
    val shortLabel: String,
    val targetSpeedKmh: Double?,
    val targetDistanceM: Double?,
    val isBraking: Boolean,
) {
    ZERO_TO_100("0–100 km/h", "0–100", 100.0, null, false),
    ZERO_TO_60("0–60 km/h", "0–60", 60.0, null, false),
    QUARTER_MILE("400 m 直线", "400 m", null, 400.0, false),
    BRAKE_100_TO_0("100–0 km/h 制动", "100–0", 0.0, null, true),
}

enum class PerfPhase(val label: String) {
    IDLE("待机"),
    ARMED("已就绪"),
    RUNNING("计时中"),
    FINISHED("已完成"),
}

data class PerfResult(
    val mode: PerfMode,
    val elapsedMs: Long,
    val distanceM: Double,
    val peakSpeedKmh: Double,
    val avgAccelG: Double,
    val trapSpeedKmh: Double,
)

data class PerfSnapshot(
    val mode: PerfMode,
    val phase: PerfPhase,
    val currentSpeedKmh: Double?,
    val elapsedMs: Long,
    val distanceM: Double,
    val peakSpeedKmh: Double,
    val lastResult: PerfResult?,
    val statusHint: String,
    val sampleStale: Boolean,
)

/**
 * Pure, deterministic performance timer engine (zero Android dependencies).
 *
 * - Acceleration modes (`0–100`, `0–60`, `400 m`): auto-arm when speed <= 1.0 km/h,
 *   trigger launch when speed crosses > 2.0 km/h (with linear interpolation).
 * - Braking mode (`100–0`): auto-arms when speed >= 100.0 km/h, starts timing when speed
 *   crosses below 100.0 km/h, and finishes when speed reaches <= 1.0 km/h.
 * - Rejects null, non-finite, negative, out-of-range (> 350 km/h), non-monotonic, and
 *   stale (> 2000 ms gap while running) readings.
 */
class PerformanceTimer(initialMode: PerfMode = PerfMode.ZERO_TO_100) {
    var mode: PerfMode = initialMode
        private set

    var phase: PerfPhase = PerfPhase.IDLE
        private set

    private var lastAcceptedTsMs: Long = -1L
    private var lastSpeedKmh: Double? = null
    private var startTsMs: Double = 0.0
    private var distanceM: Double = 0.0
    private var peakSpeedKmh: Double = 0.0
    private var lastResult: PerfResult? = null
    private var statusHint: String = defaultHint(initialMode, PerfPhase.IDLE)
    private var sampleStale: Boolean = false

    fun setMode(newMode: PerfMode): PerfSnapshot {
        mode = newMode
        return reset()
    }

    fun arm(): PerfSnapshot {
        val current = lastSpeedKmh
        distanceM = 0.0
        startTsMs = 0.0
        peakSpeedKmh = 0.0
        lastResult = null
        sampleStale = false
        phase = if (mode.isBraking) {
            if (current != null && current >= BRAKE_ARM_SPEED_KMH) {
                PerfPhase.ARMED
            } else {
                PerfPhase.IDLE
            }
        } else {
            if (current == null || current <= ARM_MAX_SPEED_KMH) {
                PerfPhase.ARMED
            } else {
                PerfPhase.IDLE
            }
        }
        statusHint = when {
            phase == PerfPhase.ARMED -> defaultHint(mode, PerfPhase.ARMED)
            mode.isBraking -> "请先加速至 100 km/h 以上"
            else -> "请先将车速降至 1 km/h 以下"
        }
        return snapshot(lastAcceptedTsMs)
    }

    fun reset(): PerfSnapshot {
        phase = PerfPhase.IDLE
        startTsMs = 0.0
        distanceM = 0.0
        peakSpeedKmh = 0.0
        lastResult = null
        sampleStale = false
        statusHint = defaultHint(mode, PerfPhase.IDLE)
        return snapshot(lastAcceptedTsMs)
    }

    fun checkStaleness(nowMs: Long): PerfSnapshot {
        if (lastAcceptedTsMs > 0L && nowMs > lastAcceptedTsMs && nowMs - lastAcceptedTsMs > MAX_SAMPLE_GAP_MS) {
            sampleStale = true
            if (phase == PerfPhase.RUNNING) {
                statusHint = "车速信号中断，已暂停本次采点"
            }
        }
        return snapshot(nowMs)
    }

    fun onSpeedSample(speedKmh: Double?, timestampMs: Long): PerfSnapshot {
        if (!isValidSpeed(speedKmh) || timestampMs <= 0L) {
            sampleStale = true
            statusHint = "无效车速信号，已忽略"
            return snapshot(lastAcceptedTsMs)
        }
        val speed = speedKmh!!
        if (lastAcceptedTsMs > 0L && timestampMs <= lastAcceptedTsMs) {
            sampleStale = true
            return snapshot(lastAcceptedTsMs)
        }

        val prevTs = lastAcceptedTsMs
        val prevSpeed = lastSpeedKmh
        val dtMs = if (prevTs > 0L) timestampMs - prevTs else 0L

        if (phase == PerfPhase.RUNNING && prevTs > 0L && dtMs > MAX_SAMPLE_GAP_MS) {
            sampleStale = true
            statusHint = "采样间隔过大，已忽略过期读数"
            return snapshot(timestampMs)
        }

        sampleStale = false
        lastAcceptedTsMs = timestampMs
        lastSpeedKmh = speed

        if (mode.isBraking) {
            handleBraking(speed, timestampMs, prevTs, prevSpeed, dtMs)
        } else {
            handleAcceleration(speed, timestampMs, prevTs, prevSpeed, dtMs)
        }
        return snapshot(timestampMs)
    }

    private fun handleAcceleration(
        speed: Double,
        ts: Long,
        prevTs: Long,
        prevSpeed: Double?,
        dtMs: Long,
    ) {
        when (phase) {
            PerfPhase.IDLE -> {
                if (speed <= ARM_MAX_SPEED_KMH) {
                    phase = PerfPhase.ARMED
                    distanceM = 0.0
                    peakSpeedKmh = 0.0
                    lastResult = null
                    statusHint = defaultHint(mode, PerfPhase.ARMED)
                } else {
                    statusHint = "请先将车速降至 1 km/h 以下以自动就绪"
                }
            }
            PerfPhase.ARMED -> {
                if (speed > LAUNCH_SPEED_KMH) {
                    val launchTs = if (prevTs > 0L && prevSpeed != null && prevSpeed <= LAUNCH_SPEED_KMH && speed > prevSpeed) {
                        val frac = (LAUNCH_SPEED_KMH - prevSpeed) / (speed - prevSpeed)
                        prevTs + frac * dtMs
                    } else {
                        ts.toDouble()
                    }
                    startTsMs = launchTs
                    phase = PerfPhase.RUNNING
                    val segFromSpeed = if (prevSpeed != null && prevSpeed <= LAUNCH_SPEED_KMH) LAUNCH_SPEED_KMH else (prevSpeed ?: LAUNCH_SPEED_KMH)
                    val segSec = ((ts - launchTs) / 1000.0).coerceAtLeast(0.0)
                    distanceM = avgSpeedMs(segFromSpeed, speed) * segSec
                    peakSpeedKmh = speed
                    statusHint = "起步计时中"
                    checkAccelFinish(segFromSpeed, speed, launchTs, ts.toDouble(), distanceBefore = 0.0)
                } else {
                    statusHint = defaultHint(mode, PerfPhase.ARMED)
                }
            }
            PerfPhase.RUNNING -> {
                if (prevSpeed == null || prevTs <= 0L || dtMs <= 0L) return
                val distBefore = distanceM
                val segDist = avgSpeedMs(prevSpeed, speed) * (dtMs / 1000.0)
                distanceM += segDist
                peakSpeedKmh = max(peakSpeedKmh, speed)
                checkAccelFinish(prevSpeed, speed, prevTs.toDouble(), ts.toDouble(), distBefore)
            }
            PerfPhase.FINISHED -> {
                // Hold result until user resets or re-arms.
            }
        }
    }

    private fun checkAccelFinish(
        prevSpeed: Double,
        speed: Double,
        prevTs: Double,
        ts: Double,
        distanceBefore: Double,
    ) {
        val targetSpeed = mode.targetSpeedKmh
        val targetDist = mode.targetDistanceM
        if (targetSpeed != null && speed >= targetSpeed && prevSpeed < targetSpeed) {
            val frac = (targetSpeed - prevSpeed) / (speed - prevSpeed)
            val finishTs = prevTs + frac * (ts - prevTs)
            val partialSec = ((finishTs - prevTs) / 1000.0).coerceAtLeast(0.0)
            val finalDist = distanceBefore + avgSpeedMs(prevSpeed, targetSpeed) * partialSec
            val elapsedMs = (finishTs - startTsMs).roundToLong().coerceAtLeast(1L)
            val elapsedSec = elapsedMs / 1000.0
            val avgG = ((targetSpeed / 3.6) / elapsedSec) / GRAVITY_MS2
            distanceM = finalDist
            peakSpeedKmh = max(peakSpeedKmh, targetSpeed)
            lastResult = PerfResult(mode, elapsedMs, finalDist, peakSpeedKmh, avgG, targetSpeed)
            phase = PerfPhase.FINISHED
            statusHint = "测试完成"
            return
        }
        if (targetDist != null && distanceM >= targetDist) {
            val remaining = (targetDist - distanceBefore).coerceAtLeast(0.0)
            val dtSec = ((ts - prevTs) / 1000.0).coerceAtLeast(0.0)
            val v0 = prevSpeed / 3.6
            val v1 = speed / 3.6
            val segDist = distanceM - distanceBefore
            val frac = solveDistanceFraction(v0, v1, dtSec, remaining, segDist)
            val finishTs = prevTs + frac * (ts - prevTs)
            val trapSpeed = prevSpeed + frac * (speed - prevSpeed)
            val elapsedMs = (finishTs - startTsMs).roundToLong().coerceAtLeast(1L)
            val elapsedSec = elapsedMs / 1000.0
            val avgG = ((trapSpeed / 3.6) / elapsedSec) / GRAVITY_MS2
            distanceM = targetDist
            peakSpeedKmh = max(peakSpeedKmh, trapSpeed)
            lastResult = PerfResult(mode, elapsedMs, targetDist, peakSpeedKmh, avgG, trapSpeed)
            phase = PerfPhase.FINISHED
            statusHint = "400 m 完成"
        }
    }

    private fun handleBraking(
        speed: Double,
        ts: Long,
        prevTs: Long,
        prevSpeed: Double?,
        dtMs: Long,
    ) {
        when (phase) {
            PerfPhase.IDLE -> {
                if (speed >= BRAKE_ARM_SPEED_KMH) {
                    phase = PerfPhase.ARMED
                    distanceM = 0.0
                    peakSpeedKmh = speed
                    lastResult = null
                    statusHint = defaultHint(mode, PerfPhase.ARMED)
                } else {
                    statusHint = "请先加速至 100 km/h 以上准备制动"
                }
            }
            PerfPhase.ARMED -> {
                peakSpeedKmh = max(peakSpeedKmh, speed)
                if (prevTs > 0L && prevSpeed != null && prevSpeed >= BRAKE_ARM_SPEED_KMH && speed < BRAKE_ARM_SPEED_KMH) {
                    val frac = (prevSpeed - BRAKE_ARM_SPEED_KMH) / (prevSpeed - speed)
                    val startTs = prevTs + frac * dtMs
                    startTsMs = startTs
                    phase = PerfPhase.RUNNING
                    val segSec = ((ts - startTs) / 1000.0).coerceAtLeast(0.0)
                    distanceM = avgSpeedMs(BRAKE_ARM_SPEED_KMH, speed) * segSec
                    statusHint = "制动测量中"
                    if (speed <= BRAKE_STOP_SPEED_KMH) {
                        finishBraking(speed, ts.toDouble())
                    }
                }
            }
            PerfPhase.RUNNING -> {
                if (prevSpeed == null || prevTs <= 0L || dtMs <= 0L) return
                if (speed > BRAKE_ABORT_SPEED_KMH) {
                    phase = PerfPhase.ARMED
                    distanceM = 0.0
                    startTsMs = 0.0
                    peakSpeedKmh = max(peakSpeedKmh, speed)
                    statusHint = "车速回升，已重新就绪"
                    return
                }
                distanceM += avgSpeedMs(prevSpeed, speed) * (dtMs / 1000.0)
                if (speed <= BRAKE_STOP_SPEED_KMH) {
                    finishBraking(speed, ts.toDouble())
                }
            }
            PerfPhase.FINISHED -> {
                // Hold result until user resets or re-arms.
            }
        }
    }

    private fun finishBraking(endSpeed: Double, finishTs: Double) {
        val elapsedMs = (finishTs - startTsMs).roundToLong().coerceAtLeast(1L)
        val elapsedSec = elapsedMs / 1000.0
        val avgDecelG = (((BRAKE_ARM_SPEED_KMH - endSpeed).coerceAtLeast(0.0) / 3.6) / elapsedSec) / GRAVITY_MS2
        lastResult = PerfResult(mode, elapsedMs, distanceM, peakSpeedKmh, avgDecelG, endSpeed)
        phase = PerfPhase.FINISHED
        statusHint = "制动测试完成"
    }

    private fun snapshot(nowMs: Long): PerfSnapshot {
        val elapsedMs = when (phase) {
            PerfPhase.RUNNING -> if (nowMs > 0L && startTsMs > 0.0) (nowMs - startTsMs).roundToLong().coerceAtLeast(0L) else 0L
            PerfPhase.FINISHED -> lastResult?.elapsedMs ?: 0L
            else -> 0L
        }
        return PerfSnapshot(
            mode = mode,
            phase = phase,
            currentSpeedKmh = lastSpeedKmh,
            elapsedMs = elapsedMs,
            distanceM = distanceM,
            peakSpeedKmh = peakSpeedKmh,
            lastResult = lastResult,
            statusHint = statusHint,
            sampleStale = sampleStale,
        )
    }

    companion object {
        const val ARM_MAX_SPEED_KMH = 1.0
        const val LAUNCH_SPEED_KMH = 2.0
        const val BRAKE_ARM_SPEED_KMH = 100.0
        const val BRAKE_ABORT_SPEED_KMH = 103.0
        const val BRAKE_STOP_SPEED_KMH = 1.0
        const val MAX_VALID_SPEED_KMH = 350.0
        const val MAX_SAMPLE_GAP_MS = 2_000L
        private const val GRAVITY_MS2 = 9.80665

        fun isValidSpeed(speedKmh: Double?): Boolean =
            speedKmh != null && speedKmh.isFinite() && speedKmh in 0.0..MAX_VALID_SPEED_KMH

        private fun avgSpeedMs(v0Kmh: Double, v1Kmh: Double): Double = ((v0Kmh + v1Kmh) / 2.0) / 3.6

        private fun solveDistanceFraction(
            v0: Double,
            v1: Double,
            dtSec: Double,
            remaining: Double,
            segDist: Double,
        ): Double {
            if (dtSec <= 0.0 || segDist <= 0.0) return 1.0
            val a = (v1 - v0) / dtSec
            if (abs(a) < 1e-6) return (remaining / segDist).coerceIn(0.0, 1.0)
            val disc = v0 * v0 + 2.0 * a * remaining
            if (disc < 0.0) return (remaining / segDist).coerceIn(0.0, 1.0)
            val t = (-v0 + sqrt(disc)) / a
            return (t / dtSec).coerceIn(0.0, 1.0)
        }

        private fun defaultHint(mode: PerfMode, phase: PerfPhase): String = when (phase) {
            PerfPhase.IDLE -> if (mode.isBraking) "加速至 100 km/h 自动就绪" else "车速 ≤ 1 km/h 自动就绪"
            PerfPhase.ARMED -> if (mode.isBraking) "已就绪，减速低于 100 km/h 自动开始" else "已就绪，起步超过 2 km/h 自动计时"
            PerfPhase.RUNNING -> if (mode.isBraking) "制动测量中" else "加速计时中"
            PerfPhase.FINISHED -> "测试完成"
        }
    }
}

/**
 * Standalone OEM monochrome performance test dialog (Zeekr edition).
 *
 * Zero background listeners run until [showDialog] is opened; all vehicle binds are
 * cleanly closed on dialog dismiss.
 */
@Keep
object ZeekrPerformanceTest {
    private const val PREFS_NAME = "zeekr_ext_performance"
    private const val KEY_ENABLED = "enabled"
    private const val POLL_INTERVAL_MS = 100L

    private data class BestRecord(
        val elapsedMs: Long,
        val distanceM: Double,
        val peakSpeedKmh: Double,
        val avgAccelG: Double,
        val trapSpeedKmh: Double,
        val recordedAtMs: Long,
    )

    @Volatile private var attachedStateRef: WeakReference<ZeekrVehicleState>? = null
    @Volatile private var externalSpeedProvider: (() -> Double?)? = null
    private var activeDialogRef: WeakReference<Dialog>? = null

    fun isEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, value).apply()
    }

    /** Optional hook allowing a host activity to share its live [ZeekrVehicleState]. */
    internal fun attachVehicleState(state: ZeekrVehicleState?) {
        attachedStateRef = state?.let(::WeakReference)
    }

    /** Optional external speed source returning km/h (or null when unavailable). */
    fun setExternalSpeedProvider(provider: (() -> Double?)?) {
        externalSpeedProvider = provider
    }

    fun showDialog(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return
        activeDialogRef?.get()?.let { if (it.isShowing) it.dismiss() }

        val appContext = activity.applicationContext
        val d = activity.resources.displayMetrics.density
        val dp: (Int) -> Int = { (it * d).toInt() }
        val dpf: (Float) -> Float = { it * d }

        val dialog = Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar_Fullscreen)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        activeDialogRef = WeakReference(dialog)

        val timer = PerformanceTimer(PerfMode.ZERO_TO_100)
        var ownVehicleData: ZeekrVehicleData? = null
        var ownSpeedSource: com.shilapi.xcertplay.transport.VehicleSpeedSource? = null
        var ownPilotClient: ZeekrPilotSignalClient? = null
        var currentSourceName = "等待车速"

        fun startSources() {
            if (externalSpeedProvider != null || attachedStateRef?.get() != null) return
            if (ZeekrVehicleState.supported(Build.MODEL.orEmpty(), Build.DISPLAY.orEmpty(), Build.DEVICE.orEmpty())) {
                runCatching {
                    val data = ZeekrVehicleData(appContext)
                    val spd = data.speed()
                    spd.start()
                    ownVehicleData = data
                    ownSpeedSource = spd
                }
            }
            runCatching {
                val pilot = ZeekrPilotSignalClient(appContext)
                pilot.start()
                ownPilotClient = pilot
            }
        }

        fun stopSources() {
            runCatching { ownSpeedSource?.stop() }
            ownSpeedSource = null
            runCatching { ownVehicleData?.close() }
            ownVehicleData = null
            runCatching { ownPilotClient?.stop() }
            ownPilotClient = null
        }

        fun readLiveSpeedKmh(): Double? {
            externalSpeedProvider?.invoke()?.takeIf(PerformanceTimer::isValidSpeed)?.let {
                currentSourceName = "外部车速"
                return it
            }
            attachedStateRef?.get()?.snapshot(SystemClock.elapsedRealtimeNanos())?.speedKmh
                ?.takeIf(PerformanceTimer::isValidSpeed)?.let {
                    currentSourceName = "CarSensor"
                    return it
                }
            ownVehicleData?.let { data ->
                runCatching { data.ultraVehicleData().reading()?.speedKmh }.getOrNull()
                    ?.takeIf(PerformanceTimer::isValidSpeed)?.let {
                        currentSourceName = data.activeChannel().ifBlank { "CarSensor" }
                        return it
                    }
            }
            ownPilotClient?.speedKmh?.takeIf(PerformanceTimer::isValidSpeed)?.let {
                currentSourceName = "PilotService"
                return it
            }
            currentSourceName = "等待车速"
            return null
        }

        startSources()

        val root = FrameLayout(activity).apply {
            setBackgroundColor(Color.parseColor("#8A050608"))
            setOnClickListener { dialog.dismiss() }
        }
        val screenW = activity.resources.displayMetrics.widthPixels
        val panelW = minOf(dp(640), (screenW - dp(32)).coerceAtLeast(dp(320)))
        val panel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(20), dp(24), dp(20))
            background = cardBg(dpf(24f), Color.parseColor("#EB17181B"), Color.parseColor("#1FFFFFFF"), dp(1))
            elevation = dpf(18f)
            isClickable = true
        }

        // Header
        val statusDot = View(activity).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#73FFFFFF"))
            }
        }
        val sourceText = TextView(activity).apply {
            text = currentSourceName
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor("#73FFFFFF"))
            maxLines = 1
        }
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(statusDot, LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(8) })
            addView(TextView(activity).apply {
                text = "性能测试"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                setTypeface(Typeface.DEFAULT, Typeface.BOLD)
                setTextColor(Color.parseColor("#F5F5F7"))
            }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(10) })
            addView(sourceText, LinearLayout.LayoutParams(0, -2, 1f))
            addView(pillButton(activity, "关闭", selected = false, dp = dp, dpf = dpf) {
                dialog.dismiss()
            })
        }
        panel.addView(header, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(14) })
        panel.addView(divider(activity, dp), LinearLayout.LayoutParams(-1, dp(1).coerceAtLeast(1)).apply { bottomMargin = dp(14) })

        // Mode pills
        val modeRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val modeButtons = LinkedHashMap<PerfMode, TextView>()

        // Telemetry views
        val speedValue = TextView(activity).apply {
            text = "--"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 52f)
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(Color.parseColor("#F5F5F7"))
            fontFeatureSettings = "tnum"
        }
        val phaseBadge = TextView(activity).apply {
            text = PerfPhase.IDLE.label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            setPadding(dp(12), dp(5), dp(12), dp(5))
        }
        val heroMetricValue = TextView(activity).apply {
            text = "0.00 s"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 30f)
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(Color.parseColor("#EDEDEF"))
            fontFeatureSettings = "tnum"
        }
        val detailLine = TextView(activity).apply {
            text = "距离 0.0 m  ·  峰值 0.0 km/h  ·  平均 0.00 G"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor("#99FFFFFF"))
            fontFeatureSettings = "tnum"
        }
        val hintLine = TextView(activity).apply {
            text = "车速 ≤ 1 km/h 自动就绪"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor("#73FFFFFF"))
        }
        val bestLine = TextView(activity).apply {
            text = "最佳记录：暂无"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor("#B3FFFFFF"))
            fontFeatureSettings = "tnum"
        }

        fun updateModeStyles() {
            modeButtons.forEach { (m, tv) ->
                val active = m == timer.mode
                tv.background = cardBg(
                    dpf(16f),
                    if (active) Color.parseColor("#EDEDEF") else Color.parseColor("#12FFFFFF"),
                    if (active) Color.TRANSPARENT else Color.parseColor("#14FFFFFF"),
                    dp(1),
                )
                tv.setTextColor(if (active) Color.parseColor("#141518") else Color.parseColor("#D9FFFFFF"))
            }
        }

        fun formatBest(mode: PerfMode): String {
            val best = loadBest(appContext, mode) ?: return "最佳记录：暂无"
            return if (mode.isBraking) {
                String.format(Locale.US, "最佳记录：%.1f m  ·  %.2f s  ·  %.2f G", best.distanceM, best.elapsedMs / 1000.0, best.avgAccelG)
            } else {
                String.format(Locale.US, "最佳记录：%.2f s  ·  %.1f m  ·  尾速 %.1f km/h", best.elapsedMs / 1000.0, best.distanceM, best.trapSpeedKmh)
            }
        }

        fun renderSnapshot(snap: PerfSnapshot) {
            sourceText.text = currentSourceName
            val liveColor = when {
                snap.sampleStale -> Color.parseColor("#FF7B72")
                snap.currentSpeedKmh != null -> Color.parseColor("#30D158")
                else -> Color.parseColor("#73FFFFFF")
            }
            (statusDot.background as? GradientDrawable)?.setColor(liveColor)
            speedValue.text = snap.currentSpeedKmh?.let { String.format(Locale.US, "%.1f", it) } ?: "--"

            val activeBadge = snap.phase == PerfPhase.ARMED || snap.phase == PerfPhase.RUNNING || snap.phase == PerfPhase.FINISHED
            phaseBadge.text = if (snap.sampleStale && snap.phase != PerfPhase.FINISHED) "信号中断" else snap.phase.label
            phaseBadge.background = cardBg(
                dpf(12f),
                if (activeBadge) Color.parseColor("#EDEDEF") else Color.parseColor("#14FFFFFF"),
                Color.TRANSPARENT,
                0,
            )
            phaseBadge.setTextColor(if (activeBadge) Color.parseColor("#141518") else Color.parseColor("#B3FFFFFF"))

            val result = snap.lastResult
            heroMetricValue.text = if (snap.mode.isBraking) {
                String.format(Locale.US, "%.1f m", result?.distanceM ?: snap.distanceM)
            } else {
                String.format(Locale.US, "%.2f s", (result?.elapsedMs ?: snap.elapsedMs) / 1000.0)
            }
            val avgG = result?.avgAccelG ?: if (snap.elapsedMs > 0L) {
                val speed = snap.currentSpeedKmh ?: 0.0
                ((speed / 3.6) / (snap.elapsedMs / 1000.0)) / 9.80665
            } else 0.0
            detailLine.text = String.format(
                Locale.US,
                "距离 %.1f m  ·  峰值 %.1f km/h  ·  平均 %.2f G",
                result?.distanceM ?: snap.distanceM,
                result?.peakSpeedKmh ?: snap.peakSpeedKmh,
                avgG,
            )
            hintLine.text = snap.statusHint
            if (result != null) maybeSaveBest(appContext, result)
            bestLine.text = formatBest(snap.mode)
        }

        PerfMode.values().forEachIndexed { idx, mode ->
            val btn = TextView(activity).apply {
                text = mode.shortLabel
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTypeface(Typeface.DEFAULT, Typeface.BOLD)
                setPadding(dp(12), dp(9), dp(12), dp(9))
                setOnClickListener {
                    val snap = timer.setMode(mode)
                    updateModeStyles()
                    renderSnapshot(snap)
                }
            }
            modeButtons[mode] = btn
            modeRow.addView(btn, LinearLayout.LayoutParams(0, -2, 1f).apply {
                if (idx < PerfMode.values().lastIndex) marginEnd = dp(8)
            })
        }
        updateModeStyles()
        panel.addView(modeRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(14) })

        // Telemetry card
        val readoutCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(16))
            background = cardBg(dpf(16f), Color.parseColor("#12FFFFFF"), Color.parseColor("#12FFFFFF"), dp(1))
        }
        val topMetrics = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            val leftCol = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.BOTTOM
                addView(speedValue)
                addView(TextView(activity).apply {
                    text = "km/h"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setTextColor(Color.parseColor("#73FFFFFF"))
                    setPadding(dp(6), 0, 0, dp(10))
                })
            }
            val rightCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.END
                addView(phaseBadge, LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = dp(6) })
                addView(heroMetricValue)
            }
            addView(leftCol, LinearLayout.LayoutParams(0, -2, 1f))
            addView(rightCol, LinearLayout.LayoutParams(-2, -2))
        }
        readoutCard.addView(topMetrics, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
        readoutCard.addView(detailLine, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
        readoutCard.addView(hintLine, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        readoutCard.addView(divider(activity, dp), LinearLayout.LayoutParams(-1, dp(1).coerceAtLeast(1)).apply { bottomMargin = dp(8) })
        readoutCard.addView(bestLine, LinearLayout.LayoutParams(-1, -2))
        panel.addView(readoutCard, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(16) })

        // Action row
        val actionRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(pillButton(activity, "开始 / 就绪", selected = true, dp = dp, dpf = dpf) {
                renderSnapshot(timer.arm())
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(10) })
            addView(pillButton(activity, "重置", selected = false, dp = dp, dpf = dpf) {
                renderSnapshot(timer.reset())
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(10) })
            addView(pillButton(activity, "生成战报图", selected = false, dp = dp, dpf = dpf) {
                val snap = timer.checkStaleness(SystemClock.elapsedRealtime())
                val best = loadBest(appContext, timer.mode)
                val record = snap.lastResult?.let {
                    BestRecord(it.elapsedMs, it.distanceM, it.peakSpeedKmh, it.avgAccelG, it.trapSpeedKmh, System.currentTimeMillis())
                } ?: best
                if (record == null) {
                    Toast.makeText(activity, "暂无可用成绩，请先完成一次测试", Toast.LENGTH_SHORT).show()
                } else {
                    exportReportCard(activity, timer.mode, record)
                }
            }, LinearLayout.LayoutParams(0, -2, 1.2f))
        }
        panel.addView(actionRow, LinearLayout.LayoutParams(-1, -2))

        val handler = Handler(Looper.getMainLooper())
        val pollTask = object : Runnable {
            override fun run() {
                if (!dialog.isShowing || activity.isFinishing || activity.isDestroyed) return
                val nowMs = SystemClock.elapsedRealtime()
                val speed = readLiveSpeedKmh()
                val snap = if (speed != null) {
                    timer.onSpeedSample(speed, nowMs)
                } else {
                    timer.checkStaleness(nowMs)
                }
                renderSnapshot(snap)
                handler.postDelayed(this, POLL_INTERVAL_MS)
            }
        }

        dialog.setOnDismissListener {
            handler.removeCallbacks(pollTask)
            stopSources()
            if (activeDialogRef?.get() === dialog) activeDialogRef = null
        }

        root.addView(panel, FrameLayout.LayoutParams(panelW, -2).apply { gravity = Gravity.CENTER })
        dialog.setContentView(root, ViewGroup.LayoutParams(-1, -1))
        dialog.show()
        handler.post(pollTask)
    }

    private fun exportReportCard(activity: Activity, mode: PerfMode, record: BestRecord) {
        runCatching {
            val bitmap = renderReportBitmap(mode, record)
            val saved = saveBitmapToGallery(activity.applicationContext, bitmap, mode)
            showReportPreview(activity, bitmap, saved)
        }.onFailure { err ->
            Toast.makeText(activity, "生成战报图失败：${err.javaClass.simpleName}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun renderReportBitmap(mode: PerfMode, record: BestRecord): Bitmap {
        val w = 1080
        val h = 640
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.parseColor("#111214"))

        val cardRect = RectF(44f, 44f, w - 44f, h - 44f)
        val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#17181B") }
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f
            color = Color.parseColor("#29FFFFFF")
        }
        canvas.drawRoundRect(cardRect, 32f, 32f, cardPaint)
        canvas.drawRoundRect(cardRect, 32f, 32f, strokePaint)

        val muted = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#88FFFFFF")
            textSize = 26f
            typeface = Typeface.DEFAULT
        }
        val title = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#EDEDEF")
            textSize = 36f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val hero = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#F5F5F7")
            textSize = 148f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val unitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#99FFFFFF")
            textSize = 48f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val statPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#D9FFFFFF")
            textSize = 30f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }

        canvas.drawText("ZEEPLAY  ·  性能战报", 92f, 122f, muted)
        canvas.drawText(mode.label, 92f, 178f, title)

        val heroText = if (mode.isBraking) {
            String.format(Locale.US, "%.1f", record.distanceM)
        } else {
            String.format(Locale.US, "%.2f", record.elapsedMs / 1000.0)
        }
        val unitText = if (mode.isBraking) "m" else "s"
        canvas.drawText(heroText, 88f, 360f, hero)
        val heroWidth = hero.measureText(heroText)
        canvas.drawText(unitText, 88f + heroWidth + 18f, 360f, unitPaint)

        val linePaint = Paint().apply { color = Color.parseColor("#1FFFFFFF"); strokeWidth = 2f }
        canvas.drawLine(92f, 412f, w - 92f, 412f, linePaint)

        val col1 = if (mode.isBraking) {
            String.format(Locale.US, "制动时间  %.2f s", record.elapsedMs / 1000.0)
        } else {
            String.format(Locale.US, "通过距离  %.1f m", record.distanceM)
        }
        val col2 = String.format(Locale.US, "峰值车速  %.1f km/h", record.peakSpeedKmh)
        val col3 = String.format(Locale.US, "平均 G 值  %.2f G", record.avgAccelG)
        canvas.drawText(col1, 92f, 470f, statPaint)
        canvas.drawText(col2, 416f, 470f, statPaint)
        canvas.drawText(col3, 760f, 470f, statPaint)

        val dateText = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(record.recordedAtMs))
        val modelText = Build.MODEL.orEmpty().ifBlank { "Zeekr" }
        canvas.drawText("$dateText  ·  $modelText", 92f, 548f, muted)
        return bitmap
    }

    private fun saveBitmapToGallery(context: Context, bitmap: Bitmap, mode: PerfMode): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        return runCatching {
            val resolver = context.contentResolver
            val name = "ZeePlay_${mode.name}_${System.currentTimeMillis()}.png"
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/ZeePlay")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return false
            resolver.openOutputStream(uri)?.use { out ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
            } ?: run {
                resolver.delete(uri, null, null)
                return false
            }
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            true
        }.getOrDefault(false)
    }

    private fun showReportPreview(activity: Activity, bitmap: Bitmap, savedToGallery: Boolean) {
        if (activity.isFinishing || activity.isDestroyed) {
            bitmap.recycle()
            return
        }
        val d = activity.resources.displayMetrics.density
        val dp: (Int) -> Int = { (it * d).toInt() }
        val dpf: (Float) -> Float = { it * d }

        val previewDialog = Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar_Fullscreen)
        previewDialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        previewDialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val root = FrameLayout(activity).apply {
            setBackgroundColor(Color.parseColor("#B3050608"))
            setOnClickListener { previewDialog.dismiss() }
        }
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(18))
            background = cardBg(dpf(20f), Color.parseColor("#F217181B"), Color.parseColor("#24FFFFFF"), dp(1))
            isClickable = true
        }
        val maxW = minOf(dp(640), (activity.resources.displayMetrics.widthPixels - dp(48)).coerceAtLeast(dp(280)))
        card.addView(ImageView(activity).apply {
            setImageBitmap(bitmap)
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
        }, LinearLayout.LayoutParams(maxW, -2).apply { bottomMargin = dp(12) })
        val footer = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(activity).apply {
                text = if (savedToGallery) "已保存至相册 Pictures/ZeePlay" else "已生成预览（未写入相册）"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(Color.parseColor("#B3FFFFFF"))
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(pillButton(activity, "关闭", selected = true, dp = dp, dpf = dpf) {
                previewDialog.dismiss()
            })
        }
        card.addView(footer, LinearLayout.LayoutParams(-1, -2))
        root.addView(card, FrameLayout.LayoutParams(-2, -2).apply { gravity = Gravity.CENTER })
        previewDialog.setContentView(root, ViewGroup.LayoutParams(-1, -1))
        previewDialog.setOnDismissListener { bitmap.recycle() }
        previewDialog.show()
    }

    private fun maybeSaveBest(context: Context, result: PerfResult) {
        val current = loadBest(context, result.mode)
        val better = if (current == null) {
            true
        } else if (result.mode.isBraking) {
            result.distanceM < current.distanceM
        } else {
            result.elapsedMs < current.elapsedMs
        }
        if (!better) return
        val p = prefs(context).edit()
        val k = result.mode.name
        p.putLong("best_ms_$k", result.elapsedMs)
        p.putFloat("best_dist_$k", result.distanceM.toFloat())
        p.putFloat("best_peak_$k", result.peakSpeedKmh.toFloat())
        p.putFloat("best_g_$k", result.avgAccelG.toFloat())
        p.putFloat("best_trap_$k", result.trapSpeedKmh.toFloat())
        p.putLong("best_at_$k", System.currentTimeMillis())
        p.apply()
    }

    private fun loadBest(context: Context, mode: PerfMode): BestRecord? {
        val p = prefs(context)
        val k = mode.name
        val ms = p.getLong("best_ms_$k", -1L)
        if (ms <= 0L) return null
        return BestRecord(
            elapsedMs = ms,
            distanceM = p.getFloat("best_dist_$k", 0f).toDouble(),
            peakSpeedKmh = p.getFloat("best_peak_$k", 0f).toDouble(),
            avgAccelG = p.getFloat("best_g_$k", 0f).toDouble(),
            trapSpeedKmh = p.getFloat("best_trap_$k", 0f).toDouble(),
            recordedAtMs = p.getLong("best_at_$k", 0L),
        )
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun cardBg(radius: Float, fill: Int, stroke: Int, strokePx: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(fill)
            if (strokePx > 0 && stroke != Color.TRANSPARENT) setStroke(strokePx.coerceAtLeast(1), stroke)
        }

    private fun divider(context: Context, dp: (Int) -> Int): View = View(context).apply {
        setBackgroundColor(Color.parseColor("#12FFFFFF"))
    }

    private fun pillButton(
        context: Context,
        text: String,
        selected: Boolean,
        dp: (Int) -> Int,
        dpf: (Float) -> Float,
        onClick: () -> Unit,
    ): TextView = TextView(context).apply {
        this.text = text
        gravity = Gravity.CENTER
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        setPadding(dp(16), dp(9), dp(16), dp(9))
        setTextColor(if (selected) Color.parseColor("#141518") else Color.parseColor("#EDEDEF"))
        background = cardBg(
            dpf(18f),
            if (selected) Color.parseColor("#EDEDEF") else Color.parseColor("#14FFFFFF"),
            if (selected) Color.TRANSPARENT else Color.parseColor("#1FFFFFFF"),
            if (selected) 0 else dp(1),
        )
        setOnClickListener { onClick() }
    }
}
