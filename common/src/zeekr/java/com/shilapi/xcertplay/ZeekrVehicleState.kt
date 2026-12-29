package com.shilapi.xcertplay

import com.shilapi.xcertplay.transport.VehicleGear
import com.shilapi.xcertplay.transport.VehicleSpeedReading
import com.shilapi.xcertplay.transport.VehicleSpeedSample
import com.shilapi.xcertplay.transport.VehicleStatusSnapshot

/** Raw SDK event; -1 is a read fallback, 1 is allowed on Zeekr vendor sensors only — never for parked video. */
internal data class ZeekrSensorValue(val timestampNs: Long, val value: Number?, val availability: Int?)

/** One healthy-connection snapshot; every field stays null until the car actually reports it. */
internal data class ZeekrVehicleSnapshot(
    val gear: VehicleGear?,
    val speedKmh: Double?,
    val batteryPercent: Double?,
    val rangeKm: Int?,
)

/** Separates last-change timestamps from successful reads and invalidates every connection epoch. */
internal class ZeekrVehicleState {
    private var epoch = 0L
    private var epochStartedAt = 0L
    private var gearEventNs = 0L
    private var speedEventNs = 0L
    private var speedAvailability: Int? = null
    private var connected = false
    private var readAtNs = -1L
    private var gear: VehicleGear? = null
    private var kmh: Double? = null
    private var percent: Double? = null
    private var rangeKm: Int? = null
    private var parkInputsAvailable = false
    private var availability = "unread"
    private val samples = ArrayList<VehicleSpeedSample>()

    @Synchronized fun begin(nowNs: Long = 0): Long { epoch++; clear(); epochStartedAt = nowNs; return epoch }
    @Synchronized fun connected(ticket: Long) { if (ticket == epoch) connected = true }
    @Synchronized fun invalidate(ticket: Long) { if (ticket == epoch) { epoch++; clear() } }
    @Synchronized fun isConnected(ticket: Long): Boolean = epoch == ticket && connected
    @Synchronized fun clearSamples() = samples.clear()

    @Synchronized fun publish(ticket: Long, speed: ZeekrSensorValue?, shift: ZeekrSensorValue?,
        battery: ZeekrSensorValue?, nowNs: Long, collectSpeed: Boolean, range: ZeekrSensorValue? = null) {
        if (epoch != ticket || !connected) return
        fun baseValid(value: ZeekrSensorValue?): Boolean = value != null &&
            value.timestampNs > 0 && value.timestampNs <= nowNs && value.value?.toDouble()?.isFinite() == true
        // Standard sensors (speed, gear) remain strict (0 or -1); Zeekr vendor 0x6000xxxx sensors
        // (battery, range) legitimately emit availability == 1 on 8295 firmware.
        fun validStandard(value: ZeekrSensorValue?): Boolean =
            baseValid(value) && (value!!.availability == 0 || value.availability == -1)
        fun validVendor(value: ZeekrSensorValue?): Boolean =
            baseValid(value) && (value!!.availability == 0 || value.availability == -1 || value.availability == 1)
        val nextGear = shift?.takeIf(::validStandard)?.value?.toDouble()?.let { raw ->
            if (raw != raw.toInt().toDouble()) null else when (raw.toInt()) {
                0 -> VehicleGear.PARK
                1 -> VehicleGear.REVERSE
                2 -> VehicleGear.NEUTRAL
                3 -> VehicleGear.DRIVE
                else -> null
            }
        }
        if (nextGear != gear) samples.clear() // Never label samples from a previous gear with a new one.
        gear = nextGear
        gearEventNs = if (nextGear != null) shift!!.timestampNs else 0L
        kmh = speed?.takeIf(::validStandard)?.value?.toDouble()?.takeIf { it in 0.0..250.0 }
        speedEventNs = if (kmh != null) speed!!.timestampNs else 0L
        speedAvailability = if (kmh != null) speed!!.availability else null
        percent = battery?.takeIf(::validVendor)?.value?.toDouble()?.takeIf { it in 0.0..100.0 }
        rangeKm = range?.takeIf(::validVendor)?.value?.toDouble()?.takeIf { it in 0.0..3000.0 && it == it.toInt().toDouble() }?.toInt()
        parkInputsAvailable = speed?.availability == 0 && shift?.availability == 0
        availability = "range=${range?.availability},speed=${speed?.availability},gear=${shift?.availability},battery=${battery?.availability}"
        readAtNs = nowNs
        // Old moving-speed cache entries must not be re-stamped as new measurements. Zero can be
        // on-change and stay cached at a red light, but only on a healthy, freshly read connection.
        val usableSpeed = kmh?.takeIf { (it == 0.0 && speed!!.availability == 0) || nowNs - speed!!.timestampNs <= MOVING_SPEED_AGE_NS }
        if (collectSpeed && gear != null && usableSpeed != null) {
            if (samples.size == 40) samples.removeAt(0)
            samples += VehicleSpeedSample(nowNs / 1_000_000, usableSpeed / 3.6)
        } else samples.clear()
    }

