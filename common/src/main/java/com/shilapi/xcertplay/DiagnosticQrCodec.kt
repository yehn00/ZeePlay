package com.shilapi.xcertplay

import android.content.Context
import android.hardware.usb.UsbManager
import android.os.Build
import com.shilapi.xcertplay.airplay.CarPlayNavigationState
import com.shilapi.xcertplay.airplay.HudScreen
import com.shilapi.xcertplay.diagnostics.HudLinkDiagnostics
import com.shilapi.xcertplay.host.BuildConfig
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.hud.zeekr.ZeekrDisplayClassifier
import com.shilapi.xcertplay.hud.zeekr.ZeekrDisplayRouter
import com.shilapi.xcertplay.hud.zeekr.ZeekrHabHudOutput
import com.shilapi.xcertplay.hud.zeekr.ZeekrHudRegion
import com.shilapi.xcertplay.network.CarHotspotStatus
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Encodes a full-link, redacted, pure-ASCII diagnostic snapshot for offline QR scanning
 * (target <= 900B, hard cap 1050B, no gzip/Base64, no Chinese inside the QR payload).
 */
internal object DiagnosticQrCodec {
    const val TARGET_BYTES = 1000
    const val MAX_BYTES = 1350

    data class DisplayRow(
        val id: Int,
        val width: Int,
        val height: Int,
        val flags: Int,
        val reason: String,
        val sanitizedName: String,
    )

    data class DiagnosticSnapshot(
        val timestampMillis: Long,
        val uptimeSeconds: Long,
        val versionName: String,
        val versionCode: Long,
        val edition: String,
        val model: String,
        val device: String,
        val sdkInt: Int,
        val osDisplay: String,
        val hudEnabled: Boolean,
        val hudMode: String,
        val hudDark: Boolean,
        val ecEnabled: Boolean,
        val habSupported: Boolean,
        val habSupportReason: String,
        val habLibs: String,
        val habWidth: Int,
        val habHeight: Int,
        val hudSizePercent: Int,
        val mapStreamWidth: Int,
        val mapStreamHeight: Int,
        val hostRunning: Boolean,
        val hostPresentationActive: Boolean,
        val hostPresentationError: String?,
        val hostTickStatus: String,
        val hostTickAgeSeconds: Long?,
        val hostArState: String,
        val link: String,
        val stage: String,
        val connectDurationMs: Long,
        val disconnectCount: Int,
        val usbAttachedCount: Int,
        val netMode: String,
        val mainActive: Boolean,
        val mainWidth: Int,
        val mainHeight: Int,
        val cardWanted: Boolean,
        val cardSession: Boolean,
        val cardWidth: Int,
        val cardHeight: Int,
        val mapWanted: Boolean,
        val mapSession: Boolean,
        val mapWidth: Int,
        val mapHeight: Int,
        val phoneOwnsGuidance: Boolean,
        val routeGuidanceActive: Boolean,
        val turnGuidancePresent: Boolean,
        val turnGuidanceAgeSeconds: Long?,
        val modesSummary: String?,
        val milestones: List<DiagnosticLogBuffer.Milestone>,
        val displayCount: Int,
        val selectedDisplayId: Int?,
        val selectedLevel: String,
        val displayRows: List<DisplayRow>,
        val habOpen: Boolean,
        val habConsecutiveFailures: Int,
        val habLastRejectCode: Int?,
        val habTripped: Boolean,
        val habLastError: String?,
        val ecarxCarOk: Boolean,
        val ecarxFnOk: Boolean,
        val ecarxDimCreated: Boolean,
        val ecarxDimState: String,
        val ecarxNaviBound: Boolean,
        val ecarxTbtStarted: Boolean,
        val ecarxGuidanceActive: Boolean,
        val ecarxFunc1Supported: Boolean?,
        val ecarxFunc2Supported: Boolean?,
        val ecarxLastError: String?,
        val errors: List<DiagnosticLogBuffer.LogEntry>,
        val selfTest: HudDiagnosticsStore.SelfTestState = HudDiagnosticsStore.SelfTestState(),
        val rawDisplays: String = "",
        val providerSurface: String = "",
        val habLastCreateResult: Long? = null,
        val habLastOpenResult: Int? = null,
        val ultraEnabled: Boolean = false,
        val ultraSupported: Boolean? = null,
        val ultraRuntime: String? = null,
    )

