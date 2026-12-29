package com.shilapi.xcertplay.network

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import java.io.Closeable

/** Keeps wireless CarPlay responsive while the session is active, including in the background. */
internal class WirelessPerformanceLock(
    context: Context,
    private val log: (String) -> Unit,
) : Closeable {
    private val appContext = context.applicationContext
    private var highPerformance: WifiManager.WifiLock? = null
    private var lowLatency: WifiManager.WifiLock? = null

    @Synchronized
    fun acquire() {
        // Best effort only: a lock failure must never break the wireless session.
        val wasHeld = highPerformance != null || lowLatency != null
        try {
            val manager = appContext.getSystemService(WifiManager::class.java)
            if (manager == null) {
                log("Wireless Wi-Fi lock unavailable: no WifiManager")
                com.shilapi.xcertplay.diagnostics.ProbeDiagnostics.wifiLockFailure()
                return
            }
            if (highPerformance == null) {
                highPerformance = acquire(manager, WifiManager.WIFI_MODE_FULL_HIGH_PERF, "xcertplay:high-performance")
            }
            // Android applies low latency only while the app is foreground; high performance covers background use.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && lowLatency == null) {
                lowLatency = acquire(manager, WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "xcertplay:low-latency")
            }
        } catch (error: RuntimeException) {
            log("Wireless Wi-Fi lock unavailable: ${error.message}")
            com.shilapi.xcertplay.diagnostics.ProbeDiagnostics.wifiLockFailure()
        }
        // Diagnostic state only, recorded on change so repeated acquires stay silent.
        if (!wasHeld && (highPerformance != null || lowLatency != null)) recordState(acquired = true)
    }

    private fun recordState(acquired: Boolean) {
        com.shilapi.xcertplay.diagnostics.ProbeDiagnostics.wifiLockState(
            highPerformanceHeld = highPerformance?.isHeld,
            lowLatencyHeld = lowLatency?.isHeld,
            acquired = acquired,
        )
    }

    private fun acquire(manager: WifiManager, mode: Int, tag: String): WifiManager.WifiLock? {
        return try {
            manager.createWifiLock(mode, tag).apply {
                setReferenceCounted(false)
                acquire()
                log("Wireless Wi-Fi lock acquired: $tag")
            }
        } catch (error: RuntimeException) {
            log("Wireless Wi-Fi lock unavailable: $tag: ${error.message}")
            com.shilapi.xcertplay.diagnostics.ProbeDiagnostics.wifiLockFailure()
            null
        }
    }

    @Synchronized
    override fun close() {
        val wasHeld = highPerformance != null || lowLatency != null
        listOfNotNull(lowLatency, highPerformance).forEach { lock ->
            try {
                if (lock.isHeld) lock.release()
            } catch (error: RuntimeException) {
                log("Wireless Wi-Fi lock release failed: ${error.message}")
                com.shilapi.xcertplay.diagnostics.ProbeDiagnostics.wifiLockFailure()
            }
        }
        lowLatency = null
        highPerformance = null
        if (wasHeld) {
            log("Wireless Wi-Fi lock released")
            com.shilapi.xcertplay.diagnostics.ProbeDiagnostics.wifiLockState(
                highPerformanceHeld = false,
                lowLatencyHeld = false,
                acquired = false,
            )
        }
    }
}
