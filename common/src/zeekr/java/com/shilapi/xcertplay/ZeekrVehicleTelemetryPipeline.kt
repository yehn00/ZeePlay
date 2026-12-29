package com.shilapi.xcertplay

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.DeadObjectException
import android.os.Handler
import android.os.IBinder
import android.os.Parcel
import android.os.SystemClock
import android.util.Log
import com.shilapi.xcertplay.hud.zeekr.EcarxReflect
import com.shilapi.xcertplay.transport.VehicleGear
import java.io.ByteArrayOutputStream
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Unified read-only telemetry sample produced by one of the four Zeekr channels:
 * `"binder"`, `"ecarx"`, `"sensor"`, or `"aaos"`.
 *
 * Availability fields carry `null` when a channel does not report availability metadata
 * (Binder / AdaptAPI / AAOS), so fallback readings never authorize parked-video safety.
 */
internal data class VehicleTelemetrySample(
    val channel: String,
    val timestampNs: Long,
    val speedKmh: Double? = null,
    val gear: VehicleGear? = null,
    val batteryPercent: Double? = null,
    val rangeKm: Int? = null,
    val odometerKm: Double? = null,
    val outsideTemperatureC: Double? = null,
    val cabinTemperatureC: Double? = null,
    val tyrePressureKpa: List<Int?> = emptyList(),
    val tyreTemperatureC: List<Int?> = emptyList(),
    val charging: Boolean? = null,
    val batteryEnergyKwh: Double? = null,
) {
    fun hasAnyValue(): Boolean =
        speedKmh != null || gear != null || batteryPercent != null || rangeKm != null ||
            odometerKm != null || outsideTemperatureC != null || cabinTemperatureC != null ||
            tyrePressureKpa.any { it != null } || tyreTemperatureC.any { it != null } ||
            charging != null || batteryEnergyKwh != null

    fun toSnapshot(): ZeekrVehicleSnapshot? =
        if (speedKmh != null || gear != null || batteryPercent != null || rangeKm != null) {
            ZeekrVehicleSnapshot(
                gear = gear,
                speedKmh = speedKmh,
                batteryPercent = batteryPercent,
                rangeKm = rangeKm,
            )
        } else {
            null
        }

    fun toExtendedReading(): ZeekrExtendedVehicleReader.ExtendedReading? =
        if (odometerKm != null || charging != null || batteryEnergyKwh != null ||
            tyrePressureKpa.any { it != null } || tyreTemperatureC.any { it != null } ||
            outsideTemperatureC != null || cabinTemperatureC != null
        ) {
            ZeekrExtendedVehicleReader.ExtendedReading(
                odometerKm = odometerKm,
                charging = charging,
                batteryEnergyKwh = batteryEnergyKwh,
                tyrePressureKpa = tyrePressureKpa,
                tyreTemperatureC = tyreTemperatureC,
                outsideTemperatureC = outsideTemperatureC,
                cabinTemperatureC = cabinTemperatureC,
            )
        } else {
            null
        }
}

/** One read-only telemetry transport inside [ZeekrVehicleTelemetryPipeline]. */
internal interface TelemetryChannel {
    val name: String
    /** Native Zeekr/ECARX channels suppress the AAOS fallback whenever any native channel is ready. */
    val isNative: Boolean
    fun start(): Boolean
    fun isReady(): Boolean
    fun poll(nowNs: Long): VehicleTelemetrySample?
    fun stop()
}

/**
 * Minimal zero-dependency protobuf wire codec for `IZeekrSupportService` sensor requests/replies.
 * - Request: field 1 varint (sensor ID)
 * - `getSensorLatestValue` reply: field 1 fixed32 little-endian float
 * - `getSensorEvent` reply: field 1 varint
 */
internal object WireFrameCodec {
    fun encodeIntField1(value: Int): ByteArray = encodeVarintField(1, value.toLong())

    fun encodeVarintField(fieldNumber: Int, value: Long): ByteArray = ByteArrayOutputStream().apply {
        writeVarint(this, (fieldNumber.toLong() shl 3) or 0L)
        writeVarint(this, value)
    }.toByteArray()

    fun encodeFloatField1(value: Float): ByteArray = ByteArrayOutputStream().apply {
        writeVarint(this, (1L shl 3) or 5L)
        write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putFloat(value).array())
    }.toByteArray()

    fun decodeFloatField1(bytes: ByteArray): Float? = readFieldFloat(bytes, 1)

    fun decodeVarintField1(bytes: ByteArray): Long? = readFieldVarint(bytes, 1)

    fun decodeIntField1(bytes: ByteArray): Int? = readFieldVarint(bytes, 1)?.toInt()

    private fun readFieldFloat(bytes: ByteArray, targetField: Int): Float? {
        var pos = 0
        while (pos < bytes.size) {
            val (tag, next) = readVarint(bytes, pos) ?: return null
            pos = next
            val fieldNo = (tag ushr 3).toInt()
            when ((tag and 7L).toInt()) {
                0 -> pos = readVarint(bytes, pos)?.second ?: return null
                1 -> {
                    if (pos > bytes.size - 8) return null
                    pos += 8
                }
                2 -> {
                    val (len, p2) = readVarint(bytes, pos) ?: return null
                    if (len < 0L || len > (bytes.size - p2).toLong()) return null
                    pos = p2 + len.toInt()
                }
                5 -> {
                    if (pos > bytes.size - 4) return null
                    if (fieldNo == targetField) {
                        return ByteBuffer.wrap(bytes, pos, 4).order(ByteOrder.LITTLE_ENDIAN).float
                    }
                    pos += 4
                }
                else -> return null
            }
        }
        return null
    }

    private fun readFieldVarint(bytes: ByteArray, targetField: Int): Long? {
        var pos = 0
        while (pos < bytes.size) {
            val (tag, next) = readVarint(bytes, pos) ?: return null
            pos = next
            val fieldNo = (tag ushr 3).toInt()
            when ((tag and 7L).toInt()) {
                0 -> {
                    val (v, p2) = readVarint(bytes, pos) ?: return null
                    if (fieldNo == targetField) return v
                    pos = p2
                }
                1 -> {
                    if (pos > bytes.size - 8) return null
                    pos += 8
                }
                2 -> {
                    val (len, p2) = readVarint(bytes, pos) ?: return null
                    if (len < 0L || len > (bytes.size - p2).toLong()) return null
                    pos = p2 + len.toInt()
                }
                5 -> {
                    if (pos > bytes.size - 4) return null
                    pos += 4
                }
                else -> return null
            }
        }
        return null
    }

    private fun writeVarint(out: ByteArrayOutputStream, value: Long) {
        var rem = value
        while ((rem and -128L) != 0L) {
            out.write(((rem and 127L) or 128L).toInt())
            rem = rem ushr 7
        }
        out.write(rem.toInt())
    }

    private fun readVarint(data: ByteArray, start: Int): Pair<Long, Int>? {
        var pos = start
        var result = 0L
        for (i in 0..9) {
            if (pos >= data.size) return null
            val b = data[pos++].toInt() and 0xFF
            result = result or ((b and 0x7F).toLong() shl (i * 7))
            if ((b and 0x80) == 0) return result to pos
        }
        return null
    }
}

