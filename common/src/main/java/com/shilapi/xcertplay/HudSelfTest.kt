package com.shilapi.xcertplay

import android.app.Activity
import android.app.Presentation
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import com.pc.hablib.HabManager
import com.shilapi.xcertplay.hud.zeekr.EcarxHudProjection
import com.shilapi.xcertplay.hud.zeekr.HabProbe
import com.shilapi.xcertplay.hud.zeekr.ZeekrDisplayRouter
import com.shilapi.xcertplay.hud.zeekr.ZeekrHudRegion
import java.lang.reflect.InvocationTargetException

internal data class HudSelfTestDisplay(
    val id: Int,
    val width: Int,
    val height: Int,
    val flags: Int,
    val reason: String,
    val name: String,
)

internal data class HudSelfTestDisplayResult(
    val id: Int,
    val width: Int,
    val height: Int,
    val presentationOk: Boolean?,
    val error: String?,
    val phases: String,
)

internal data class HudSelfTestRun(
    val startedAtMs: Long,
    val finishedAtMs: Long,
    val expectedDisplayId: Int?,
    val testedDisplayIds: List<Int>,
    val displayResults: List<HudSelfTestDisplayResult>,
    val presentationOk: Boolean?,
    val presentationError: String?,
    val projectionStart: Boolean?,
    val projectionStop: Boolean?,
    val projectionAction: String?,
    val projectionError: String?,
    val dim: GeelyClusterProjection.SelfTestProbe,
    val canWriteSettings: Boolean?,
    val settingValue: Int?,
    val habCreate: Long?,
    val habOpen: Int?,
    val habError: String?,
    val ecarxSummary: String?,
    val rawDisplays: String? = null,
    val providerSurface: String? = null,
    val habProbeSummary: String? = null,
    val dimNaviServiceCheck: Int? = null,
) {
    fun toState(
        seenId: Int?,
        seenA: Boolean,
        seenB: Boolean,
        verdict: String,
        seenAnswered: Boolean = true,
    ): HudDiagnosticsStore.SelfTestState = HudDiagnosticsStore.SelfTestState(
        ranAtMs = finishedAtMs,
        verdict = verdict,
        testedDisplayIds = testedDisplayIds,
        seenDisplayId = seenId,
        seenNone = seenAnswered && seenId == null,
        seenPhaseA = seenA,
        seenPhaseB = seenB,
        expectedDisplayId = expectedDisplayId,
        presentationOk = presentationOk,
        presentationError = presentationError,
        projectionStart = projectionStart,
        projectionStop = projectionStop,
        projectionAction = projectionAction,
        projectionError = projectionError,
        dimService = dim.serviceExists,
        dimStatus = dim.status,
        dimStatusError = dim.statusError,
        dimSetTrue = dim.writeTrue,
        dimSetFalse = dim.writeFalse,
        dimRestore = dim.restoreOk,
        dimError = dim.error,
        settingsCanWrite = canWriteSettings,
        settingValue = settingValue,
        habCreate = habCreate,
        habOpen = habOpen,
        habError = habError,
        ecarxSummary = ecarxSummary,
        detail = detailText(),
    )

    private fun detailText(): String = buildString {
        appendLine("startedAt=$startedAtMs finishedAt=${finishedAtMs} durationMs=${finishedAtMs - startedAtMs}")
        for (r in displayResults) {
            appendLine(
                "display D${r.id} ${r.width}x${r.height} phases=${r.phases} " +
                    "presentation=${r.presentationOk?.let { if (it) "ok" else "fail" } ?: "n/a"} " +
                    "error=${r.error ?: "none"}",
            )
        }
        rawDisplays?.takeIf { it.isNotBlank() }?.let { appendLine("rawDisplays=$it") }
        providerSurface?.takeIf { it.isNotBlank() }?.let { appendLine("ecarxProviders=$it") }
        habProbeSummary?.takeIf { it.isNotBlank() }?.let { appendLine("habProbe=$it") }
        dimNaviServiceCheck?.let { appendLine("dimNaviService=$it") }
        appendLine("summary=${oneLineSummary()}")
    }
}

