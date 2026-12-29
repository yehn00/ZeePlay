package com.shilapi.xcertplay

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import java.lang.reflect.InvocationTargetException
import java.util.EnumSet

/**
 * CarPlay Ultra experiment, data wiring only: a read-only climate probe for the Zeekr.
 *
 * The Zeekr's climate interface is unknown. Nothing in ZeePlay (or the vehicleprobe app)
 * has ever read HVAC state on this car: the verified profile only reads CarSensor speed /
 * gear / battery / range, and the probe's property candidates never included HVAC. So this
 * layer does not assume climate is readable. It probes the standard Android Automotive
 * surface reflectively — `Car.getCarManager("property")` (CarPropertyManager) for property
 * discovery and reads, `Car.getCarManager("hvac")` (CarHvacManager) presence as a second
 * signal — and reports [ZeekrClimateProbeResult.Unavailable] cleanly when the service is
 * absent, the properties are not exposed, or permission is denied (HVAC access on AAOS is
 * gated by the signature/privileged `android.car.permission.CONTROL_CAR_CLIMATE`, declared
 * in the zeekr manifest; unless ZeePlay is platform-signed on the car it stays ungranted).
 *
 * Only fields that were actually read back with a sane value are declared, mirroring
 * Tarmac's CarPlayClimateLink rule (describe climate only where the car has reported it).
 * There are no sample values anywhere in this file.
 *
 * Writes are NOT implemented and must not be pretended: see [ZeekrClimateControl].
 */
internal enum class ZeekrClimateField {
    HVAC_ON,
    DRIVER_TEMPERATURE_SET_C,
    PASSENGER_TEMPERATURE_SET_C,
    FAN_LEVEL,
    AC_ON,
    AUTO_ON,
}

/** Latest real climate values; null means not read (unexposed, denied, or implausible). */
internal data class ZeekrClimateReading(
    val hvacOn: Boolean? = null,
    val driverTemperatureSetC: Double? = null,
    val passengerTemperatureSetC: Double? = null,
    /** Raw HVAC_FAN_SPEED as the car reports it; its scale is unknown until probed, so the
     *  integration line must rescale to CarPlay's 0..7 rather than passing this through. */
    val fanLevel: Int? = null,
    val acOn: Boolean? = null,
    val autoOn: Boolean? = null,
    /** elapsedRealtime millis when this reading was taken; stale readings must not be re-stamped. */
    val readAtMillis: Long = 0L,
) {
    fun given(): Set<ZeekrClimateField> = EnumSet.noneOf(ZeekrClimateField::class.java).apply {
        if (hvacOn != null) add(ZeekrClimateField.HVAC_ON)
        if (driverTemperatureSetC != null) add(ZeekrClimateField.DRIVER_TEMPERATURE_SET_C)
        if (passengerTemperatureSetC != null) add(ZeekrClimateField.PASSENGER_TEMPERATURE_SET_C)
        if (fanLevel != null) add(ZeekrClimateField.FAN_LEVEL)
        if (acOn != null) add(ZeekrClimateField.AC_ON)
        if (autoOn != null) add(ZeekrClimateField.AUTO_ON)
    }
}

internal sealed interface ZeekrClimateProbeResult {
    /** The car reported at least one climate field; [declared] is exactly what may be described. */
    data class Available(
        val reading: ZeekrClimateReading,
        val declared: Set<ZeekrClimateField>,
        val detail: String,
    ) : ZeekrClimateProbeResult

    /** No climate may be declared. [reason] is for logs/diagnostics, not for the driver. */
    data class Unavailable(val reason: String) : ZeekrClimateProbeResult
}

/**
 * Write side, interface only. No implementation exists: [ZeekrClimateProbe.control] is
 * always null today, so the integration line must refuse iPhone climate writes (and send
 * the car's value back), exactly as Tarmac does without a control.
 *
 * TODO(probe on a real car, in this order):
 *  1. Confirm the read probe returns Available and which fields/areas it declares; record
 *     the exposed HVAC property ids, area ids and value types from the probe detail log.
 *  2. Check whether CONTROL_CAR_CLIMATE is actually granted to ZeePlay on the car
 *     (platform signing); without it both reads and writes stay denied.
 *  3. Only then try a single write (e.g. fan level) via CarPropertyManager.setProperty or
 *     CarHvacManager.setIntProperty/setFloatProperty, with read-back verification, an
 *     allow-list and rate limiting like Tarmac's CarPlayClimateLink, and a stop-on-first-
 *     refusal latch. Never write a property the read probe did not first expose.
 */
internal interface ZeekrClimateControl {
    /** Applies one allow-listed change; returns null on success or a refusal reason. */
    fun apply(field: ZeekrClimateField, value: Any?): String?
}

/**
 * One-shot/refreshable read-only probe. All methods do vendor IPC and must be called off
 * the main thread. [probe] connects (bounded wait), discovers and reads; [refresh] re-reads
 * on the live connection, or probes again if it dropped. [latest] is the cached result of
 * the last successful read and never triggers IPC. [close] disconnects.
 */
