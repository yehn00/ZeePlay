package com.shilapi.xcertplay

import android.content.Context
import com.shilapi.xcertplay.hud.BydCallPopupGuard
import com.shilapi.xcertplay.hud.BydOutputSettings

/**
 * Settings lines for the diagnostic report header that issues needed and reports lacked: call audio
 * and the BYD call popup (#1237), multi-window resolution (#1219) and the dashboard song (#1110).
 * Settings appear under their preference keys, so a report line maps straight to a backup entry.
 * Values after "since app start:" live in memory only: a report saved after a restart shows them reset.
 */
internal object DiagnosticSettingsReport {
    fun lines(context: Context): List<String> = listOf(
        callSettings(context),
        "Multi-window resolution: adapt_pip_resolution=${AirPlayPersistence.loadAdaptPipResolution(context)}",
        BydOutputSettings.clusterSongDiagnosticReport(context),
        configFingerprint(context),
    ) + com.shilapi.xcertplay.diagnostics.ProbeDiagnostics.reportLines()

    /**
     * Saved display/video preferences in one line, so a probe report is attributable to a
     * configuration. Saved values may differ from the active session; the declared canvas and
     * frame rate of the last negotiation are in the display snapshot below, and the decoder that
     * actually configured is in the probe lines. Read-only: nothing here changes a setting.
     */
    fun configFingerprint(context: Context): String =
        "Config fingerprint (saved, may differ from active session): " +
            "transport=${if (AirPlayPersistence.loadWirelessEnabled(context)) "wireless" else "USB"} " +
            "codec=${if (AirPlayPersistence.loadHevcEnabled(context)) "HEVC" else "H.264"} " +
            "fps=${AirPlayPersistence.loadFps(context)} " +
            "smooth=${AirPlayPersistence.loadSmoothVideo(context)} " +
            "direct=${AirPlayPersistence.loadDirectVideoOutput(context)} " +
            "resolutionPercent=${AirPlayPersistence.loadDisplayScalePercent(context)} " +
            "uiScalePercent=${AirPlayPersistence.loadUiScalePercent(context)} " +
            "pixelBudget=${AirPlayPersistence.loadPixelBudgetTier(context).name}"

    fun callSettings(context: Context): String =
        "Call settings: call_echo_cancellation=${AirPlayPersistence.loadCallEchoCancellation(context)} " +
            "phone_audio_route=${BydOutputSettings.phoneAudioRoute(context)} " +
            "call_speakerphone=${AirPlayPersistence.loadCallSpeakerphone(context)} " +
            "call_media_output=${AirPlayPersistence.loadCallMediaOutput(context)} " +
            "hide_byd_call_popup=${AirPlayPersistence.loadHideBydCallPopup(context)} " +
            "bt_suspend_during_carplay=${AirPlayPersistence.loadBtSuspendDuringCarplay(context)} " +
            "bt_suspend_delay_s=${AirPlayPersistence.loadBtSuspendDelaySeconds(context)}; " +
            "since app start: callPopupStatus=${BydCallPopupGuard.status}"
}