internal fun HudSelfTestRun.oneLineSummary(): String {
    val raw = habProbeSummary?.trim().orEmpty()
    val dlErrMarker = raw.indexOf("dlerr=")
    val head = if (dlErrMarker >= 0) raw.substring(0, dlErrMarker).trim() else raw
    val dlErr = if (dlErrMarker >= 0) {
        raw.substring(dlErrMarker + "dlerr=".length).trim().replace(Regex("\\s+"), "_").take(64)
    } else null
    val tokens = HashMap<String, String>()
    if (head.isNotEmpty()) {
        for (part in head.split(Regex("\\s+"))) {
            val eq = part.indexOf('=')
            if (eq > 0 && eq < part.length - 1) {
                tokens[part.substring(0, eq)] = part.substring(eq + 1)
            }
        }
    }
    val dl = tokens["dl"] ?: "?"
    val sym = tokens["sym"] ?: "?"
    val hc = tokens["hc"] ?: habCreate?.toString() ?: "?"
    val ho1702 = tokens["ho1702"] ?: habOpen?.toString() ?: "?"
    val errno = tokens["err"] ?: "?"
    val dns = dimNaviServiceCheck?.toString() ?: "?"
    val dimTxt = "${if (dim.serviceExists) 1 else 0}/${dim.status?.let { if (it) 1 else 0 } ?: "?"}"
    val presTxt = presentationOk?.let { if (it) "1" else "0" } ?: "?"
    return buildString {
        append("dl=$dl sym=$sym hc=$hc ho1702=$ho1702 errno=$errno dns=$dns dim=$dimTxt pres=$presTxt")
        if (habCreate != null || habOpen != null) {
            append(" hm=${habCreate ?: "?"}/${habOpen ?: "?"}")
        }
        tokens["reason"]?.let { append(" reason=$it") }
        dlErr?.takeIf { it.isNotEmpty() }?.let { append(" dlerr=$it") }
    }
}

internal object HudSelfTestVerdict {
    const val PENDING = "pending"
    const val PRES_OK = "V_PRES_OK"
    const val PROJ_OK = "V_PROJ_OK"
    const val WRONG_DISP = "V_WRONG_DISP"
    const val DIMNAVI = "V_DIMNAVI"
    const val HAB_OK = "V_HAB_OK"
    const val LOCKED = "V_LOCKED"
    const val UNKNOWN = "V_UNKNOWN"

    fun compute(run: HudSelfTestRun, seenId: Int?, seenA: Boolean, seenB: Boolean): String {
        if (seenId != null) {
            if (seenId != run.expectedDisplayId) return WRONG_DISP
            if (seenB && !seenA) return PROJ_OK
            if (seenA) return PRES_OK
            return if (run.presentationOk == false) PROJ_OK else PRES_OK
        }
        val presentationError = run.presentationError.orEmpty()
        if (presentationError.contains("SecurityException", ignoreCase = true) ||
            presentationError.contains("InvalidDisplay", ignoreCase = true) ||
            presentationError.contains("locked", ignoreCase = true)
        ) {
            return LOCKED
        }
        val dim = run.dim
        if (dim.serviceExists) {
            val blocked = dim.status == false || dim.statusError != null ||
                dim.writeTrue == false || dim.writeFalse == false || dim.error != null ||
                run.canWriteSettings == false
            if (blocked) return DIMNAVI
        }
        if (run.habCreate != null && run.habCreate >= 0L &&
            run.habOpen != null && run.habOpen >= 0
        ) {
            return HAB_OK
        }
        if (!dim.serviceExists && (dim.error != null || run.presentationError != null)) return DIMNAVI
        return UNKNOWN
    }
}