/** Result of 3-tier reflective `android.car.Car.createCar(...)` lookup. */
internal data class CreatedCar(val car: Any, val needsConnect: Boolean)

/**
 * 3-tier `android.car.Car` creation:
 * 1. `createCar(Context, Handler, long, CarServiceLifecycleListener)` with `null, 1500L`
 * 2. `createCar(Context)`
 * 3. `createCar(Context, ServiceConnection)`
 */
internal fun createCarThreeTier(
    context: Context,
    connection: ServiceConnection,
    onLifecycleChanged: (car: Any, ready: Boolean) -> Unit,
): CreatedCar? {
    val carCls = Class.forName("android.car.Car")
    try {
        val listenerCls = Class.forName("android.car.Car\$CarServiceLifecycleListener")
        val create4 = carCls.getMethod(
            "createCar",
            Context::class.java,
            Handler::class.java,
            Long::class.javaPrimitiveType,
            listenerCls,
        )
        val proxy = Proxy.newProxyInstance(listenerCls.classLoader, arrayOf(listenerCls)) { self, method, args ->
            when (method.name) {
                "hashCode" -> System.identityHashCode(self)
                "equals" -> self === args?.firstOrNull()
                "toString" -> "ZeekrCarLifecycleListener"
                "onLifecycleChanged" -> {
                    val carObj = args?.getOrNull(0)
                    val ready = args?.getOrNull(1) as? Boolean ?: false
                    if (carObj != null) onLifecycleChanged(carObj, ready)
                    null
                }
                else -> null
            }
        }
        val car = create4.invoke(null, context, null, CAR_WAIT_TIMEOUT_MS, proxy)
        if (car != null) return CreatedCar(car, needsConnect = false)
    } catch (_: Throwable) {
        // Fall through to 1-arg / 2-arg createCar.
    }
    try {
        val car = carCls.getMethod("createCar", Context::class.java).invoke(null, context)
        if (car != null) return CreatedCar(car, needsConnect = false)
    } catch (_: Throwable) {
        // Fall through to legacy 2-arg createCar.
    }
    val car = carCls.getMethod("createCar", Context::class.java, ServiceConnection::class.java)
        .invoke(null, context, connection) ?: return null
    return CreatedCar(car, needsConnect = true)
}

internal fun isCarConnected(car: Any): Boolean = try {
    car.javaClass.getMethod("isConnected").invoke(car) == true
} catch (_: Throwable) {
    false
}

internal fun connectCarIfNeeded(created: CreatedCar): Boolean {
    if (isCarConnected(created.car)) return true
    if (created.needsConnect) {
        try {
            created.car.javaClass.getMethod("connect").invoke(created.car)
        } catch (_: NoSuchMethodException) {
            // Firmware without explicit connect().
        }
    }
    return isCarConnected(created.car)
}

internal fun registerSensorListeners(
    manager: Any,
    supportedIds: Set<Int>,
    candidateIds: Collection<Int>,
    rate: Int = SENSOR_RATE_NORMAL,
): Pair<Any?, Set<Int>> {
    val listenerType = try {
        Class.forName("android.car.hardware.CarSensorManager\$OnSensorChangedListener")
    } catch (_: Throwable) {
        return null to emptySet()
    }
    val observer = Proxy.newProxyInstance(listenerType.classLoader, arrayOf(listenerType)) { proxy, method, args ->
        when (method.name) {
            "hashCode" -> System.identityHashCode(proxy)
            "equals" -> proxy === args?.firstOrNull()
            "toString" -> "ZeekrReadOnlyVehicleObserver"
            else -> null
        }
    }
    val register = manager.javaClass.methods.firstOrNull { m ->
        m.name == "registerListener" && m.parameterTypes.size == 3 &&
            m.parameterTypes[0].isInstance(observer) &&
            m.parameterTypes[1] == Int::class.javaPrimitiveType &&
            m.parameterTypes[2] == Int::class.javaPrimitiveType
    } ?: return null to emptySet()
    val registered = LinkedHashSet<Int>()
    for (id in candidateIds) {
        if (id !in supportedIds) continue
        val accepted = runCatching { register.invoke(manager, observer, id, rate) == true }.getOrDefault(false)
        if (accepted) registered += id
    }
    return observer to registered
}

/**
 * Prefers two-arg `unregisterListener(listener, sensorId)` per registered sensor ID and falls
 * back to one-arg `unregisterListener(listener)` only when the two-arg overload is absent.
 * Returns `true` when the two-arg overload was selected.
 */