    data class EncodedQrPayload(
        val text: String,
        val byteCount: Int,
        val truncationLevel: Int,
    )

    fun collect(context: Context, nowMillis: Long = System.currentTimeMillis()): DiagnosticSnapshot {
        val app = context.applicationContext
        val pkg = runCatching { app.packageManager.getPackageInfo(app.packageName, 0) }.getOrNull()
        val versionName = pkg?.versionName ?: "unknown"
        @Suppress("DEPRECATION")
        val versionCode = pkg?.let {
            if (Build.VERSION.SDK_INT >= 28) it.longVersionCode else it.versionCode.toLong()
        } ?: 0L

        val classification = runCatching {
            ZeekrDisplayRouter.hudDisplayResult(app).classification
        }.getOrElse {
            ZeekrDisplayClassifier.ClassificationResult(null, ZeekrDisplayClassifier.MatchLevel.NONE, emptyList(), emptyList())
        }
        val habProbe = runCatching { ZeekrHabHudOutput.probe() }.getOrElse {
            ZeekrHabHudOutput.Companion.ProbeResult(false, "probe_err", "", "")
        }
        val hudModeInt = ZeekrHudSettings.mode(app)
        val hudMode = when (hudModeInt) {
            ZeekrHudSettings.MODE_CARD -> "card"
            ZeekrHudSettings.MODE_COMPACT -> "compact"
            else -> "map"
        }
        val sel = classification.selected
        val mapSize = if (sel != null) {
            ZeekrHudSettings.mapStreamSize(app, sel.width, sel.height)
        } else {
            ZeekrHudSettings.mapStreamSize(app)
        }

        val linkSnap = HudLinkDiagnostics.snapshot()
        val wireless = AirPlayPersistence.loadWirelessEnabled(app)
        val effectiveLink = if (linkSnap.link != "NONE") linkSnap.link else if (wireless) "WCP" else "USB"
        val netMode = if (wireless) {
            val base = when (AirPlayPersistence.loadWirelessHotspotMode(app)) {
                WirelessHotspotMode.WIFI_P2P -> "P2P"
                WirelessHotspotMode.LOCAL_ONLY_HOTSPOT -> "LOH"
                WirelessHotspotMode.MANUAL -> "MAN"
                WirelessHotspotMode.EXISTING_WIFI -> "EXT"
            }
            val hotspotOn = runCatching { CarHotspotStatus.isEnabled(app) }.getOrNull()
            if (hotspotOn == true) "$base/AP1" else if (hotspotOn == false) "$base/AP0" else base
        } else "USB"
        val usbCount = runCatching {
            app.getSystemService(UsbManager::class.java)?.deviceList?.size ?: 0
        }.getOrDefault(0)

        val sinkSnap = HudDiagnosticsStore.snapshot()
        val tickAge = if (sinkSnap.host.lastTickAtMs > 0L) {
            ((nowMillis - sinkSnap.host.lastTickAtMs) / 1000L).coerceAtLeast(0L)
        } else null
        val tgAt = CarPlayNavigationState.lastTurnGuidanceAtMillis
        val tgAge = if (tgAt > 0L) ((nowMillis - tgAt) / 1000L).coerceAtLeast(0L) else null
        val uptimeSec = ((nowMillis - DiagnosticLogBuffer.processStartMillis) / 1000L).coerceAtLeast(0L)

        val rows = classification.entries.map { entry ->
            DisplayRow(
                id = entry.snapshot.id,
                width = entry.snapshot.width,
                height = entry.snapshot.height,
                flags = entry.snapshot.flags,
                reason = entry.reason,
                sanitizedName = entry.sanitizedName,
            )
        }

        return DiagnosticSnapshot(
            timestampMillis = nowMillis,
            uptimeSeconds = uptimeSec,
            versionName = versionName,
            versionCode = versionCode,
            edition = if (BuildConfig.IS_ZEEKR) "zeekr" else "standard",
            model = Build.MODEL.orEmpty(),
            device = Build.DEVICE.orEmpty(),
            sdkInt = Build.VERSION.SDK_INT,
            osDisplay = Build.DISPLAY.orEmpty(),
            hudEnabled = BuildConfig.IS_ZEEKR && ZeekrInteractionSettings.hudEnabled(app),
            hudMode = hudMode,
            hudDark = ZeekrHudSettings.darkEnabled(app),
            ecEnabled = BuildConfig.IS_ZEEKR && ZeekrInteractionSettings.hudEnabled(app),
            habSupported = habProbe.supported,
            habSupportReason = habProbe.reason,
            habLibs = habProbe.libsSummary,
            habWidth = ZeekrHudRegion.WIDTH,
            habHeight = ZeekrHudRegion.HEIGHT,
            hudSizePercent = ZeekrHudSettings.layoutSizePercent(app, hudModeInt),
            mapStreamWidth = mapSize.first,
            mapStreamHeight = mapSize.second,
            hostRunning = sinkSnap.host.running,
            hostPresentationActive = sinkSnap.host.presentationActive,
            hostPresentationError = sinkSnap.host.presentationError,
            hostTickStatus = sinkSnap.host.lastTickStatus,
            hostTickAgeSeconds = tickAge,
            hostArState = sinkSnap.host.arHudState,
            link = effectiveLink,
            stage = linkSnap.stage,
            connectDurationMs = linkSnap.connectDurationMs,
            disconnectCount = linkSnap.disconnectCount,
            usbAttachedCount = usbCount,
            netMode = netMode,
            mainActive = linkSnap.mainStream.active,
            mainWidth = linkSnap.mainStream.width,
            mainHeight = linkSnap.mainStream.height,
            cardWanted = CarPlayNavigationState.wanted(HudScreen.CARD),
            cardSession = CarPlayNavigationState.hasSession(HudScreen.CARD),
            cardWidth = linkSnap.cardStream.width,
            cardHeight = linkSnap.cardStream.height,
            mapWanted = CarPlayNavigationState.wanted(HudScreen.MAP),
            mapSession = CarPlayNavigationState.hasSession(HudScreen.MAP),
            mapWidth = linkSnap.mapStream.width,
            mapHeight = linkSnap.mapStream.height,
            phoneOwnsGuidance = CarPlayNavigationState.phoneOwnsGuidance,
            routeGuidanceActive = CarPlayNavigationState.routeGuidanceActive,
            turnGuidancePresent = CarPlayNavigationState.turnGuidance != null,
            turnGuidanceAgeSeconds = tgAge,
            modesSummary = CarPlayNavigationState.lastModesDiagnostic(),
            milestones = DiagnosticLogBuffer.milestoneSnapshots(),
            displayCount = rows.size,
            selectedDisplayId = sel?.id,
            selectedLevel = classification.level.code,
            displayRows = rows,
            habOpen = sinkSnap.hab.open,
            habConsecutiveFailures = sinkSnap.hab.consecutiveFailures,
            habLastRejectCode = sinkSnap.hab.lastRejectCode,
            habTripped = sinkSnap.hab.tripped,
            habLastError = sinkSnap.hab.lastError,
            ecarxCarOk = sinkSnap.ecarx.carOk,
            ecarxFnOk = sinkSnap.ecarx.fnOk,
            ecarxDimCreated = sinkSnap.ecarx.dimCreated,
            ecarxDimState = sinkSnap.ecarx.dimState,
            ecarxNaviBound = sinkSnap.ecarx.naviBound,
            ecarxTbtStarted = sinkSnap.ecarx.tbtStarted,
            ecarxGuidanceActive = sinkSnap.ecarx.guidanceActive,
            ecarxFunc1Supported = sinkSnap.ecarx.func1Supported,
            ecarxFunc2Supported = sinkSnap.ecarx.func2Supported,
            ecarxLastError = sinkSnap.ecarx.lastError,
            errors = DiagnosticLogBuffer.extractErrorEntries(8),
            selfTest = sinkSnap.selfTest,
            rawDisplays = runCatching {
                val dm = app.getSystemService(android.hardware.display.DisplayManager::class.java)
                dm?.displays?.joinToString(";") { d ->
                    val mode = runCatching { "${d.mode.physicalWidth}x${d.mode.physicalHeight}" }.getOrDefault("?")
                    val name = sanitizeTokenText(d.name.orEmpty(), 12).replace(' ', '_')
                    "D${d.displayId}:$mode:f${d.flags}:s${d.state}:$name"
                }.orEmpty()
            }.getOrDefault(""),
            providerSurface = runCatching {
                com.shilapi.xcertplay.hud.zeekr.EcarxReflect.compactProviderSummary()
            }.getOrDefault(""),
            habLastCreateResult = sinkSnap.hab.lastCreateResult,
            habLastOpenResult = sinkSnap.hab.lastOpenResult,
            ultraEnabled = runCatching { AirPlayPersistence.loadCarPlayUltra(app) }.getOrDefault(false),
            ultraSupported = probeZeekrVehicleSupported(
                app.classLoader,
                Build.MODEL.orEmpty(),
                Build.DISPLAY.orEmpty(),
                Build.DEVICE.orEmpty(),
            ),
            ultraRuntime = runCatching { UltraDiagnostics.snapshot() }.getOrNull(),
        )
    }