    @Synchronized fun drain(nowNs: Long): VehicleSpeedReading? {
        if (!healthy(nowNs) || gear == null || samples.isEmpty()) { samples.clear(); return null }
        return VehicleSpeedReading(gear!!, samples.toList()).also { samples.clear() }
    }

    @Synchronized fun parked(nowNs: Long): Boolean? {
        if (!healthy(nowNs) || gear == null || !parkInputsAvailable) return null
        if (gear != VehicleGear.PARK) return false
        if (gearEventNs < epochStartedAt) return null // Cached P from before bind/wake is not new park evidence.
        return kmh?.let { it == 0.0 }
    }

    @Synchronized fun battery(nowNs: Long): VehicleStatusSnapshot? = percent?.takeIf { healthy(nowNs) }?.let {
        VehicleStatusSnapshot(rangeKm = rangeKm ?: 0, rangeWarning = false, batteryPercent = it,
            currentChargeWh = null, maxChargeWh = null, maxRangeKm = 0,
            rangeAvailable = rangeKm != null, chargingAvailable = false,
            rangeWarningAvailable = false, maxRangeAvailable = false)
    }

    /**
     * Cached values for the Ultra vehicle-state declaration; null while the connection
     * is unhealthy. Speed and gear carry an event-age gate on top of the read-health
     * gate: a moving speed whose sensor event is stale, and a gear cached from before
     * this connection epoch, are reported as unknown rather than as current state.
     * Zero speed may be on-change and stay cached at a red light (same rule as the
     * speed samples), and gear is on-change too, so within the epoch its age alone
     * does not stale it while fresh reads keep confirming the connection.
     */
    @Synchronized fun snapshot(nowNs: Long): ZeekrVehicleSnapshot? {
        if (!healthy(nowNs)) return null
        val freshSpeed = kmh?.takeIf {
            (it == 0.0 && speedAvailability == 0) || nowNs - speedEventNs <= MOVING_SPEED_AGE_NS
        }
        val freshGear = gear?.takeIf { gearEventNs >= epochStartedAt }
        return ZeekrVehicleSnapshot(freshGear, freshSpeed, percent, rangeKm)
    }

    @Synchronized fun status(): String = "Zeekr CarSensor connected=$connected gear=${gear?.letter ?: "unknown"}" +
        " speedKmh=$kmh batteryPercent=$percent rangeKm=$rangeKm parkInputsAvailable=$parkInputsAvailable availability=[$availability] parkEventAfterConnect=${gearEventNs>=epochStartedAt}"

    private fun healthy(nowNs: Long) = connected && readAtNs >= 0 && nowNs >= readAtNs &&
        nowNs - readAtNs <= READ_HEALTH_NS
    private fun clear() { connected = false; readAtNs = -1; gear = null; kmh = null; percent = null; rangeKm = null; parkInputsAvailable = false; gearEventNs = 0; speedEventNs = 0; speedAvailability = null; samples.clear() }

    companion object {
        const val READ_HEALTH_NS = 1_500_000_000L
        const val MOVING_SPEED_AGE_NS = 3_000_000_000L
        // Units and enums are vehicle observations for this profile, not a general android.car contract.
        fun supported(model: String, display: String) =
            (model == "Zeekr DHU for arm64" &&
                display == "zeekr_dhu-userdebug 12 SQ3A.220705.003.A1 eng.buildf.20260902.185825 test-keys") ||
                display.contains("zeekr_dhu_sa8295", ignoreCase = true) ||
                display.contains("zeekr_dhu_sa8155", ignoreCase = true) ||
                model.contains("zeekr_dhu_sa8295", ignoreCase = true) ||
                model.contains("zeekr_dhu_sa8155", ignoreCase = true) ||
                (model.contains("msmnile_gvmq", ignoreCase = true) && display.contains("zeekr", ignoreCase = true)) ||
                (model.contains("sa8155", ignoreCase = true) && display.contains("zeekr", ignoreCase = true))

        fun supported(model: String, display: String, device: String) =
            supported(model, display) ||
                device.contains("zeekr_dhu_sa8295", ignoreCase = true) ||
                device.contains("zeekr_dhu_sa8155", ignoreCase = true) ||
                (model.contains("msmnile_gvmq", ignoreCase = true) && device.contains("zeekr", ignoreCase = true)) ||
                (model.contains("sa8155", ignoreCase = true) && device.contains("zeekr", ignoreCase = true))
    }
}