internal fun unregisterSensorListener(
    manager: Any,
    listener: Any,
    registeredIds: Collection<Int>,
): Boolean {
    val twoArg = manager.javaClass.methods.firstOrNull { m ->
        m.name == "unregisterListener" && m.parameterTypes.size == 2 &&
            m.parameterTypes[0].isInstance(listener) &&
            m.parameterTypes[1] == Int::class.javaPrimitiveType
    }
    if (twoArg != null) {
        for (id in registeredIds) {
            runCatching { twoArg.invoke(manager, listener, id) }
        }
        return true
    }
    val oneArg = manager.javaClass.methods.firstOrNull { m ->
        m.name == "unregisterListener" && m.parameterTypes.size == 1 &&
            m.parameterTypes[0].isInstance(listener)
    }
    if (oneArg != null) {
        runCatching { oneArg.invoke(manager, listener) }
    }
    return false
}

internal fun mapZeekrGear(raw: Int): VehicleGear? = when (raw) {
    0 -> VehicleGear.PARK
    1 -> VehicleGear.REVERSE
    2 -> VehicleGear.NEUTRAL
    3 -> VehicleGear.DRIVE
    else -> null
}

internal fun mapEcarxGear(event: Int): VehicleGear? = when (event) {
    ECARX_GEAR_PARK -> VehicleGear.PARK
    ECARX_GEAR_REVERSE -> VehicleGear.REVERSE
    ECARX_GEAR_NEUTRAL -> VehicleGear.NEUTRAL
    ECARX_GEAR_DRIVE, in ECARX_GEAR_FORWARD_RANGE -> VehicleGear.DRIVE
    else -> null
}

internal fun mapAaosGear(raw: Int): VehicleGear? = when (raw) {
    AAOS_GEAR_PARK -> VehicleGear.PARK
    AAOS_GEAR_REVERSE -> VehicleGear.REVERSE
    AAOS_GEAR_NEUTRAL -> VehicleGear.NEUTRAL
    AAOS_GEAR_DRIVE -> VehicleGear.DRIVE
    else -> null
}

private const val CAR_WAIT_TIMEOUT_MS = 1_500L
internal const val SENSOR_RATE_NORMAL = 3

private const val VENDOR_SENSOR_MASK = 0xFF000000.toInt()
private const val VENDOR_SENSOR_PREFIX = 0x60000000

// Verified ECARX ISensor IDs & enums (matching ZeekrSensors / EcarxWheelSpeed).
internal const val ECARX_SENSOR_SPEED = 0x100100       // 1048832
internal const val ECARX_SENSOR_RANGE = 0x101900       // 1054976
internal const val ECARX_SENSOR_BATTERY = 0x404000     // 4210688
internal const val ECARX_SENSOR_GEAR = 0x200200        // 2097664
internal const val ECARX_SENSOR_BATTERY_STATE = 0x201500 // 2102528
internal const val ECARX_GEAR_NEUTRAL = 2097680
internal const val ECARX_GEAR_DRIVE = 2097696
internal const val ECARX_GEAR_PARK = 2097712
internal const val ECARX_GEAR_REVERSE = 2097728
private val ECARX_GEAR_FORWARD_RANGE = 2097665..2097674
private val ECARX_CHARGING_STATES = setOf(2102530, 2102545, 2102546, 2102554, 2102552, 2102553)

// Standard AAOS VehiclePropertyIds used only as fallback when no native channel is ready.
internal const val AAOS_PROP_SPEED = 0x11600207
internal const val AAOS_PROP_ODOMETER = 0x11600204
internal const val AAOS_PROP_GEAR = 0x11400400
internal const val AAOS_PROP_RANGE_REMAINING = 0x11600308
internal const val AAOS_PROP_EV_BATTERY_LEVEL = 0x11600309
internal const val AAOS_PROP_EV_BATTERY_CAPACITY = 0x11600106
internal const val AAOS_PROP_OUTSIDE_TEMP = 0x11600703
internal const val AAOS_PROP_TIRE_PRESSURE = 0x17600309
private const val AAOS_GEAR_NEUTRAL = 1
private const val AAOS_GEAR_REVERSE = 2
private const val AAOS_GEAR_PARK = 4
private const val AAOS_GEAR_DRIVE = 8
private val AAOS_WHEEL_AREAS = listOf(1, 2, 4, 8) // FL, FR, RL, RR

private const val MAX_SPEED_KMH = 250.0
private const val MAX_RANGE_KM = 3_000.0
private const val MAX_BATTERY_PERCENT = 100.0

/**
 * Channel 1 (highest priority): direct zero-dependency Binder client for
 * `com.zeekr.carservice / com.zeekr.sdk.service.ZeekrVehicleService`.
 */