internal class ZeekrClimateProbe(
    context: Context,
    private val clockMillis: () -> Long = SystemClock::elapsedRealtime,
) : AutoCloseable {
    private val appContext = context.applicationContext ?: context

    /** Always null until the write TODO above is probed on a real car. */
    val control: ZeekrClimateControl? = null

    @Volatile private var bound = false
    @Volatile private var lost = false
    @Volatile private var closed = false
    @Volatile private var cached: ZeekrClimateReading? = null
    @Volatile private var declared: Set<ZeekrClimateField> = emptySet()

    private var car: Any? = null
    private var propertyManager: Any? = null
    private var hvacManagerPresent = false
    /** property id -> area ids from its CarPropertyConfig (empty list means area 0). */
    private var exposed: Map<Int, List<Int>> = emptyMap()
    /** field -> property id, resolved reflectively; absent when the constant does not exist. */
    private var propertyIds: Map<ZeekrClimateField, Int> = emptyMap()

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) { if (!closed) bound = true }
        override fun onServiceDisconnected(name: ComponentName) { bound = false; lost = true }
        override fun onBindingDied(name: ComponentName) { bound = false; lost = true }
    }

    fun latest(): ZeekrClimateReading? = cached
    fun declaredFields(): Set<ZeekrClimateField> = declared

    @Synchronized
    fun probe(): ZeekrClimateProbeResult {
        if (closed) return ZeekrClimateProbeResult.Unavailable("probe closed")
        return try {
            ensureConnected()
            discover()
            read()
        } catch (error: Throwable) {
            // Permission denied, no car service, missing classes: all mean "declare nothing".
            val cause = unwrap(error)
            val reason = "${cause.javaClass.simpleName}: ${cause.message.orEmpty()}".take(200)
            Log.w(TAG, "Zeekr climate probe unavailable ($reason)")
            dropConnection()
            ZeekrClimateProbeResult.Unavailable(reason)
        }
    }

    /** Re-read on the live connection; falls back to a full probe when it dropped. */
    @Synchronized
    fun refresh(): ZeekrClimateProbeResult =
        if (car != null && bound && !lost) {
            try {
                read()
            } catch (error: Throwable) {
                val cause = unwrap(error)
                dropConnection()
                ZeekrClimateProbeResult.Unavailable(
                    "${cause.javaClass.simpleName}: ${cause.message.orEmpty()}".take(200),
                )
            }
        } else probe()

    @Synchronized
    override fun close() {
        closed = true
        dropConnection()
    }

    private fun ensureConnected() {
        if (car != null && bound && !lost) return
        dropConnection()
        lost = false
        val created = Class.forName("android.car.Car")
            .getMethod("createCar", Context::class.java, ServiceConnection::class.java)
            .invoke(null, appContext, connection)
            ?: error("android.car service missing")
        car = created
        invoke(created, "connect")
        val deadline = clockMillis() + CONNECT_TIMEOUT_MILLIS
        while (!bound && !lost && clockMillis() < deadline) Thread.sleep(50)
        check(bound && invoke(created, "isConnected") == true) { "Car service not connected" }
    }

    private fun discover() {
        val connectedCar = car ?: error("not connected")
        // Secondary signal only; reads go through the property manager so discovery
        // (getPropertyList, which the platform permission-filters) decides exposure.
        hvacManagerPresent = runCatching { invoke(connectedCar, "getCarManager", "hvac") != null }
            .getOrDefault(false)
        val manager = invoke(connectedCar, "getCarManager", "property")
            ?: error("CarPropertyManager missing")
        propertyManager = manager
        propertyIds = resolvePropertyIds()
        check(propertyIds.isNotEmpty()) { "no HVAC property constants on this platform" }
        val configs = invoke(manager, "getPropertyList") as? List<*> ?: error("getPropertyList gave no list")
        val wanted = propertyIds.values.toSet()
        exposed = configs.mapNotNull { config ->
            config ?: return@mapNotNull null
            val id = runCatching { invoke(config, "getPropertyId") as Int }.getOrNull()
                ?: return@mapNotNull null
            if (id !in wanted) return@mapNotNull null
            val areas = runCatching {
                (invoke(config, "getAreaIds") as? IntArray)?.toList().orEmpty()
            }.getOrDefault(emptyList())
            id to areas
        }.toMap()
        check(exposed.isNotEmpty()) {
            "no HVAC properties exposed (unsupported or permission-filtered); hvacManager=$hvacManagerPresent"
        }
    }

    private fun read(): ZeekrClimateProbeResult {
        val manager = propertyManager ?: error("not discovered")
        fun raw(field: ZeekrClimateField, areaIndex: Int = 0): Any? {
            val id = propertyIds[field] ?: return null
            val areas = exposed[id] ?: return null
            val area = areas.getOrElse(areaIndex) { return null }
            val value = runCatching { invoke(manager, "getProperty", id, area) }.getOrNull() ?: return null
            // CarPropertyValue status 0 = AVAILABLE; anything else is not a reading.
            if (runCatching { invoke(value, "getStatus") as Int }.getOrNull() != 0) return null
            return runCatching { invoke(value, "getValue") }.getOrNull()
        }
        // Area ordering is unverified on the Zeekr: first exposed area is taken as the
        // driver side and the second (when present) as passenger. Confirm on a real car
        // before trusting the labels; the values themselves are the car's either way.
        val reading = ZeekrClimateReading(
            hvacOn = booleanValue(raw(ZeekrClimateField.HVAC_ON)),
            driverTemperatureSetC = temperatureValue(raw(ZeekrClimateField.DRIVER_TEMPERATURE_SET_C, 0)),
            passengerTemperatureSetC = temperatureValue(raw(ZeekrClimateField.DRIVER_TEMPERATURE_SET_C, 1)),
            fanLevel = fanValue(raw(ZeekrClimateField.FAN_LEVEL)),
            acOn = booleanValue(raw(ZeekrClimateField.AC_ON)),
            autoOn = booleanValue(raw(ZeekrClimateField.AUTO_ON)),
            readAtMillis = clockMillis(),
        )
        val given = reading.given()
        if (given.isEmpty()) {
            return ZeekrClimateProbeResult.Unavailable(
                "HVAC properties exposed ${exposed.keys} but none read back a sane value; " +
                    "hvacManager=$hvacManagerPresent",
            )
        }
        cached = reading
        declared = given
        val detail = "exposed=${exposed} hvacManager=$hvacManagerPresent declared=$given reading=$reading"
        Log.i(TAG, "Zeekr climate probe: $detail")
        return ZeekrClimateProbeResult.Available(reading, given, detail)
    }

    private fun dropConnection() {
        val current = car
        car = null
        propertyManager = null
        exposed = emptyMap()
        bound = false
        if (current != null) runCatching { invoke(current, "disconnect") }
    }

    private fun unwrap(error: Throwable): Throwable {
        var cause = error
        while (cause is InvocationTargetException && cause.targetException != null) {
            cause = cause.targetException
        }
        return cause
    }

    private fun invoke(target: Any, name: String, vararg args: Any): Any? {
        val method = target.javaClass.methods.firstOrNull { candidate ->
            candidate.name == name && candidate.parameterTypes.size == args.size &&
                candidate.parameterTypes.zip(args).all { (type, arg) ->
                    type.isInstance(arg) || type == Int::class.javaPrimitiveType && arg is Int
                }
        } ?: throw NoSuchMethodException("${target.javaClass.name}.$name/${args.size}")
        return method.invoke(target, *args)
    }

    companion object {
        private const val TAG = "DiPlay-ZeekrClimate"
        private const val CONNECT_TIMEOUT_MILLIS = 5_000L

        /**
         * HVAC property ids resolved by constant name at runtime (CarHvacManager first,
         * then VehiclePropertyIds) so a platform without them, or with vendor-renumbered
         * ids, degrades to "unavailable" instead of reading the wrong property.
         * DRIVER/PASSENGER temperature share one property, split by area id.
         */
        internal fun resolvePropertyIds(
            lookup: (String) -> Int? = ::reflectiveConstant,
        ): Map<ZeekrClimateField, Int> = buildMap {
            lookup("HVAC_POWER_ON")?.let { put(ZeekrClimateField.HVAC_ON, it) }
            lookup("HVAC_TEMPERATURE_SET")?.let { put(ZeekrClimateField.DRIVER_TEMPERATURE_SET_C, it) }
            lookup("HVAC_FAN_SPEED")?.let { put(ZeekrClimateField.FAN_LEVEL, it) }
            lookup("HVAC_AC_ON")?.let { put(ZeekrClimateField.AC_ON, it) }
            lookup("HVAC_AUTO_ON")?.let { put(ZeekrClimateField.AUTO_ON, it) }
        }

        private fun reflectiveConstant(name: String): Int? {
            for (className in listOf(
                "android.car.hardware.hvac.CarHvacManager",
                "android.car.VehiclePropertyIds",
            )) {
                val value = runCatching {
                    Class.forName(className).getField(name).getInt(null)
                }.getOrNull()
                if (value != null) return value
            }
            return null
        }

        // Sane-value gates: sentinel/implausible raw values drop the field, never clamp
        // into a plausible-looking lie. Ranges are generous on purpose (probe stage).
        internal fun temperatureValue(raw: Any?): Double? =
            (raw as? Number)?.toDouble()?.takeIf { it.isFinite() && it in 10.0..40.0 }

        internal fun fanValue(raw: Any?): Int? =
            (raw as? Number)?.toDouble()
                ?.takeIf { it.isFinite() && it == it.toInt().toDouble() && it in 0.0..10.0 }
                ?.toInt()

        internal fun booleanValue(raw: Any?): Boolean? = when (raw) {
            is Boolean -> raw
            is Number -> when (raw.toInt()) {
                0 -> false
                1 -> true
                else -> null
            }
            else -> null
        }
    }
}