    private fun probeZeekrVehicleSupported(
        classLoader: ClassLoader,
        model: String,
        display: String,
        device: String = "",
    ): Boolean? = runCatching {
        val cls = Class.forName("com.shilapi.xcertplay.ZeekrVehicleState", false, classLoader)
        val companion = cls.getField("Companion").get(null)
        val compCls = companion.javaClass
        val threeArg = runCatching {
            compCls.getMethod("supported", String::class.java, String::class.java, String::class.java)
        }.getOrNull()
        if (threeArg != null) {
            threeArg.invoke(companion, model, display, device) as? Boolean
        } else {
            compCls.getMethod("supported", String::class.java, String::class.java)
                .invoke(companion, model, display) as? Boolean
        }
    }.getOrNull()

    fun encode(snapshot: DiagnosticSnapshot): EncodedQrPayload {
        var bestUnderMax: EncodedQrPayload? = null
        for (level in 0..3) {
            val ascii = toPureAscii(buildPayload(snapshot, level))
            val candidate = EncodedQrPayload(ascii, ascii.length, level)
            if (ascii.length <= TARGET_BYTES) return candidate
            if (ascii.length <= MAX_BYTES && bestUnderMax == null) bestUnderMax = candidate
        }
        if (bestUnderMax != null) return bestUnderMax
        // P3 floor: hard truncate on a line boundary if an extraordinary edge case exceeds 1050B.
        val floor = toPureAscii(buildPayload(snapshot, 3))
        val marker = "\n~TRUNC"
        val budget = (MAX_BYTES - marker.length).coerceAtLeast(1)
        val cut = floor.lastIndexOf('\n', budget).takeIf { it > 0 } ?: budget
        val clipped = floor.substring(0, cut) + marker
        return EncodedQrPayload(clipped, clipped.length, 3)
    }