internal class ZeekrVehicleBinderChannel(
    context: Context,
    private val clockNs: () -> Long = SystemClock::elapsedRealtimeNanos,
) : TelemetryChannel {
    override val name: String = CHANNEL_BINDER
    override val isNative: Boolean = true

    private val appContext = context.applicationContext ?: context
    @Volatile private var remoteBinder: IBinder? = null
    @Volatile private var bound = false
    @Volatile private var nextBindAllowedNs = 0L

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            remoteBinder = service
            if (service != null) nextBindAllowedNs = 0L
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            handleRemoteLoss()
        }

        override fun onBindingDied(name: ComponentName?) {
            handleRemoteLoss()
        }
    }

    override fun start(): Boolean {
        if (bound) return true
        val now = clockNs()
        if (nextBindAllowedNs > 0L && now < nextBindAllowedNs) return false
        return try {
            val intent = Intent().setComponent(ComponentName(PKG_CAR_SERVICE, CLS_VEHICLE_SERVICE))
            val ok = appContext.bindService(intent, connection, Context.BIND_AUTO_CREATE)
            if (!ok) {
                unbindQuietly()
                bound = false
                nextBindAllowedNs = now + REBIND_COOLDOWN_NS
                Log.w(TAG, "bindService(ZeekrVehicleService) returned false")
            } else {
                bound = true
            }
            ok
        } catch (tr: Throwable) {
            unbindQuietly()
            bound = false
            nextBindAllowedNs = now + REBIND_COOLDOWN_NS
            Log.w(TAG, "bindService(ZeekrVehicleService) failed (${tr.javaClass.simpleName})")
            false
        }
    }

    override fun isReady(): Boolean = remoteBinder?.isBinderAlive == true

    override fun poll(nowNs: Long): VehicleTelemetrySample? {
        if (!isReady()) return null
        val speedKmh = readSensorLatestValue(ECARX_SENSOR_SPEED)
            ?.toDouble()?.takeIf { it.isFinite() && it in 0.0..MAX_SPEED_KMH }
        val batteryPercent = readSensorLatestValue(ECARX_SENSOR_BATTERY)
            ?.toDouble()?.takeIf { it.isFinite() && it in 0.0..MAX_BATTERY_PERCENT }
        val rangeKm = readSensorLatestValue(ECARX_SENSOR_RANGE)
            ?.toDouble()?.takeIf { it.isFinite() && it in 0.0..MAX_RANGE_KM }?.toInt()
        val gear = readSensorEvent(ECARX_SENSOR_GEAR)?.let(::mapEcarxGear)
        val charging = readSensorEvent(ECARX_SENSOR_BATTERY_STATE)?.let { it in ECARX_CHARGING_STATES }
        val sample = VehicleTelemetrySample(
            channel = name,
            timestampNs = nowNs,
            speedKmh = speedKmh,
            gear = gear,
            batteryPercent = batteryPercent,
            rangeKm = rangeKm,
            charging = charging,
        )
        return sample.takeIf { it.hasAnyValue() }
    }

    override fun stop() {
        remoteBinder = null
        nextBindAllowedNs = 0L
        if (bound) {
            bound = false
            unbindQuietly()
        }
    }

    private fun readSensorLatestValue(sensorId: Int): Float? {
        val bytes = callSupport("getSensorLatestValue", WireFrameCodec.encodeIntField1(sensorId)) ?: return null
        return WireFrameCodec.decodeFloatField1(bytes)?.takeIf { it.isFinite() }
    }

    private fun readSensorEvent(sensorId: Int): Int? {
        val bytes = callSupport("getSensorEvent", WireFrameCodec.encodeIntField1(sensorId)) ?: return null
        return WireFrameCodec.decodeIntField1(bytes)
    }

    private fun callSupport(method: String, param: ByteArray): ByteArray? {
        val binder = remoteBinder ?: return null
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(DESC_SUPPORT_SERVICE)
            data.writeInt(1)
            data.writeString(SERVICE_NAME)
            data.writeString(MODULE_NAME) // mMoudleName (upstream Zeekr spelling)
            data.writeString(method)
            data.writeByteArray(param)
            data.writeByteArray(null)
            if (!binder.transact(TX_CALL, data, reply, 0)) return null
            reply.readException()
            if (reply.readInt() == 0) return null
            val outerCode = reply.readInt()
            reply.readString()
            if (reply.readInt() == 0) return null
            val innerCode = reply.readInt()
            reply.readString()
            val payload = reply.createByteArray()
            if (outerCode == CODE_OK && innerCode == CODE_OK) payload else null
        } catch (_: DeadObjectException) {
            handleRemoteLoss()
            null
        } catch (_: Throwable) {
            null
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun handleRemoteLoss() {
        remoteBinder = null
        bound = false
        nextBindAllowedNs = clockNs() + REBIND_COOLDOWN_NS
        unbindQuietly()
    }

    private fun unbindQuietly() {
        try {
            appContext.unbindService(connection)
        } catch (_: Throwable) {
            // Safe when Android never registered the ServiceConnection.
        }
    }

    companion object {
        private const val TAG = "DiPlay-ZeekrBinder"
        internal const val PKG_CAR_SERVICE = "com.zeekr.carservice"
        internal const val CLS_VEHICLE_SERVICE = "com.zeekr.sdk.service.ZeekrVehicleService"
        internal const val DESC_SUPPORT_SERVICE = "com.zeekr.sdk.base.internal.IZeekrSupportService"
        internal const val SERVICE_NAME = "vehicle"
        internal const val MODULE_NAME = "sensor"
        internal const val TX_CALL = 1
        internal const val CODE_OK = 200
        internal const val REBIND_COOLDOWN_NS = 3_000_000_000L
    }
}

/**
 * Channel 2: reflective ECARX AdaptAPI `Car.create(ctx).getSensorManager()` reader for 8155 head units.
 */
internal class EcarxAdaptApiChannel(context: Context) : TelemetryChannel {
    override val name: String = CHANNEL_ECARX
    override val isNative: Boolean = true

    private val appContext = context.applicationContext ?: context
    @Volatile private var carObj: Any? = null
    @Volatile private var sensorMgr: Any? = null

    override fun start(): Boolean {
        if (sensorMgr != null) return true
        return try {
            val car = carObj ?: createEcarxCar() ?: return false
            carObj = car
            val sensor = EcarxReflect.invokeZeroArg(car, listOf("getSensorManager", "SensorManager", "Sensor"))
                ?: return false
            sensorMgr = sensor
            true
        } catch (_: Throwable) {
            false
        }
    }

    override fun isReady(): Boolean = sensorMgr != null

