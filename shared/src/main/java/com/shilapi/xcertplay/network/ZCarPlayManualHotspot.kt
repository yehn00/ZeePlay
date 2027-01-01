package com.shilapi.xcertplay.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.os.Looper
import android.util.Log
import com.shilapi.xcertplay.orchestration.ManualHotspotBand
import com.shilapi.xcertplay.orchestration.ManualHotspotSecurity
import com.shilapi.xcertplay.transport.Iap2WirelessSecurity
import java.io.InterruptedIOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.NetworkInterface
import java.util.Collections
import java.util.Locale

/**
 * Ported from ZCarPlay 2.3.167 `m21.start()` manual/factory hotspot branch.
 *
 * ZCarPlay's manual branch does not read or validate the active SoftAP configuration and does not
 * require the platform to report the hotspot on. It waits for a local AP interface, scores
 * `ap`/`softap` above `p2p` and `wlan`, reads the live channel from the Wi-Fi station info and
 * scan results, takes a multicast lock, and reports the interface address. The privileged branch
 * (`m21` with flag 128 clear) is not used here: this build is not a system app, so the platform
 * rejects the SoftAP read.
 */
class ZCarPlayManualHotspot(
    context: Context,
    private val ssid: String,
    private val passphrase: String,
    private val band: ManualHotspotBand,
    private val security: ManualHotspotSecurity,
    private val preferredInterface: String?,
    private val log: (String) -> Unit,
    private val cancelled: () -> Boolean,
) : WirelessHotspotManager {
    private val app = context.applicationContext
    private val connectivity = app.getSystemService(ConnectivityManager::class.java)
    private val wifi = app.getSystemService(WifiManager::class.java)
        ?: throw IllegalStateException("WifiManager is unavailable")
    private val iap2Security = when (security) {
        ManualHotspotSecurity.OPEN -> Iap2WirelessSecurity.NONE
        ManualHotspotSecurity.WPA2 -> Iap2WirelessSecurity.WPA_WPA2
        ManualHotspotSecurity.WPA3_TRANSITION -> Iap2WirelessSecurity.WPA3_TRANSITION
        ManualHotspotSecurity.WPA3 -> Iap2WirelessSecurity.WPA3_ONLY
    }

    @Volatile private var closed = false
    private var multicastLock: WifiManager.MulticastLock? = null

    init {
        require(ssid.isNotBlank()) { "ssid must not be blank" }
        require('\u0000' !in ssid) { "ssid must not contain U+0000" }
        require('\u0000' !in passphrase) { "passphrase must not contain U+0000" }
        require(passphrase.isEmpty() || passphrase.length in 8..63) {
            "passphrase must be empty or between 8 and 63 characters"
        }
        require(iap2Security == Iap2WirelessSecurity.NONE || passphrase.isNotEmpty()) {
            "passphrase is required for secured manual hotspots"
        }
        require(iap2Security != Iap2WirelessSecurity.NONE || passphrase.isEmpty()) {
            "passphrase must be empty for open manual hotspots"
        }
    }

    override fun start(timeoutMillis: Long): WirelessHotspotInfo {
        check(Looper.myLooper() != Looper.getMainLooper()) {
            "ZCarPlayManualHotspot.start must not run on the main thread"
        }
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000L
        var reportedMissingChannel = false
        while (!closed) {
            if (cancelled()) throw InterruptedIOException("Manual hotspot startup cancelled")
            val selected = selectInterface()
            if (selected != null) {
                val frequency = readLiveFrequency(selected)
                val channel = frequency?.let(::channelFromFrequency) ?: 0
                if (channel == 0 && !reportedMissingChannel) {
                    reportedMissingChannel = true
                    log("Could not read the live hotspot channel; reporting iAP2 channel 0")
                }
                acquireMulticastLock()
                val bssid = selected.mac
                val allAddresses = listOfNotNull(selected.address, selected.ipv6LinkLocal)
                log(
                    "manual hotspot attached iface=${selected.name} " +
                        "host=${selected.address.hostAddress} " +
                        "ipv6=${selected.ipv6LinkLocal?.hostAddress ?: "none"} " +
                        "bssid=${bssid ?: "unavailable"} " +
                        "channel=$channel frequency=${frequency?.let { "${it}MHz" } ?: "unknown"} " +
                        "score=${selected.score}",
                )
                return WirelessHotspotInfo(
                    ssid = ssid,
                    passphrase = passphrase,
                    security = iap2Security,
                    channel = channel,
                    frequencyMHz = frequency,
                    bssid = bssid,
                    interfaceName = selected.name,
                    hostAddress = selected.address,
                    bandLabel = bandLabel(frequency, band),
                    backend = WirelessHotspotBackend.MANUAL_HOTSPOT,
                    hostAddresses = allAddresses,
                    accessPointBssid = bssid?.let(::parseAddress),
                )
            }
            if (System.nanoTime() >= deadline) {
                throw WirelessStartupException(
                    WirelessStartupFailure.HOTSPOT_NOT_READY,
                    "Timed out after ${timeoutMillis}ms waiting for the manual hotspot: " +
                        "local hotspot interface was not found",
                )
            }
            try {
                Thread.sleep(POLL_MILLIS)
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException("Interrupted while waiting for the manual hotspot")
            }
        }
        throw InterruptedIOException("Manual hotspot manager is closed")
    }

    override fun close() {
        closed = true
        val lock = multicastLock
        multicastLock = null
        if (lock != null) {
            runCatching {
                if (lock.isHeld) lock.release()
            }.onFailure { Log.w(TAG, "multicast lock release failed", it) }
        }
    }

    private fun acquireMulticastLock() {
        if (multicastLock != null) return
        runCatching {
            wifi.createMulticastLock(MULTICAST_LOCK_TAG).apply {
                setReferenceCounted(false)
                acquire()
                multicastLock = this
            }
        }.onFailure { Log.w(TAG, "multicast lock unavailable", it) }
    }

    private fun selectInterface(): Selected? {
        val defaultInterface = runCatching {
            connectivity?.activeNetwork?.let { connectivity?.getLinkProperties(it)?.interfaceName }
        }.getOrNull()
        return runCatching {
            Collections.list(NetworkInterface.getNetworkInterfaces())
                .asSequence()
                .filter { it.isUp && !it.isLoopback }
                .filter { it.name != defaultInterface && !excluded(it.name) }
                .mapNotNull { network ->
                    val addresses = network.inetAddresses.toList()
                    val address = addresses
                        .filterIsInstance<Inet4Address>()
                        .firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
                        ?: return@mapNotNull null
                    val ipv6LinkLocal = addresses
                        .filterIsInstance<Inet6Address>()
                        .firstOrNull { it.isLinkLocalAddress && !it.isLoopbackAddress && it.scopeId != 0 }
                    var score = score(network.name, address)
                    if (preferredInterface != null && preferredInterface == network.name) score += 1000
                    Selected(network.name, address, ipv6LinkLocal, hardwareAddress(network), score)
                }
                .maxByOrNull { it.score }
        }.getOrElse {
            Log.w(TAG, "interface scan failed", it)
            null
        }
    }

    private fun readLiveFrequency(selected: Selected): Int? {
        runCatching {
            val info = wifi.connectionInfo
            if (info != null && ssid == stripQuotes(info.ssid) && info.frequency > 0) {
                return info.frequency
            }
        }
        val mac = selected.mac ?: return null
        return runCatching {
            wifi.scanResults
                ?.firstOrNull { it.SSID == ssid && mac.equals(it.BSSID, ignoreCase = true) && it.frequency > 0 }
                ?.frequency
        }.getOrNull()
    }

    private fun hardwareAddress(network: NetworkInterface): String? = runCatching {
        val bytes = network.hardwareAddress ?: return@runCatching null
        if (bytes.size != 6) return@runCatching null
        bytes.joinToString(":") { String.format(Locale.ROOT, "%02x", it.toInt() and 0xff) }
    }.getOrNull()

    private data class Selected(
        val name: String,
        val address: Inet4Address,
        val ipv6LinkLocal: Inet6Address?,
        val mac: String?,
        val score: Int,
    )

    companion object {
        private const val TAG = "ZCarPlayManualHotspot"
        private const val POLL_MILLIS = 250L

        /** ZCarPlay's m21.start() fixed 60 s deadline. */
        const val TIMEOUT_MILLIS = 60_000L
        private const val MULTICAST_LOCK_TAG = "xcertplay-vehicle-hotspot-mdns"
        private val EXCLUDED_INTERFACES = listOf("lo", "dummy", "rmnet", "r_rmnet", "tun", "ppp", "sit", "ip6", "bond")

        /**
         * ZCarPlay's interface score: ap/softap above p2p above wlan, with a private-address
         * bonus. Kept as a pure function so the selection order is testable.
         */
        internal fun score(name: String, address: Inet4Address): Int {
            val lower = name.lowercase(Locale.ROOT)
            var score = when {
                lower.startsWith("ap") || lower.contains("softap") -> 100
                lower.startsWith("p2p") -> 80
                lower.startsWith("wlan") -> 70
                else -> 0
            }
            val bytes = address.address
            val first = bytes[0].toInt() and 0xff
            val second = bytes[1].toInt() and 0xff
            score += when {
                first == 192 && second == 168 -> 30
                address.isSiteLocalAddress -> 20
                else -> 0
            }
            return score
        }

        private fun excluded(name: String): Boolean =
            EXCLUDED_INTERFACES.any { name.startsWith(it) }

        internal fun channelFromFrequency(frequency: Int): Int = when {
            frequency == 2484 -> 14
            frequency in 2412..2472 && (frequency - 2407) % 5 == 0 -> (frequency - 2407) / 5
            frequency in 5160..5895 && (frequency - 5000) % 5 == 0 -> (frequency - 5000) / 5
            frequency in 5955..7115 && (frequency - 5950) % 5 == 0 -> (frequency - 5950) / 5
            else -> 0
        }

        internal fun bandLabel(frequencyMHz: Int?, configured: ManualHotspotBand): String = when {
            frequencyMHz != null && frequencyMHz >= 5955 -> "6 GHz"
            frequencyMHz != null && frequencyMHz >= 5160 -> "5 GHz"
            frequencyMHz != null -> "2.4 GHz"
            configured == ManualHotspotBand.GHZ_2_4 -> "2.4 GHz"
            configured == ManualHotspotBand.GHZ_5 -> "5 GHz"
            else -> "Auto"
        }

        private fun stripQuotes(value: String?): String {
            val trimmed = value?.trim().orEmpty()
            return if (trimmed.length >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
                trimmed.substring(1, trimmed.length - 1)
            } else {
                trimmed
            }
        }

        private fun parseAddress(value: String): ByteArray? {
            val parts = value.split(":")
            if (parts.size != 6) return null
            return runCatching {
                ByteArray(6) { parts[it].toInt(16).toByte() }
            }.getOrNull()
        }
    }
}
