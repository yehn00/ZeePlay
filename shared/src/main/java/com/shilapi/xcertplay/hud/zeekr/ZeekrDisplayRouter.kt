/*
 * DiPlay — Zeekr adaptation. GPLv3 (see LICENSE).
 *
 * Picks the instrument-cluster / HUD presentation display on a Zeekr 001 DHU.
 * Pure open Android API (DisplayManager). Written for the fork; no third-party
 * code. Device-specific constants are marked TODO and must be confirmed from
 * `dumpsys display` / `dumpsys SurfaceFlinger --display-id` on the car.
 */
package com.shilapi.xcertplay.hud.zeekr

import android.content.Context
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.util.Log
import android.view.Display

object ZeekrDisplayRouter {
    private const val TAG = "Zeekr-Display"

    data class HudDisplayResult(
        val display: Display?,
        val classification: ZeekrDisplayClassifier.ClassificationResult,
    )

    /** Candidate presentation displays, main display (id 0) excluded. */
    fun presentationDisplays(context: Context): List<Display> {
        val dm = context.getSystemService(DisplayManager::class.java) ?: return emptyList()
        val byCategory = dm.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION).toList()
        val all = dm.displays.toList()
        return (byCategory + all).distinctBy { it.displayId }
            .filter { it.isValid && it.displayId != Display.DEFAULT_DISPLAY }
    }

    /** The Zeekr cluster display (2560x536, ±5%), or null. */
    fun clusterDisplay(context: Context): Display? {
        val candidates = presentationDisplays(context)
        candidates.firstOrNull { val p = sizeOf(it); ZeekrDisplays.isCluster(p.x, p.y) }
            ?.let { return logPick("cluster-size", it) }
        candidates.firstOrNull { nameHints(it, "cluster", "instrument") }?.let { return logPick("cluster-name", it) }
        return null
    }

    /** A named windshield panel, the measured HUD geometry, or a unique 800x480 HDMI HUD. */
    fun hudDisplay(context: Context): Display? = hudDisplayResult(context).display

    /**
     * Classifies every attached display and returns the selected HUD display (or null) alongside
     * the full diagnostic classification result for caller-owned logging.
     */
    fun hudDisplayResult(context: Context): HudDisplayResult {
        val dm = context.getSystemService(DisplayManager::class.java)
            ?: return HudDisplayResult(
                null,
                ZeekrDisplayClassifier.ClassificationResult(
                    selected = null,
                    level = ZeekrDisplayClassifier.MatchLevel.NONE,
                    entries = emptyList(),
                    unclassifiedPresentations = emptyList(),
                ),
            )
        val byCategory = dm.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION).toList()
        val presIds = byCategory.mapTo(HashSet()) { it.displayId }
        val all = (byCategory + dm.displays.toList()).distinctBy { it.displayId }
        val snapshots = all.map { d ->
            val size = sizeOf(d)
            ZeekrDisplayClassifier.DisplaySnapshot(
                id = d.displayId,
                name = d.name.orEmpty(),
                width = size.x,
                height = size.y,
                flags = d.flags,
                isValid = d.isValid,
                inPresentationCategory = d.displayId in presIds,
            )
        }
        val result = ZeekrDisplayClassifier.classify(snapshots)
        val picked = result.selected?.let { sel -> all.firstOrNull { it.displayId == sel.id } }
        if (picked != null) {
            logPick(result.level.code, picked)
        } else {
            Log.i(TAG, "no HUD display selected; ${result.diagnosticSummary()}")
        }
        return HudDisplayResult(picked, result)
    }

    private fun sizeOf(display: Display): Point = Point().also { display.getRealSize(it) }

    private fun nameHints(display: Display, vararg hints: String): Boolean {
        val n = display.name?.lowercase() ?: return false
        return hints.any { n.contains(it) }
    }

    private fun logPick(how: String, d: Display): Display {
        Log.i(TAG, "picked display by $how: id=${d.displayId} name=${d.name} size=${sizeOf(d)}")
        return d
    }
}
