/*
 * ZeePlay — Zeekr factory hotspot configuration reader. GPLv3 (see LICENSE).
 *
 * On the Zeekr head units the factory SoftAP is the only hotspot that carries
 * CarPlay without the driver typing credentials. Reading it means calling the
 * hidden WifiManager surface, which is what the shipped 8295 build does:
 *
 *   getWifiApState()                -> int, 13 = WIFI_AP_STATE_ENABLED
 *   getWifiApConfiguration()        -> WifiConfiguration
 *   setWifiApConfiguration(cfg)     -> boolean
 *   setWifiApEnabled(cfg, enabled)  -> boolean   (uid 1000 + TETHER_PRIVILEGED)
 *   stopSoftAp()                    -> boolean
 *
 * and reading the band from WifiConfiguration's hidden `apBand` field so the
 * hotspot can be pushed to 5 GHz before a wireless CarPlay session.
 *
 * None of it is required for the app to work: on a build without the privilege
 * every call returns false and the driver keeps the hand-entered credentials.
 */
package com.shilapi.xcertplay.network

import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import android.util.Log
import java.lang.reflect.Method

object ZeekrApConfigReader {

    private const val TAG = "Zeekr-AP"

    /** WIFI_AP_STATE_ENABLED. */
    const val AP_STATE_ENABLED = 13

    /** apBand value for 5 GHz in WifiConfiguration's hidden field. */
    const val AP_BAND_5GHZ = 1

    private fun method(name: String, vararg parameters: Class<*>): Method? =
        runCatching { WifiManager::class.java.getMethod(name, *parameters) }.getOrNull()

    private fun bandField() = runCatching {
        WifiConfiguration::class.java.getDeclaredField("apBand").apply { isAccessible = true }
    }.getOrNull()

    /** True while the factory hotspot is enabled. */
    fun isFactoryHotspotEnabled(wifiManager: WifiManager): Boolean {
        val invoke = method("getWifiApState") ?: return false
        return runCatching { invoke.invoke(wifiManager) as? Int == AP_STATE_ENABLED }
            .getOrDefault(false)
    }

    /** The local-part of the factory hotspot, or null when it cannot be read. */
    data class FactoryHotspot(val ssid: String, val passphrase: String, val apBand: Int) {
        val fiveGhz: Boolean get() = apBand == AP_BAND_5GHZ
    }

    /**
     * Reads the factory hotspot credentials.
     *
     * Reads the plain `SSID` / `preSharedKey` fields. On firmware that has moved
     * them into SecurityParams these are null and the caller falls back to the
     * hand-entered credentials — the failure is logged, never thrown.
     */
    fun read(wifiManager: WifiManager): FactoryHotspot? {
        val getter = method("getWifiApConfiguration") ?: return null
        val configuration = runCatching {
            getter.invoke(wifiManager) as? WifiConfiguration
        }.onFailure {
            Log.w(TAG, "getWifiApConfiguration failed: ${it.javaClass.simpleName}")
        }.getOrNull() ?: return null

        val ssid = configuration.SSID?.trim()?.takeIf { it.isNotEmpty() }
        val passphrase = configuration.preSharedKey
        if (ssid == null || passphrase == null) {
            Log.i(TAG, "factory hotspot readable=false (hidden fields are withheld on this build)")
            return null
        }
        val band = bandField()?.let { field ->
            runCatching { field.getInt(configuration) }.getOrDefault(0)
        } ?: 0
        return FactoryHotspot(ssid = ssid, passphrase = passphrase, apBand = band)
    }

    /**
     * Moves the factory hotspot to 5 GHz. Returns true when it was already 5 GHz
     * or when the write was accepted. Requires the privileged tethering
     * permissions; without them the write throws and the answer is false.
     */
    fun requestFiveGigahertz(wifiManager: WifiManager): Boolean {
        val getter = method("getWifiApConfiguration") ?: return false
        val setter = method("setWifiApConfiguration", WifiConfiguration::class.java) ?: return false
        val band = bandField() ?: return false
        val configuration = runCatching {
            getter.invoke(wifiManager) as? WifiConfiguration
        }.getOrNull() ?: return false
        val current = runCatching { band.getInt(configuration) }.getOrDefault(-1)
        if (current == AP_BAND_5GHZ) return true
        return runCatching {
            band.setInt(configuration, AP_BAND_5GHZ)
            setter.invoke(wifiManager, configuration) as? Boolean ?: true
        }.onFailure {
            Log.w(TAG, "5GHz request rejected: ${it.javaClass.simpleName}")
        }.getOrDefault(false)
    }

    /** Turns the factory hotspot on or off through the hidden API. */
    fun setEnabled(wifiManager: WifiManager, enabled: Boolean): Boolean {
        val invoke = method(
            "setWifiApEnabled",
            WifiConfiguration::class.java,
            java.lang.Boolean.TYPE,
        ) ?: return false
        return runCatching {
            invoke.invoke(wifiManager, null, enabled) as? Boolean ?: false
        }.onFailure {
            Log.w(TAG, "setWifiApEnabled($enabled) rejected: ${it.javaClass.simpleName}")
        }.getOrDefault(false)
    }

    fun stop(wifiManager: WifiManager): Boolean {
        val invoke = method("stopSoftAp") ?: return false
        return runCatching { invoke.invoke(wifiManager) as? Boolean ?: false }.getOrDefault(false)
    }
}