internal object HudSelfTestDisplays {
    fun list(context: Context): List<HudSelfTestDisplay> {
        val result = runCatching { ZeekrDisplayRouter.hudDisplayResult(context) }.getOrNull()
        val fromClassification = result?.classification?.entries.orEmpty().map { entry ->
            val s = entry.snapshot
            HudSelfTestDisplay(s.id, s.width, s.height, s.flags, entry.reason, entry.sanitizedName)
        }
        if (fromClassification.isNotEmpty()) {
            return fromClassification.sortedWith(compareBy({ it.id == 0 }, { it.id }))
        }
        val dm = context.getSystemService(DisplayManager::class.java) ?: return emptyList()
        return dm.displays.orEmpty().filter { it.isValid }.map { d ->
            val size = android.graphics.Point().also(d::getRealSize)
            HudSelfTestDisplay(
                d.displayId, size.x, size.y, d.flags,
                if (d.displayId == 0) "primary" else "unknown",
                d.name.orEmpty(),
            )
        }.sortedWith(compareBy({ it.id == 0 }, { it.id }))
    }
}

internal class HudSelfTestController(private val activity: Activity) {
    private val handler = Handler(Looper.getMainLooper())
    private var running = false
    private var cancelled = false
    private var selected = emptyList<HudSelfTestDisplay>()
    private var index = 0
    private var results = ArrayList<HudSelfTestDisplayResult>()
    private var projection: EcarxHudProjection? = null
    private var presentation: HudSelfTestPresentation? = null
    private var overlay: View? = null
    private var pending: Runnable? = null
    private var onDone: ((HudSelfTestRun) -> Unit)? = null
    private var startedAtMs = 0L
    private var presentationOk: Boolean? = null
    private var presentationError: String? = null
    private var projectionStartOk: Boolean? = null
    private var projectionStopOk: Boolean? = null
    private var projectionAction: String? = null
    private var projectionError: String? = null
    private var dimProbe = GeelyClusterProjection.SelfTestProbe()
    private var habCreate: Long? = null
    private var habOpen: Int? = null
    private var habError: String? = null
    private var ecarxSummary: String? = null
    private var rawDisplays: String? = null
    private var providerSurface: String? = null
    private var habProbeSummary: String? = null
    private var dimNaviServiceCheck: Int? = null
    private var canWriteSettings: Boolean? = null
    private var settingValue: Int? = null

    val isRunning: Boolean get() = running

    fun start(ids: List<Int>, onDone: (HudSelfTestRun) -> Unit) {
        if (running) return
        val wanted = ids.toSet()
        selected = HudSelfTestDisplays.list(activity.applicationContext).filter { it.id in wanted }
        if (selected.isEmpty()) return
        running = true
        cancelled = false
        index = 0
        results = ArrayList()
        presentationOk = null
        presentationError = null
        projectionStartOk = null
        projectionStopOk = null
        projectionAction = null
        projectionError = null
        dimProbe = GeelyClusterProjection.SelfTestProbe()
        habCreate = null
        habOpen = null
        habError = null
        ecarxSummary = null
        rawDisplays = null
        providerSurface = null
        habProbeSummary = null
        dimNaviServiceCheck = null
        canWriteSettings = null
        settingValue = null
        startedAtMs = System.currentTimeMillis()
        this.onDone = onDone
        ZeekrHudHost.beginSelfTestHold()
        projection = EcarxHudProjection(activity.applicationContext) { msg -> WheelKeyLog.note("HUD self-test $msg") }
        runNext()
    }

    fun releaseHold() {
        ZeekrHudHost.endSelfTestHold()
    }

    fun cancel() {
        cancelled = true
        running = false
        cancelPending()
        dismissPresentation()
        hideOverlay()
        runCatching { projection?.stop() }
        projection = null
        onDone = null
        ZeekrHudHost.endSelfTestHold()
    }