    override fun poll(nowNs: Long): VehicleTelemetrySample? {
        val sensor = sensorMgr ?: return null
        val speedKmh = readLatest(sensor, ECARX_SENSOR_SPEED)
            ?.takeIf { it.isFinite() && it in 0.0..MAX_SPEED_KMH }
        val batteryPercent = readLatest(sensor, ECARX_SENSOR_BATTERY)
            ?.takeIf { it.isFinite() && it in 0.0..MAX_BATTERY_PERCENT }
        val rangeKm = readLatest(sensor, ECARX_SENSOR_RANGE)
            ?.takeIf { it.isFinite() && it in 0.0..MAX_RANGE_KM }?.toInt()
        val gear = readEvent(sensor, ECARX_SENSOR_GEAR)?.let(::mapEcarxGear)
        val charging = readEvent(sensor, ECARX_SENSOR_BATTERY_STATE)?.let { it in ECARX_CHARGING_STATES }
        val sample = VehicleTelemetrySample(
            channel = name,
            timestampNs = nowNs,
            speedKmh = speedKmh,
            gear = gear,
            batteryPercent = batteryPercent,
            rangeKm = rangeKm,
            charging = charging,
        )
        return sample.takeIf { it.hasAnyValue() }
    }

    override fun stop() {
        val car = carObj
        carObj = null
        sensorMgr = null
        if (car != null) {
            runCatching { EcarxReflect.invokeZeroArg(car, listOf("disconnect", "release", "close")) }
        }
    }

    private fun createEcarxCar(): Any? {
        val cls = runCatching { Class.forName(EcarxReflect.CAR) }.getOrNull() ?: return null
        runCatching {
            cls.getMethod("create", Context::class.java).invoke(null, appContext)
        }.getOrNull()?.let { return it }
        return EcarxReflect.createInstance(cls, appContext)
    }

    private fun isSupported(sensor: Any, sensorId: Int): Boolean {
        val status = runCatching {
            sensor.javaClass.getMethod("isSensorSupported", Int::class.javaPrimitiveType)
                .invoke(sensor, sensorId)
        }.getOrNull() ?: return false
        return when (status) {
            is Boolean -> status
            else -> {
                val text = status.toString().lowercase()
                text != "notavailable" && text != "error" && text != "unsupported"
            }
        }
    }

    private fun readLatest(sensor: Any, sensorId: Int): Double? {
        if (!isSupported(sensor, sensorId)) return null
        val value = runCatching {
            sensor.javaClass.getMethod("getSensorLatestValue", Int::class.javaPrimitiveType)
                .invoke(sensor, sensorId)
        }.getOrNull() as? Number ?: return null
        return value.toDouble().takeIf { it.isFinite() }
    }

    private fun readEvent(sensor: Any, sensorId: Int): Int? {
        if (!isSupported(sensor, sensorId)) return null
        val value = runCatching {
            sensor.javaClass.getMethod("getSensorEvent", Int::class.javaPrimitiveType)
                .invoke(sensor, sensorId)
        }.getOrNull() as? Number ?: return null
        return value.toInt()
    }
}

/**
 * Channel 3: `android.car.Car.getCarManager("sensor")`, active ONLY when `getSupportedSensors()`
 * contains at least one Zeekr vendor sensor ID (`0x6000xxxx`).
 */
internal class CarSensorSignalChannel(context: Context) : TelemetryChannel {
    override val name: String = CHANNEL_SENSOR
    override val isNative: Boolean = true

    private val appContext = context.applicationContext ?: context
    private val lock = Any()
    @Volatile private var started = false
    @Volatile private var generation = 0L
    @Volatile private var serviceConnected = false
    @Volatile private var carObj: Any? = null
    @Volatile private var sensorMgr: Any? = null
    @Volatile private var sensorListener: Any? = null
    @Volatile private var supportedSensors: Set<Int> = emptySet()
    @Volatile private var registeredIds: Set<Int> = emptySet()
    @Volatile private var managerInitialized = false
    @Volatile private var hasVendorSensors = false

