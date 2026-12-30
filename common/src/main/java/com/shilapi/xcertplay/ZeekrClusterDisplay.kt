/*
 * ZeePlay — Zeekr instrument-cluster display.
 *
 * Per-OEM cluster descriptor in the style of GeelyClusterDisplay / DiLink4ClusterDisplay:
 * it recognises the Zeekr 001 instrument-cluster panel so ClusterMapPresentation can pick it
 * and show the CarPlay cluster stream there. Compiled in both editions but only ever matches
 * in the Zeekr edition (BuildConfig.IS_ZEEKR), so standard builds are unaffected. The stream
 * geometry comes from the measured panel in CarPlayHostActivity.clusterDisplayConfig(), so no
 * per-OEM stream descriptor is needed here.
 *
 * Confirmed on the 001 (dumpsys display): the cluster is logical Display 1, "HDMI Screen"
 * uniqueId local:3 (port 3), 2560 x 536, EXTERNAL + FLAG_PRESENTATION. The car's other
 * presentation panels — 1024 x 576 (local:4) and 1280 x 360 (local:5) — are narrower than the
 * 2000 px floor, so the match below uniquely selects the cluster.
 */
package com.shilapi.xcertplay

import android.view.Display
import com.shilapi.xcertplay.hud.zeekr.ZeekrDisplays

internal object ZeekrClusterDisplay {

    /** Active only in the Zeekr edition; never engages on standard builds. */
    fun supported(): Boolean = com.shilapi.xcertplay.host.BuildConfig.IS_ZEEKR

    /**
     * Matches Zeekr 001 (2560x536) as well as Zeekr 007 / 007GT / 7X / MIX / 8155 cluster
     * panels (1920x720, 1920x532, 1920x600, 1600x600, 1440x540, 2048x720, 1920x480).
     * Requires aspect >= 2.15:1 and excludes known HUD sizes so HUDs (1280x640, 1024x576,
     * 800x480) and 16:9 / 16:10 rear, passenger, or center screens are never selected.
     * Gated by [supported] so this never claims another OEM's cluster.
     */
    fun matches(displayId: Int, width: Int, height: Int, flags: Int): Boolean =
        supported() &&
            displayId != Display.DEFAULT_DISPLAY &&
            (flags and Display.FLAG_PRESENTATION) != 0 &&
            !ZeekrDisplays.isHud(width, height) &&
            width >= 1400 &&          // excludes 1280x360 auxiliary strip (local:5 on 001)
            height in 440..820 &&
            width * 100 >= height * 215

    fun matches(display: Display, width: Int, height: Int): Boolean {
        if (!supported() ||
            display.displayId == Display.DEFAULT_DISPLAY ||
            (display.flags and Display.FLAG_PRESENTATION) == 0 ||
            ZeekrDisplays.isHud(width, height)
        ) return false
        if (matches(display.displayId, width, height, display.flags)) return true
        val name = display.name.orEmpty()
        return ZeekrDisplays.isLegacyCluster(width, height, name) || isNamedCluster(name)
    }

    internal fun isNamedCluster(name: String): Boolean {
        if (name.contains("hud", ignoreCase = true)) return false
        return name.contains("仪表") ||
            name.contains("cluster", ignoreCase = true) ||
            name.contains("dim", ignoreCase = true) ||
            name.contains("instrument", ignoreCase = true)
    }
}