    private fun runNext() {
        if (cancelled) return
        if (index >= selected.size) {
            finish()
            return
        }
        val info = selected[index]
        if (info.id == 0) {
            showOverlayCard(info, "A")
            schedule(DURATION_D0_MS) {
                hideOverlay()
                results.add(HudSelfTestDisplayResult(info.id, info.width, info.height, null, null, "A"))
                index++
                runNext()
            }
        } else {
            startPresentation(info)
        }
    }

    private fun startPresentation(info: HudSelfTestDisplay) {
        val display = activity.getSystemService(DisplayManager::class.java)?.getDisplay(info.id)
        if (display == null) {
            presentationOk = false
            if (presentationError == null) presentationError = "display_missing:${info.id}"
            results.add(HudSelfTestDisplayResult(info.id, info.width, info.height, false, "display_missing", "none"))
            index++
            runNext()
            return
        }
        val p = HudSelfTestPresentation(activity, display)
        val error = runCatching { p.show() }.exceptionOrNull()
        if (error != null) {
            val desc = describe(error)
            presentationOk = false
            if (presentationError == null) presentationError = desc
            results.add(HudSelfTestDisplayResult(info.id, info.width, info.height, false, desc, "none"))
            runCatching { p.dismiss() }
            index++
            runNext()
            return
        }
        presentation = p
        if (presentationOk != false) presentationOk = true
        p.updateCard(info.id, info.width, info.height, "A")
        schedule(DURATION_A_MS) { startPhaseB(info, p) }
    }

    private fun startPhaseB(info: HudSelfTestDisplay, p: HudSelfTestPresentation) {
        if (cancelled) return
        val proj = projection
        val ok = try {
            proj?.start(info.width, info.height) ?: false
        } catch (error: Throwable) {
            val desc = describe(error)
            if (projectionError == null) projectionError = desc
            false
        }
        val previousStart = projectionStartOk
        projectionStartOk = if (previousStart == null) ok else previousStart && ok
        proj?.let { pstate ->
            projectionAction = "start:${pstate.lastAction ?: "?"}:${pstate.lastResult ?: "?"}"
            pstate.lastError?.let { if (projectionError == null) projectionError = it }
        }
        p.updateCard(info.id, info.width, info.height, "B")
        schedule(DURATION_B_MS) { endPhaseB(info, p) }
    }

    private fun endPhaseB(info: HudSelfTestDisplay, p: HudSelfTestPresentation) {
        if (cancelled) return
        val proj = projection
        val stopped = try {
            proj?.stop() ?: true
        } catch (error: Throwable) {
            val desc = describe(error)
            if (projectionError == null) projectionError = desc
            false
        }
        val previousStop = projectionStopOk
        projectionStopOk = if (previousStop == null) stopped else previousStop && stopped
        proj?.let { pstate ->
            projectionAction = "${projectionAction ?: "start:?"};stop:${pstate.lastAction ?: "?"}:${pstate.lastResult ?: "?"}"
            pstate.lastError?.let { if (projectionError == null) projectionError = it }
        }
        presentation = null
        currentCard = null
        runCatching { p.dismiss() }
        results.add(HudSelfTestDisplayResult(info.id, info.width, info.height, true, null, "A+B"))
        index++
        runNext()
    }

    private fun finish() {
        if (cancelled) return
        probeMachine()
        val run = HudSelfTestRun(
            startedAtMs = startedAtMs,
            finishedAtMs = System.currentTimeMillis(),
            expectedDisplayId = runCatching {
                ZeekrDisplayRouter.hudDisplayResult(activity).display?.displayId
            }.getOrNull(),
            testedDisplayIds = selected.map { it.id },
            displayResults = results.toList(),
            presentationOk = presentationOk,
            presentationError = presentationError,
            projectionStart = projectionStartOk,
            projectionStop = projectionStopOk,
            projectionAction = projectionAction,
            projectionError = projectionError,
            dim = dimProbe,
            canWriteSettings = canWriteSettings,
            settingValue = settingValue,
            habCreate = habCreate,
            habOpen = habOpen,
            habError = habError,
            ecarxSummary = ecarxSummary,
            rawDisplays = rawDisplays,
            providerSurface = providerSurface,
            habProbeSummary = habProbeSummary,
            dimNaviServiceCheck = dimNaviServiceCheck,
        )
        // Flush machine probe results immediately so QR scans capture HAB/DIM/DISP
        // evidence even if the user scans before answering or dismisses the prompt.
        HudDiagnosticsStore.updateSelfTestState(
            run.toState(seenId = null, seenA = false, seenB = false, verdict = HudSelfTestVerdict.PENDING, seenAnswered = false),
        )
        running = false
        val callback = onDone
        onDone = null
        if (callback != null) callback(run) else releaseHold()
    }