    private fun makeConnection(activeGen: Long) = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (!started || generation != activeGen) return
            serviceConnected = true
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            if (generation != activeGen) return
            serviceConnected = false
            clearManager()
        }

        override fun onBindingDied(name: ComponentName?) {
            if (generation != activeGen) return
            serviceConnected = false
            clearManager()
        }
    }

    override fun start(): Boolean = synchronized(lock) {
        if (started && carObj != null) return true
        val activeGen = ++generation
        started = true
        serviceConnected = false
        clearManager()
        return try {
            val created = createCarThreeTier(appContext, makeConnection(activeGen)) { _, ready ->
                if (generation != activeGen) return@createCarThreeTier
                serviceConnected = ready
                if (!ready) clearManager()
            } ?: run {
                started = false
                return false
            }
            carObj = created.car
            serviceConnected = connectCarIfNeeded(created)
            true
        } catch (_: Throwable) {
            carObj = null
            started = false
            serviceConnected = false
            false
        }
    }

    override fun isReady(): Boolean {
        val car = carObj ?: return false
        if (!started) return false
        if (managerInitialized) return hasVendorSensors && sensorMgr != null
        if (!serviceConnected && !isCarConnected(car)) return false
        return initManager(car, generation)
    }

    override fun poll(nowNs: Long): VehicleTelemetrySample? {
        if (!isReady()) return null
        val speedKmh = readFloat(SENSOR_SPEED)?.takeIf { it in 0.0..MAX_SPEED_KMH }
        val gear = readInt(SENSOR_GEAR)?.let(::mapZeekrGear)
        val odometerKm = ZeekrExtendedVehicleReader.sanitizeOdometerKm(readInt(SENSOR_ODOMETER)?.toDouble())
        val batteryPercent = readFloat(SENSOR_BATTERY)?.takeIf { it in 0.0..MAX_BATTERY_PERCENT }
        val rangeKm = readInt(SENSOR_RANGE)?.toDouble()?.takeIf { it in 0.0..MAX_RANGE_KM }?.toInt()
        val outsideTempC = ZeekrExtendedVehicleReader.sanitizeOutsideTemperatureC(readFloat(SENSOR_AMBIENT_TEMP))
        val cabinTempC = ZeekrExtendedVehicleReader.sanitizeOutsideTemperatureC(readFloat(SENSOR_CABIN_TEMP))
        val tyrePressureKpa = ZeekrExtendedVehicleReader.sanitizeTyrePressuresKpa(
            listOf(
                readFloat(ZeekrExtendedVehicleReader.SENSOR_TYRE_PRESSURE_FL),
                readFloat(ZeekrExtendedVehicleReader.SENSOR_TYRE_PRESSURE_FR),
                readFloat(ZeekrExtendedVehicleReader.SENSOR_TYRE_PRESSURE_RL),
                readFloat(ZeekrExtendedVehicleReader.SENSOR_TYRE_PRESSURE_RR),
            ),
        )
        val tyreTempC = ZeekrExtendedVehicleReader.sanitizeTyreTemperaturesC(
            listOf(
                readInt(ZeekrExtendedVehicleReader.SENSOR_TYRE_TEMP_FL),
                readInt(ZeekrExtendedVehicleReader.SENSOR_TYRE_TEMP_FR),
                readInt(ZeekrExtendedVehicleReader.SENSOR_TYRE_TEMP_RL),
                readInt(ZeekrExtendedVehicleReader.SENSOR_TYRE_TEMP_RR),
            ),
        )
        val sample = VehicleTelemetrySample(
            channel = name,
            timestampNs = nowNs,
            speedKmh = speedKmh,
            gear = gear,
            batteryPercent = batteryPercent,
            rangeKm = rangeKm,
            odometerKm = odometerKm,
            outsideTemperatureC = outsideTempC,
            cabinTemperatureC = cabinTempC,
            tyrePressureKpa = tyrePressureKpa,
            tyreTemperatureC = tyreTempC,
        )
        return sample.takeIf { it.hasAnyValue() }
    }

    override fun stop() {
        val (car, mgr, listener, ids) = synchronized(lock) {
            started = false
            generation++
            serviceConnected = false
            val snapshot = CleanupState(carObj, sensorMgr, sensorListener, registeredIds)
            carObj = null
            clearManager()
            snapshot
        }
        if (mgr != null && listener != null) {
            unregisterSensorListener(mgr, listener, ids)
        }
        if (car != null) {
            runCatching { car.javaClass.getMethod("disconnect").invoke(car) }
        }
    }

    private data class CleanupState(
        val car: Any?,
        val mgr: Any?,
        val listener: Any?,
        val ids: Set<Int>,
    )

    private fun clearManager() {
        sensorMgr = null
        sensorListener = null
        supportedSensors = emptySet()
        registeredIds = emptySet()
        managerInitialized = false
        hasVendorSensors = false
    }

    private fun initManager(car: Any, activeGen: Long): Boolean = synchronized(lock) {
        if (!started || generation != activeGen) return@synchronized false
        if (managerInitialized) return@synchronized hasVendorSensors && sensorMgr != null
        val mgr = runCatching {
            car.javaClass.getMethod("getCarManager", String::class.java).invoke(car, "sensor")
        }.getOrNull()
        val supported = runCatching {
            (mgr?.javaClass?.getMethod("getSupportedSensors")?.invoke(mgr) as? IntArray)?.toSet().orEmpty()
        }.getOrDefault(emptySet())
        val vendorPresent = supported.any { (it and VENDOR_SENSOR_MASK) == VENDOR_SENSOR_PREFIX }
        supportedSensors = supported
        hasVendorSensors = vendorPresent
        managerInitialized = true
        if (!vendorPresent || mgr == null) {
            sensorMgr = null
            return@synchronized false
        }
        val (listener, accepted) = registerSensorListeners(mgr, supported, SUBSCRIBED_SENSORS, SENSOR_RATE_NORMAL)
        sensorMgr = mgr
        sensorListener = listener
        registeredIds = accepted
        true
    }

    private fun readEvent(id: Int): Any? {
        val mgr = sensorMgr ?: return null
        if (id !in supportedSensors) return null
        return try {
            val ev = mgr.javaClass.getMethod("getLatestSensorEvent", Int::class.javaPrimitiveType)
                .invoke(mgr, id) ?: return null
            val avail = (ev.javaClass.getField("availability").get(ev) as? Number)?.toInt() ?: return null
            val isVendor = (id and VENDOR_SENSOR_MASK) == VENDOR_SENSOR_PREFIX
            val allowed = if (isVendor) (avail == 0 || avail == -1 || avail == 1) else (avail == 0 || avail == -1)
            if (allowed) ev else null
        } catch (_: Throwable) {
            null
        }
    }

    private fun readFloat(id: Int): Double? {
        val ev = readEvent(id) ?: return null
        return try {
            val arr = ev.javaClass.getField("floatValues").get(ev) as? FloatArray
            arr?.firstOrNull()?.takeIf { it.isFinite() }?.toString()?.toDoubleOrNull()
        } catch (_: Throwable) {
            null
        }
    }

    private fun readInt(id: Int): Int? {
        val ev = readEvent(id) ?: return null
        return try {
            val arr = ev.javaClass.getField("intValues").get(ev) as? IntArray
            arr?.firstOrNull()
        } catch (_: Throwable) {
            null
        }
    }

    companion object {
        internal const val SENSOR_SPEED = 0x11600207
        internal const val SENSOR_GEAR = 0x11400400
        internal const val SENSOR_ODOMETER = 0x11600204
        internal const val SENSOR_BATTERY = 0x6000002C
        internal const val SENSOR_RANGE = 0x60000009
        internal const val SENSOR_AMBIENT_TEMP = 0x60000003
        internal const val SENSOR_CABIN_TEMP = 0x60000005

        private val SUBSCRIBED_SENSORS = listOf(
            SENSOR_SPEED,
            SENSOR_GEAR,
            SENSOR_ODOMETER,
            SENSOR_BATTERY,
            SENSOR_RANGE,
            SENSOR_AMBIENT_TEMP,
            SENSOR_CABIN_TEMP,
            ZeekrExtendedVehicleReader.SENSOR_TYRE_PRESSURE_FL,
            ZeekrExtendedVehicleReader.SENSOR_TYRE_PRESSURE_FR,
            ZeekrExtendedVehicleReader.SENSOR_TYRE_PRESSURE_RL,
            ZeekrExtendedVehicleReader.SENSOR_TYRE_PRESSURE_RR,
            ZeekrExtendedVehicleReader.SENSOR_TYRE_TEMP_FL,
            ZeekrExtendedVehicleReader.SENSOR_TYRE_TEMP_FR,
            ZeekrExtendedVehicleReader.SENSOR_TYRE_TEMP_RL,
            ZeekrExtendedVehicleReader.SENSOR_TYRE_TEMP_RR,
        )
    }
}