    private fun buildPayload(s: DiagnosticSnapshot, truncLevel: Int): String {
        val utc = SimpleDateFormat("yyyyMMdd'T'HHmm'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date(s.timestampMillis))
        val lines = ArrayList<String>(24)
        lines += "ZPDIAG v1 t=$utc up=${s.uptimeSeconds}s" + if (truncLevel > 0) " trunc=$truncLevel" else ""
        lines += "APP v=${tok(s.versionName, 20)}(${s.versionCode}) ed=${s.edition} " +
            "mod=${tok(s.model, 20)} dev=${tok(s.device, 16)} sdk=${s.sdkInt} os=${tok(s.osDisplay, 24)}"
        lines += "CFG hud=${b(s.hudEnabled)} mode=${s.hudMode}(dk=${b(s.hudDark)}) ec=${b(s.ecEnabled)} " +
            "hab=${b(s.habSupported)} sz=${s.habWidth}x${s.habHeight} pct=${s.hudSizePercent} map=${s.mapStreamWidth}x${s.mapStreamHeight}"
        lines += formatUltraLine(s, truncLevel)
        val hostPErr = if (truncLevel >= 3 && s.hostPresentationError.isNullOrBlank()) {
            ""
        } else {
            " pErr=${slimErr(s.hostPresentationError, 24)}"
        }
        lines += "HOST run=${b(s.hostRunning)} pres=${b(s.hostPresentationActive)}$hostPErr " +
            "tick=${tok(s.hostTickStatus, 12)} " +
            "tAge=${s.hostTickAgeSeconds?.let { "${it}s" } ?: "none"} ar=${tok(s.hostArState, 16)}"
        lines += "NET link=${tok(s.link, 8)} st=${tok(s.stage, 10)} connMs=${s.connectDurationMs} " +
            "dc=${s.disconnectCount} usb=${s.usbAttachedCount} net=${tok(s.netMode, 14)}"
        lines += "STR main=${b(s.mainActive)}/${s.mainWidth}x${s.mainHeight} " +
            "card=${b(s.cardWanted)}/${b(s.cardSession)}/${s.cardWidth}x${s.cardHeight} " +
            "map=${b(s.mapWanted)}/${b(s.mapSession)}/${s.mapWidth}x${s.mapHeight}"

        val modesPart = if (truncLevel >= 3) "" else {
            val cap = when (truncLevel) {
                0 -> 20
                1 -> 36
                else -> 48
            }
            val cleaned = s.modesSummary?.let { sanitizeTokenText(it, cap) }
            if (!cleaned.isNullOrEmpty()) " modes=$cleaned" else ""
        }
        lines += "NAV owns=${b(s.phoneOwnsGuidance)} rga=${b(s.routeGuidanceActive)} tg=${b(s.turnGuidancePresent)} " +
            "tgAge=${s.turnGuidanceAgeSeconds?.let { "${it}s" } ?: "none"}$modesPart"

        val bootLine = if (s.milestones.isNotEmpty()) {
            val keepMilestones = when {
                truncLevel >= 3 -> s.milestones.take(2)
                truncLevel >= 2 -> s.milestones.take(4)
                else -> s.milestones
            }
            "BOOT " + keepMilestones.joinToString(" ") { m ->
                "+%.1fs:%s".format(Locale.US, m.offsetMillis / 1000.0, tok(m.label, 14))
            }
        } else null
        if (bootLine != null && truncLevel < 3) lines += bootLine

        val selTxt = s.selectedDisplayId?.toString() ?: "none"
        lines += "DISP cnt=${s.displayCount} sel=$selTxt lvl=${s.selectedLevel}"
        val prioritizedRows = selectDisplayRows(s.displayRows, maxRows = if (truncLevel >= 2) 4 else 5)
        for ((idx, row) in prioritizedRows.rows.withIndex()) {
            val nmSuffix = if (truncLevel >= 3) "" else " nm=${tok(row.sanitizedName, 12)}"
            lines += " $idx:id=${row.id} ${row.width}x${row.height} f=0x${row.flags.toString(16)} r=${tok(row.reason, 18)}$nmSuffix"
        }
        if (prioritizedRows.omitted > 0) {
            lines += " more=+${prioritizedRows.omitted}"
        }

        val habCreate = s.habLastCreateResult ?: s.selfTest.habCreate
        val habOpen = s.habLastOpenResult ?: s.selfTest.habOpen
        val habRaw = if (habCreate != null || habOpen != null) " hc=${habCreate ?: "?"} ho=${habOpen ?: "?"}" else ""
        val habErrPart = if (truncLevel >= 3 && s.habLastError.isNullOrBlank()) {
            ""
        } else {
            " err=${slimErr(s.habLastError, 24)}"
        }
        lines += "HAB sup=${b(s.habSupported)}(${tok(s.habSupportReason, 16)}) libs=${tok(s.habLibs, 24)} " +
            "open=${b(s.habOpen)} fail=${s.habConsecutiveFailures} rc=${s.habLastRejectCode ?: 0} " +
            "trip=${b(s.habTripped)}$habRaw$habErrPart"
        val ecxErr = if (s.ecarxLastError.isNullOrBlank()) "" else " err=${slimErr(s.ecarxLastError, 72)}"
        lines += "ECX car=${b(s.ecarxCarOk)} fn=${b(s.ecarxFnOk)} dim=${b(s.ecarxDimCreated)}(${tok(s.ecarxDimState, 8)}) " +
            "navi=${b(s.ecarxNaviBound)} tbt=${b(s.ecarxTbtStarted)} gAct=${b(s.ecarxGuidanceActive)} " +
            "sup=F1:${tri(s.ecarxFunc1Supported)},F2:${tri(s.ecarxFunc2Supported)}$ecxErr"
        lines += "SELF ${formatSelfLine(s.selfTest)}"
        if (s.providerSurface.isNotBlank()) {
            val apiCap = if (truncLevel >= 3) 135 else 280
            lines += "API ${slimErr(s.providerSurface, apiCap)}"
        }
        if (s.rawDisplays.isNotBlank()) {
            lines += "RAW ${slimErr(s.rawDisplays, if (truncLevel >= 3) 130 else 140)}"
        }
        val dimDetail = s.errors.firstOrNull {
            it.message.contains("dim_unavailable", ignoreCase = true)
        }?.message ?: s.selfTest.projectionError
        val dimLine = if (!dimDetail.isNullOrBlank() && dimDetail.contains("dim_unavailable", ignoreCase = true)) {
            "DIM ${slimErr(dimDetail, if (truncLevel >= 3) 110 else 260)}"
        } else null

        if (truncLevel < 3) {
            if (dimLine != null) lines += dimLine
            if (s.errors.isNotEmpty()) {
                val errCap = when (truncLevel) {
                    0 -> 8
                    1 -> 6
                    else -> 3
                }
                val msgCap = if (truncLevel >= 1) 64 else 80
                val kept = s.errors.take(errCap)
                lines += "ERR(${s.errors.size}):"
                for (err in kept) {
                    val ageSec = ((s.timestampMillis - err.lastMillis) / 1000L).coerceAtLeast(0L)
                    val rep = if (err.times > 1) " x${err.times}" else ""
                    lines += " -${ageSec}s ${tok(err.tag, 8)}:${slimErr(err.message, msgCap)}$rep"
                }
            }
        } else {
            // At trunc=3, keep core proof lines intact and pack DIM/ERR/BOOT into remaining MAX_BYTES.
            var used = lines.sumOf { it.length + 1 }
            fun tryAppend(line: String): Boolean {
                val cost = line.length + 1
                if (used + cost > MAX_BYTES) return false
                lines += line
                used += cost
                return true
            }
            if (dimLine != null) {
                if (!tryAppend(dimLine)) {
                    val avail = MAX_BYTES - used - 1
                    if (avail >= 24) tryAppend("DIM ${slimErr(dimDetail!!, avail - 4)}")
                }
            }
            if (s.errors.isNotEmpty()) {
                val header = "ERR(${s.errors.size}):"
                if (used + header.length + 1 < MAX_BYTES) {
                    val added = ArrayList<String>(2)
                    var errUsed = header.length + 1
                    for (err in s.errors.take(2)) {
                        val ageSec = ((s.timestampMillis - err.lastMillis) / 1000L).coerceAtLeast(0L)
                        val rep = if (err.times > 1) " x${err.times}" else ""
                        val prefix = " -${ageSec}s ${tok(err.tag, 8)}:"
                        val full = prefix + slimErr(err.message, 48) + rep
                        if (used + errUsed + full.length + 1 <= MAX_BYTES) {
                            added += full
                            errUsed += full.length + 1
                        } else {
                            val avail = MAX_BYTES - used - errUsed - prefix.length - rep.length - 1
                            if (avail >= 16) {
                                val clipped = prefix + slimErr(err.message, avail) + rep
                                added += clipped
                                errUsed += clipped.length + 1
                            }
                            break
                        }
                    }
                    if (added.isNotEmpty()) {
                        lines += header
                        lines.addAll(added)
                        used += errUsed
                    }
                }
            }
            if (bootLine != null) tryAppend(bootLine)
        }
        return lines.joinToString("\n")
    }

    private data class SelectedRows(val rows: List<DisplayRow>, val omitted: Int)

    private fun selectDisplayRows(rows: List<DisplayRow>, maxRows: Int): SelectedRows {
        if (rows.size <= maxRows) return SelectedRows(rows, 0)
        val picked = ArrayList<DisplayRow>(maxRows)
        fun addMatching(pred: (DisplayRow) -> Boolean) {
            for (r in rows) {
                if (picked.size >= maxRows) return
                if (r !in picked && pred(r)) picked.add(r)
            }
        }
        addMatching { it.reason.startsWith("sel:") }
        addMatching { it.reason == "unclass_pres" || it.reason == "ambig_hdmi" }
        addMatching { "cluster" in it.reason }
        addMatching { true }
        return SelectedRows(picked, (rows.size - picked.size).coerceAtLeast(0))
    }

    fun formatHumanSummary(context: Context, s: DiagnosticSnapshot): String {
        val displaySummary = if (s.selectedDisplayId != null) {
            val row = s.displayRows.firstOrNull { it.id == s.selectedDisplayId }
            context.getString(
                R.string.settings_diag_summary_display_hit,
                s.selectedDisplayId,
                row?.width ?: 0,
                row?.height ?: 0,
                s.selectedLevel,
                s.displayCount,
            )
        } else {
            val unclass = s.displayRows.filter { it.reason == "unclass_pres" || it.reason == "ambig_hdmi" }
            if (unclass.isNotEmpty()) {
                val first = unclass.first()
                context.getString(
                    R.string.settings_diag_summary_display_unclassified,
                    s.displayCount,
                    first.id,
                    first.width,
                    first.height,
                )
            } else {
                context.getString(R.string.settings_diag_summary_display_none, s.displayCount)
            }
        }
        val recentErr = s.errors.drop(1).firstOrNull()
        val errText = (recentErr ?: s.errors.firstOrNull())?.let { slimErr(it.message, 96) }
            ?: context.getString(R.string.settings_diag_summary_none)
        return buildString {
            appendLine(context.getString(R.string.settings_diag_summary_app, s.edition, s.versionName, s.versionCode, s.model, s.sdkInt))
            appendLine(context.getString(R.string.settings_diag_summary_conn, s.link, s.stage, b(s.mainActive), b(s.cardSession), b(s.mapSession)))
            appendLine(displaySummary)
            appendLine(context.getString(R.string.settings_diag_summary_hab, b(s.habSupported), s.habSupportReason, b(s.habOpen), b(s.habTripped)) +
                " · err=${s.habLastError ?: "none"}")
            appendLine(context.getString(R.string.settings_diag_summary_ecarx, b(s.ecarxCarOk), b(s.ecarxFnOk), s.ecarxDimState, b(s.ecarxNaviBound), tri(s.ecarxFunc1Supported), tri(s.ecarxFunc2Supported)))
            appendLine(formatUltraLine(s, truncLevel = 0))
            if (s.selfTest.verdict != "none") {
                val selfText = "${s.selfTest.verdict} seen=${selfSeenToken(s.selfTest)} " +
                    "pj=${tri(s.selfTest.projectionStart)}/${tri(s.selfTest.projectionStop)} " +
                    "dim=${tri(s.selfTest.dimService)}/${tri(s.selfTest.dimStatus)}"
                appendLine(context.getString(R.string.settings_diag_summary_self, selfText))
            }
            append(context.getString(R.string.settings_diag_summary_err, errText))
        }
    }

    private fun selfSeenToken(s: HudDiagnosticsStore.SelfTestState): String {
        val id = s.seenDisplayId
        if (id != null) {
            val phase = buildString {
                if (s.seenPhaseA) append("A")
                if (s.seenPhaseB) append("B")
            }
            return "$id$phase"
        }
        return if (s.seenNone) "none" else "?"
    }

    private fun formatUltraLine(s: DiagnosticSnapshot, truncLevel: Int): String {
        val rt = s.ultraRuntime?.takeIf { it.isNotBlank() }?.let {
            " " + sanitizeTokenText(it, if (truncLevel >= 3) 72 else 96)
        }.orEmpty()
        return "ULT en=${b(s.ultraEnabled)} sup=${tri(s.ultraSupported)}$rt"
    }

    private fun formatSelfLine(s: HudDiagnosticsStore.SelfTestState): String {
        if (s.ranAtMs == 0L && s.verdict == "none") return "v=none"
        val dim = "${tri(s.dimService)}:${tri(s.dimStatus)}:${tri(s.dimSetTrue)}:${tri(s.dimSetFalse)}"
        val pErr = s.presentationError?.takeIf { it.isNotBlank() }?.let { " pe=${slimErr(it, 18)}" }.orEmpty()
        val hErr = s.habError?.takeIf { it.isNotBlank() }?.let { " he=${slimErr(it, 18)}" }.orEmpty()
        val hp = extractCompactHabProbe(s.detail)?.let { " hp=$it" }.orEmpty()
        val dns = extractDimNaviService(s.detail)?.let { " dns=$it" }.orEmpty()
        return "v=${tok(s.verdict, 20)} seen=${selfSeenToken(s)} exp=${s.expectedDisplayId ?: "none"} " +
            "pres=${tri(s.presentationOk)}$pErr pj=${tri(s.projectionStart)}/${tri(s.projectionStop)} " +
            "dim=$dim set=${tri(s.settingsCanWrite)}:${s.settingValue ?: "?"} " +
            "hc=${s.habCreate ?: "?"} ho=${s.habOpen ?: "?"}$hErr$hp$dns"
    }

    internal fun extractCompactHabProbe(detail: String?): String? {
        if (detail.isNullOrBlank()) return null
        val raw = detail.lineSequence()
            .firstOrNull { it.startsWith("habProbe=") }
            ?.substringAfter("habProbe=")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return null
        val dlErrIdx = raw.indexOf("dlerr=")
        val head = if (dlErrIdx >= 0) raw.substring(0, dlErrIdx).trim() else raw
        val tokens = LinkedHashMap<String, String>()
        for (part in head.split(Regex("\\s+"))) {
            val eq = part.indexOf('=')
            if (eq > 0 && eq < part.length - 1) {
                tokens[part.substring(0, eq)] = part.substring(eq + 1)
            }
        }
        val dl = tokens["dl"]
        val compact = when {
            dl == "ok" -> tokens["err"]?.let { "err=$it" } ?: tokens["ho1702"]?.let { "ho=$it" } ?: "ok"
            dl == "skip" -> tokens["reason"]?.let { "skip:$it" } ?: "skip"
            dl != null -> if (dl == "fail") "dl=fail" else tokens["err"]?.let { "dl=$dl:$it" } ?: "dl=$dl"
            else -> raw
        }
        return tok(compact, 22)
    }

    internal fun extractDimNaviService(detail: String?): String? {
        if (detail.isNullOrBlank()) return null
        val raw = detail.lineSequence()
            .firstOrNull { it.startsWith("dimNaviService=") }
            ?.substringAfter("dimNaviService=")
            ?.trim()
            ?: return null
        return raw.takeIf { it == "-1" || it == "0" || it == "1" }
    }

    private fun b(v: Boolean): Int = if (v) 1 else 0
    private fun tri(v: Boolean?): String = when (v) {
        true -> "1"
        false -> "0"
        null -> "?"
    }

    private fun slimErr(raw: String?, maxLen: Int): String {
        if (raw.isNullOrBlank()) return "none"
        val redacted = DiagnosticRedactor.redact(raw) ?: return "redacted"
        val slimmed = redacted
            .replace("java.lang.", "")
            .replace("com.ecarx.xui.adaptapi.", "")
            .replace("InvocationTargetException", "ITE")
        return sanitizeTokenText(slimmed, maxLen)
    }

    private fun tok(raw: String, maxLen: Int): String =
        sanitizeTokenText(raw, maxLen).replace(' ', '_').ifEmpty { "none" }

    internal fun sanitizePii(raw: String): String {
        val step1 = DiagnosticRedactor.redact(raw) ?: ""
        return step1
            .replace(VIN_REGEX, "[vin]")
            .replace(COORD_REGEX, "[coord]")
            .replace(MAC_REGEX, "[mac]")
            .replace(IPV4_REGEX, "[ip]")
            .replace(IPV6_REGEX, "[ip]")
    }

    private fun sanitizeTokenText(raw: String, maxLen: Int): String {
        val safe = sanitizePii(raw)
        val sb = StringBuilder(minOf(safe.length, maxLen))
        for (c in safe) {
            if (sb.length >= maxLen) break
            sb.append(
                when {
                    c == '\n' || c == '\r' || c == '\t' -> ' '
                    c in '\u0020'..'\u007e' -> c
                    else -> '?'
                },
            )
        }
        return sb.toString().trim().ifEmpty { "none" }
    }

    private fun toPureAscii(text: String): String {
        val scrubbed = text.lines().joinToString("\n") { line ->
            // Re-run PII scrubbing line-by-line (never dropping structured keys).
            line
                .replace(VIN_REGEX, "[vin]")
                .replace(COORD_REGEX, "[coord]")
                .replace(MAC_REGEX, "[mac]")
                .replace(IPV4_REGEX, "[ip]")
                .replace(IPV6_REGEX, "[ip]")
        }
        val sb = StringBuilder(scrubbed.length)
        for (c in scrubbed) {
            sb.append(
                when {
                    c == '\n' -> '\n'
                    c in '\u0020'..'\u007e' -> c
                    else -> '?'
                },
            )
        }
        return sb.toString()
    }

    private val VIN_REGEX = Regex("(?=.*\\d)(?=.*[A-Z])[A-HJ-NPR-Z0-9]{17}")
    private val COORD_REGEX = Regex("-?\\d{1,3}\\.\\d{4,}")
    private val MAC_REGEX = Regex("(?i)(?<![0-9a-f])(?:[0-9a-f]{2}:){5}[0-9a-f]{2}(?![0-9a-f])")
    private val IPV4_REGEX = Regex("(?<![0-9])(?:[0-9]{1,3}\\.){3}[0-9]{1,3}(?![0-9])")
    private val IPV6_REGEX = Regex("(?i)(?:[0-9a-f]{1,4}:)*[0-9a-f]{0,4}::[0-9a-f:]*(?:%[a-z0-9_.-]+)?|(?:[0-9a-f]{1,4}:){7}[0-9a-f]{1,4}")
}