    private fun probeMachine() {
        val app = activity.applicationContext
        dimProbe = runCatching { GeelyClusterProjection.probeForSelfTest(app) }.getOrElse {
            GeelyClusterProjection.SelfTestProbe(error = describe(it))
        }
        canWriteSettings = dimProbe.canWriteSettings
        settingValue = dimProbe.settingValue
        val hab = probeHab()
        habCreate = hab.first
        habOpen = hab.second
        habError = hab.third
        ecarxSummary = probeEcarx(app)
        habProbeSummary = runCatching { HabProbe.probe() }.getOrElse { "dl=err err=${describe(it)}" }
        dimNaviServiceCheck = runCatching { HabProbe.checkDimNaviService() }.getOrDefault(-1)
        rawDisplays = dumpRawDisplays(app)
        providerSurface = runCatching { com.shilapi.xcertplay.hud.zeekr.EcarxReflect.providerSurfaceSummary() }.getOrElse { describe(it) }
    }

    private fun dumpRawDisplays(app: Context): String = runCatching {
        val dm = app.getSystemService(DisplayManager::class.java) ?: return@runCatching "dm_null"
        dm.displays.joinToString(" ; ") { d ->
            val mode = runCatching { "${d.mode.physicalWidth}x${d.mode.physicalHeight}" }.getOrDefault("?")
            val name = DiagnosticRedactor.redact(d.name.orEmpty()).orEmpty().replace('\n', ' ').take(48)
            "D${d.displayId}[name=$name mode=$mode flags=${d.flags} state=${d.state}]"
        }
    }.getOrElse { describe(it) }

    private fun probeHab(): Triple<Long?, Int?, String?> = try {
        val manager = HabManager()
        try {
            val ok = manager.open(ZeekrHudRegion.WIDTH, ZeekrHudRegion.HEIGHT, HabManager.DEFAULT_CHANNEL_ARGUMENT)
            Triple(
                manager.lastCreateResult,
                manager.lastOpenResult,
                if (ok) null else manager.lastFailure,
            )
        } finally {
            runCatching { manager.close() }
        }
    } catch (error: Throwable) {
        Triple(null, null, describe(error))
    }

    private fun probeEcarx(app: Context): String? = runCatching {
        val cls = Class.forName("com.shilapi.xcertplay.ZeekrEcarxDiagnostics", false, app.classLoader)
        val instance = cls.getField("INSTANCE").get(null)
        val method = cls.getMethod("metadataSummary", ClassLoader::class.java)
        method.invoke(instance, app.classLoader) as? String
    }.getOrNull()

    private var currentCard: HudSelfTestCardView? = null