/**
 * Channel 4 (fallback): standard AAOS `CarPropertyManager`. Strictly skipped by
 * [ZeekrVehicleTelemetryPipeline] whenever any native channel (1/2/3) is ready, so
 * fake AAOS stubs never mask real Zeekr values.
 */
internal class AaosCarPropertyChannel(context: Context) : TelemetryChannel {
    override val name: String = CHANNEL_AAOS
    override val isNative: Boolean = false

    private val appContext = context.applicationContext ?: context
    private val lock = Any()
    @Volatile private var started = false
    @Volatile private var generation = 0L
    @Volatile private var serviceConnected = false
    @Volatile private var carObj: Any? = null
    @Volatile private var propertyMgr: Any? = null

    private fun makeConnection(activeGen: Long) = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (!started || generation != activeGen) return
            serviceConnected = true
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            if (generation != activeGen) return
            serviceConnected = false
            propertyMgr = null
        }

        override fun onBindingDied(name: ComponentName?) {
            if (generation != activeGen) return
            serviceConnected = false
            propertyMgr = null
        }
    }

    override fun start(): Boolean = synchronized(lock) {
        if (started && carObj != null) return true
        val activeGen = ++generation
        started = true
        serviceConnected = false
        propertyMgr = null
        return try {
            val created = createCarThreeTier(appContext, makeConnection(activeGen)) { _, ready ->
                if (generation != activeGen) return@createCarThreeTier
                serviceConnected = ready
                if (!ready) propertyMgr = null
            } ?: run {
                started = false
                return false
            }
            carObj = created.car
            serviceConnected = connectCarIfNeeded(created)
            true
        } catch (_: Throwable) {
            carObj = null
            started = false
            serviceConnected = false
            false
        }
    }

    override fun isReady(): Boolean {
        val car = carObj ?: return false
        if (!started) return false
        if (propertyMgr != null) return true
        if (!serviceConnected && !isCarConnected(car)) return false
        propertyMgr = runCatching {
            car.javaClass.getMethod("getCarManager", String::class.java).invoke(car, "property")
        }.getOrNull()
        return propertyMgr != null
    }

    override fun poll(nowNs: Long): VehicleTelemetrySample? {
        val mgr = propertyMgr ?: return null
        val speedKmh = readFloat(mgr, AAOS_PROP_SPEED, 0)
            ?.let { it * 3.6 }
            ?.takeIf { it.isFinite() && it in 0.0..MAX_SPEED_KMH }
        val odometerKm = ZeekrExtendedVehicleReader.sanitizeOdometerKm(readFloat(mgr, AAOS_PROP_ODOMETER, 0))
        val gear = readInt(mgr, AAOS_PROP_GEAR, 0)?.let(::mapAaosGear)
        val rangeKm = readFloat(mgr, AAOS_PROP_RANGE_REMAINING, 0)
            ?.let { it / 1000.0 }
            ?.takeIf { it.isFinite() && it in 0.0..MAX_RANGE_KM }
            ?.toInt()
        val energyWh = readFloat(mgr, AAOS_PROP_EV_BATTERY_LEVEL, 0)
        val capacityWh = readFloat(mgr, AAOS_PROP_EV_BATTERY_CAPACITY, 0)?.takeIf { it > 0.0 }
        val batteryEnergyKwh = ZeekrExtendedVehicleReader.sanitizeBatteryEnergyKwh(energyWh?.div(1000.0))
        val batteryPercent = if (energyWh != null && capacityWh != null) {
            (energyWh / capacityWh * 100.0).takeIf { it.isFinite() && it in 0.0..MAX_BATTERY_PERCENT }
        } else {
            null
        }
        val outsideTempC = ZeekrExtendedVehicleReader.sanitizeOutsideTemperatureC(readFloat(mgr, AAOS_PROP_OUTSIDE_TEMP, 0))
        val tyrePressures = ZeekrExtendedVehicleReader.sanitizeTyrePressuresKpa(
            AAOS_WHEEL_AREAS.map { area -> readFloat(mgr, AAOS_PROP_TIRE_PRESSURE, area) },
        )
        val sample = VehicleTelemetrySample(
            channel = name,
            timestampNs = nowNs,
            speedKmh = speedKmh,
            gear = gear,
            batteryPercent = batteryPercent,
            rangeKm = rangeKm,
            odometerKm = odometerKm,
            outsideTemperatureC = outsideTempC,
            tyrePressureKpa = tyrePressures,
            batteryEnergyKwh = batteryEnergyKwh,
        )
        return sample.takeIf { it.hasAnyValue() }
    }

    override fun stop() {
        val car = synchronized(lock) {
            started = false
            generation++
            serviceConnected = false
            propertyMgr = null
            carObj.also { carObj = null }
        }
        if (car != null) {
            runCatching { car.javaClass.getMethod("disconnect").invoke(car) }
        }
    }

    private fun readRaw(mgr: Any, propId: Int, areaId: Int, type: Class<*>): Any? {
        return try {
            val obj = mgr.javaClass.getMethod(
                "getProperty",
                Class::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            ).invoke(mgr, type, propId, areaId)
            if (obj != null && obj.javaClass.name.endsWith("CarPropertyValue")) {
                val status = (obj.javaClass.getMethod("getStatus").invoke(obj) as? Number)?.toInt()
                if (status != 0 && status != -1) return null
                obj.javaClass.getMethod("getValue").invoke(obj)
            } else {
                obj
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun readFloat(mgr: Any, propId: Int, areaId: Int): Double? {
        val value = readRaw(mgr, propId, areaId, java.lang.Float::class.java) as? Number
            ?: runCatching {
                mgr.javaClass.getMethod("getFloatProperty", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                    .invoke(mgr, propId, areaId) as? Number
            }.getOrNull()
            ?: return null
        return value.toDouble().takeIf { it.isFinite() }
    }

    private fun readInt(mgr: Any, propId: Int, areaId: Int): Int? {
        val value = readRaw(mgr, propId, areaId, java.lang.Integer::class.java) as? Number
            ?: runCatching {
                mgr.javaClass.getMethod("getIntProperty", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                    .invoke(mgr, propId, areaId) as? Number
            }.getOrNull()
            ?: return null
        return value.toInt()
    }
}

internal const val CHANNEL_BINDER = "binder"
internal const val CHANNEL_ECARX = "ecarx"
internal const val CHANNEL_SENSOR = "sensor"
internal const val CHANNEL_AAOS = "aaos"
internal const val CHANNEL_NONE = "none"

/**
 * 4-channel read-only Zeekr vehicle telemetry pipeline:
 * 1. `ZeekrVehicleBinderChannel` (`"binder"`)
 * 2. `EcarxAdaptApiChannel` (`"ecarx"`)
 * 3. `CarSensorSignalChannel` (`"sensor"`)
 * 4. `AaosCarPropertyChannel` (`"aaos"`, strictly suppressed whenever any native channel is ready)
 */
internal class ZeekrVehicleTelemetryPipeline(
    private val channels: List<TelemetryChannel>,
    private val clockNs: () -> Long = SystemClock::elapsedRealtimeNanos,
) {
    constructor(
        context: Context,
        clockNs: () -> Long = SystemClock::elapsedRealtimeNanos,
    ) : this(
        channels = listOf(
            ZeekrVehicleBinderChannel(context.applicationContext ?: context, clockNs),
            EcarxAdaptApiChannel(context.applicationContext ?: context),
            CarSensorSignalChannel(context.applicationContext ?: context),
            AaosCarPropertyChannel(context.applicationContext ?: context),
        ),
        clockNs = clockNs,
    )

    @Volatile private var started = false
    @Volatile private var latestSample: VehicleTelemetrySample? = null
    @Volatile private var activeChannelName: String = CHANNEL_NONE

    fun start() {
        started = true
        val nativeChannels = channels.filter { it.isNative }
        for (channel in nativeChannels) {
            runCatching { channel.start() }
        }
        val anyNativeReady = nativeChannels.any { runCatching { it.isReady() }.getOrDefault(false) }
        if (!anyNativeReady) {
            for (channel in channels.filter { !it.isNative }) {
                runCatching { channel.start() }
            }
        }
    }

    fun poll(): VehicleTelemetrySample? {
        if (!started) return null
        val nowNs = clockNs()
        val nativeChannels = channels.filter { it.isNative }
        val readyNative = nativeChannels.filter { ch ->
            val ready = runCatching { ch.isReady() }.getOrDefault(false)
            if (!ready) runCatching { ch.start() }
            ready
        }
        val result = if (readyNative.isNotEmpty()) {
            pollMerged(readyNative, nowNs)
        } else {
            val fallback = channels.filter { !it.isNative }
            val readyFallback = fallback.filter { ch ->
                val ready = runCatching { ch.isReady() }.getOrDefault(false)
                if (!ready) runCatching { ch.start() }
                ready
            }
            pollMerged(readyFallback, nowNs)
        }
        latestSample = result
        activeChannelName = result?.channel ?: CHANNEL_NONE
        return result
    }

    fun latest(): VehicleTelemetrySample? = latestSample

    fun activeChannel(): String = activeChannelName

    fun stop() {
        started = false
        latestSample = null
        activeChannelName = CHANNEL_NONE
        for (channel in channels) {
            runCatching { channel.stop() }
        }
    }

    private fun pollMerged(readyChannels: List<TelemetryChannel>, nowNs: Long): VehicleTelemetrySample? {
        var merged: VehicleTelemetrySample? = null
        for (channel in readyChannels) {
            val sample = runCatching { channel.poll(nowNs) }.getOrNull()?.takeIf { it.hasAnyValue() } ?: continue
            merged = if (merged == null) {
                sample
            } else {
                merged.copy(
                    speedKmh = merged.speedKmh ?: sample.speedKmh,
                    gear = merged.gear ?: sample.gear,
                    batteryPercent = merged.batteryPercent ?: sample.batteryPercent,
                    rangeKm = merged.rangeKm ?: sample.rangeKm,
                    odometerKm = merged.odometerKm ?: sample.odometerKm,
                    outsideTemperatureC = merged.outsideTemperatureC ?: sample.outsideTemperatureC,
                    cabinTemperatureC = merged.cabinTemperatureC ?: sample.cabinTemperatureC,
                    tyrePressureKpa = if (merged.tyrePressureKpa.any { it != null }) merged.tyrePressureKpa else sample.tyrePressureKpa,
                    tyreTemperatureC = if (merged.tyreTemperatureC.any { it != null }) merged.tyreTemperatureC else sample.tyreTemperatureC,
                    charging = merged.charging ?: sample.charging,
                    batteryEnergyKwh = merged.batteryEnergyKwh ?: sample.batteryEnergyKwh,
                )
            }
        }
        return merged
    }
}