    private fun showOverlayCard(info: HudSelfTestDisplay, phase: String) {
        val root = activity.findViewById<ViewGroup>(android.R.id.content) ?: return
        hideOverlay()
        val frame = FrameLayout(activity).apply { setBackgroundColor(Color.BLACK) }
        val card = HudSelfTestCardView(activity).apply {
            update(info.id, info.width, info.height, phase)
        }
        frame.addView(card, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(frame, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        frame.elevation = 1000f
        frame.isClickable = true
        overlay = frame
        currentCard = card
    }

    private fun hideOverlay() {
        (overlay?.parent as? ViewGroup)?.removeView(overlay)
        overlay = null
        currentCard = null
    }

    private fun dismissPresentation() {
        val p = presentation
        presentation = null
        currentCard = null
        runCatching { p?.dismiss() }
    }

    private fun schedule(delayMs: Long, block: () -> Unit) {
        cancelPending()
        val runnable = Runnable {
            pending = null
            if (!cancelled) block()
        }
        pending = runnable
        handler.postDelayed(runnable, delayMs)
    }

    private fun cancelPending() {
        pending?.let { handler.removeCallbacks(it) }
        pending = null
    }

    private fun describe(error: Throwable): String {
        var cause = error
        while (cause is InvocationTargetException && cause.cause != null) cause = cause.cause!!
        return cause.javaClass.simpleName + (cause.message?.replace('\n', ' ')?.trim()?.let { ": $it" } ?: "")
    }

    companion object {
        val DEFAULT_DISPLAY_IDS = setOf(2, 3, 4)
        const val DURATION_A_MS = 2_000L
        const val DURATION_B_MS = 4_000L
        const val DURATION_D0_MS = 3_000L
    }
}

internal class HudSelfTestCardView(context: Context) : View(context) {
    private var displayId = 0
    private var phase = "A"
    private var displayWidth = 0
    private var displayHeight = 0
    private val cardWidth = ZeekrHudRegion.WIDTH
    private val cardHeight = ZeekrHudRegion.HEIGHT
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; style = Paint.Style.FILL }
    private val cardFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(0, 229, 255); style = Paint.Style.FILL }
    private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 10f
    }
    private val big = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }
    private val small = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        textSize = 34f
    }

    fun update(id: Int, width: Int, height: Int, phaseName: String) {
        displayId = id
        displayWidth = width
        displayHeight = height
        phase = phaseName
        contentDescription = "D$id $phaseName ${cardWidth}x$cardHeight display ${width}x$height"
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val isPhaseB = phase == "B"
        // Bright solid card fills maximize visibility on both optical AR-HUD combiners
        // (where black is transparent) and LCD clusters; dimmed surround survives cropping.
        fill.color = if (isPhaseB) Color.rgb(52, 42, 0) else Color.rgb(0, 40, 52)
        cardFill.color = if (isPhaseB) Color.rgb(255, 214, 0) else Color.rgb(0, 229, 255)
        canvas.drawRect(0f, 0f, w, h, fill)
        val marginX = w * 0.06f
        val marginY = h * 0.12f
        val availW = (w - 2 * marginX).coerceAtLeast(1f)
        val availH = (h - 2 * marginY).coerceAtLeast(1f)
        val scale = minOf(availW / cardWidth.toFloat(), availH / cardHeight.toFloat())
        val boxW = cardWidth * scale
        val boxH = cardHeight * scale
        val left = (w - boxW) / 2f
        val top = (h - boxH) / 2f
        border.color = Color.WHITE
        border.strokeWidth = (boxH * 0.03f).coerceIn(6f, 14f)
        small.textSize = minOf(44f, boxH * 0.14f).coerceAtLeast(18f)
        canvas.drawRect(left, top, left + boxW, top + boxH, cardFill)
        canvas.drawRect(left, top, left + boxW, top + boxH, border)
        big.textSize = minOf(boxW * 0.24f, boxH * 0.46f).coerceAtLeast(24f)
        val label = "D$displayId $phase"
        val baseline = top + boxH / 2f - (big.descent() + big.ascent()) / 2f
        canvas.drawText(label, w / 2f, baseline, big)
        val geom = "${cardWidth}x$cardHeight"
        canvas.drawText(geom, w / 2f, top + small.textSize + border.strokeWidth + 8f, small)
        canvas.drawText("display ${displayWidth}x${displayHeight}", w / 2f, top + boxH - border.strokeWidth - 10f, small)
    }
}

internal class HudSelfTestPresentation(context: Context, display: Display) : Presentation(context, display) {
    private data class CardState(val id: Int, val w: Int, val h: Int, val phase: String)

    private var cardView: HudSelfTestCardView? = null
    private var state: CardState? = null

    val card: HudSelfTestCardView? get() = cardView

    fun updateCard(id: Int, width: Int, height: Int, phase: String) {
        state = CardState(id, width, height, phase)
        cardView?.update(id, width, height, phase)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val frame = FrameLayout(context).apply { setBackgroundColor(Color.BLACK) }
        val view = HudSelfTestCardView(context)
        state?.let { view.update(it.id, it.w, it.h, it.phase) }
        frame.addView(view, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        cardView = view
        setContentView(frame)
        window?.decorView?.setBackgroundColor(Color.BLACK)
    }
}

internal object HudSelfTestReport {
    fun reportText(): String {
        val s = HudDiagnosticsStore.snapshot().selfTest
        if (s.ranAtMs == 0L && s.verdict == "none") return "not run"
        val seen = when {
            s.seenDisplayId != null -> "D${s.seenDisplayId}"
            s.seenNone -> "none"
            else -> "unknown"
        }
        val phases = buildString {
            if (s.seenPhaseA) append("A")
            if (s.seenPhaseB) append("B")
        }.ifEmpty { "none" }
        val lines = ArrayList<String>()
        lines += "verdict=${s.verdict}"
        lines += "tested=${s.testedDisplayIds.joinToString(",").ifEmpty { "none" }} expected=${s.expectedDisplayId ?: "none"}"
        lines += "seen=$seen phase=$phases"
        lines += "presentation ok=${s.presentationOk ?: "?"} err=${s.presentationError?.let { DiagnosticRedactor.redact(it) } ?: "none"}"
        lines += "projection start=${s.projectionStart ?: "?"} stop=${s.projectionStop ?: "?"} " +
            "action=${s.projectionAction ?: "none"} err=${s.projectionError?.let { DiagnosticRedactor.redact(it) } ?: "none"}"
        lines += "dimNavi service=${s.dimService ?: "?"} status=${s.dimStatus ?: "?"} " +
            "statusErr=${s.dimStatusError?.let { DiagnosticRedactor.redact(it) } ?: "none"} " +
            "writeTrue=${s.dimSetTrue ?: "?"} writeFalse=${s.dimSetFalse ?: "?"} restore=${s.dimRestore ?: "?"} " +
            "err=${s.dimError?.let { DiagnosticRedactor.redact(it) } ?: "none"}"
        lines += "settings canWrite=${s.settingsCanWrite ?: "?"} key_car_settings_hud_navigation=${s.settingValue ?: "?"}"
        lines += "hab habCreate=${s.habCreate ?: "?"} habOpen=${s.habOpen ?: "?"} " +
            "err=${s.habError?.let { DiagnosticRedactor.redact(it) } ?: "none"}"
        lines += "ecarx read-only=${s.ecarxSummary?.let { DiagnosticRedactor.redact(it) } ?: "unavailable"}"
        s.detail?.lineSequence()?.forEach { line ->
            if (line.isNotBlank()) lines += DiagnosticRedactor.redact(line) ?: "redacted"
        }
        if (s.detail?.contains("summary=") != true) {
            val dimFlag = when (s.dimService) { true -> "1"; false -> "0"; null -> "?" }
            val dimSt = when (s.dimStatus) { true -> "1"; false -> "0"; null -> "?" }
            val pres = when (s.presentationOk) { true -> "1"; false -> "0"; null -> "?" }
            lines += "summary=dl=? sym=? hc=${s.habCreate ?: "?"} ho1702=${s.habOpen ?: "?"} errno=? dns=? dim=$dimFlag/$dimSt pres=$pres hm=${s.habCreate ?: "?"}/${s.habOpen ?: "?"}"
        }
        return lines.joinToString("\n")
    }
}
