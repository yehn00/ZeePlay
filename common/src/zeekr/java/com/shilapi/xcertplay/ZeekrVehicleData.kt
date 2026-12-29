package com.shilapi.xcertplay

import android.content.Context
import android.content.ComponentName
import android.content.ServiceConnection
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import com.shilapi.xcertplay.airplay.UltraVehicleDataSource
import com.shilapi.xcertplay.transport.VehicleSpeedSource
import com.shilapi.xcertplay.transport.VehicleStatusProvider
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** One controller's data source; background adoption keeps the controller's providers alive. */
internal class ZeekrVehicleData(
    private val context: Context,
    private val clock: () -> Long = SystemClock::elapsedRealtimeNanos,
    private val connect: (Context, () -> Unit) -> ZeekrSensorClient = { app, lost -> ReflectiveZeekrSensorClient(app, lost) },
) : VehicleDataSource {
    private val state = ZeekrVehicleState()
    private var worker: ScheduledExecutorService? = null
    private var closed = false
    private var generation = 0L
    @Volatile private var askedAt = 0L
    @Volatile private var speedWanted = false
    private var client: ZeekrSensorClient? = null
    private var ticket = 0L
    private var connectedAt = 0L
    private var attempts = 0
    private var retryAt = 0L
    private var lastSummaryAt = 0L
    private var lastPollAt = 0L
    @Volatile private var activeChannelName: String = CHANNEL_NONE
    @Volatile private var fallbackSample: VehicleTelemetrySample? = null
    private var pipeline: ZeekrVehicleTelemetryPipeline? = null

    fun activeChannel(): String = activeChannelName

    private val speedClients = mutableSetOf<Any>()
    override fun speed(): VehicleSpeedSource = object : VehicleSpeedSource {
        private val token = Any()
        @Volatile private var active = false
        override fun start() {
            synchronized(this@ZeekrVehicleData) {
                active = true
                speedClients.add(token)
                speedWanted = speedClients.isNotEmpty()
                state.clearSamples()
            }
            warmUp()
        }
        override fun stop() {
            synchronized(this@ZeekrVehicleData) {
                active = false
                speedClients.remove(token)
                speedWanted = speedClients.isNotEmpty()
                if (!speedWanted) state.clearSamples()
            }
        }
        override fun drain() = if (!active) null else touch().let { state.drain(clock()) }
        override fun status(): String = state.status()
    }
    override val battery = VehicleStatusProvider { touch(); state.battery(clock()) }
    override fun diagnostic(): String = state.status()

    /**
     * Read-only Ultra provider sharing this source's sensor connection; never a second
     * bind. One instance for the source's life, so fields seen during warm-up or an
     * earlier connection stay declarable on the next one.
     */
    private val extendedReader by lazy { ZeekrExtendedVehicleReader(context.applicationContext) }
    private val ultraProvider by lazy {
        ZeekrUltraVehicleDataProvider(
            snapshot = {
                touch()
                val primary = state.snapshot(clock())
                val fb = fallbackSample?.toSnapshot()
                mergeSnapshot(primary, fb)
            },
            extended = {
                val primary = extendedReader.latest()
                val fb = fallbackSample?.toExtendedReading()
                mergeExtended(primary, fb)
            },
        )
    }

    fun ultraVehicleData(): ZeekrUltraVehicleDataProvider = ultraProvider

    override fun ultraVehicleData(labels: UltraVehicleLabels): UltraVehicleDataSource =
        ZeekrUltraVehicleDataSource(ultraProvider, labels)
    override fun parked(): Boolean? { touch(); return state.parked(clock()) }

    override fun warmUp() = ensureWorker(resetFailures = true)

    @Synchronized private fun ensureWorker(resetFailures: Boolean) {
        askedAt = clock()
        if (closed) return
        worker?.let { running ->
            if (resetFailures) {
                val active = generation
                running.execute { if (current(active)) { attempts = 0; retryAt = 0 } }
            }
            return
        }
        val activeGeneration = ++generation
        attempts = 0
        retryAt = 0
        lastPollAt = 0
        worker = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "diplay-zeekr-vehicle").apply { isDaemon = true }
        }.also { executor -> executor.scheduleWithFixedDelay({
            // Never let a vendor exception cancel future reads without invalidating the cache.
            try { poll(activeGeneration) } catch (error: Exception) {
                fail(activeGeneration, error)
            } catch (error: LinkageError) {
                fail(activeGeneration, error)
            }
        }, 0, 250, TimeUnit.MILLISECONDS) }
    }

    private fun touch() = ensureWorker(resetFailures = false)
    private fun current(activeGeneration: Long) = synchronized(this) { generation == activeGeneration && worker != null }

    private fun poll(activeGeneration: Long) {
        if (!current(activeGeneration)) return
        val now = clock()
        if (!speedWanted && now - askedAt > IDLE_NS) { retire(activeGeneration); return }
        if (lastPollAt > 0 && now-lastPollAt > 5_000_000_000L) {
            state.invalidate(ticket)
            runCatching { client?.close() }
            client = null
            attempts = 0
            retryAt = 0
        }
        lastPollAt = now
        if (client == null) {
            if (attempts >= 3 || now < retryAt) {
                pollPipelineFallback(activeGeneration)
                return
            }
            ticket = state.begin(now)
            val openingTicket = ticket
            attempts++
            client = connect(context) { state.invalidate(openingTicket) }
            connectedAt = now
        }
        val readingClient = client ?: return
        if (readingClient.lost) {
            fail(activeGeneration, IllegalStateException("CarSensor disconnected"))
            pollPipelineFallback(activeGeneration)
            return
        }
        if (!readingClient.ready()) {
            if (clock() - connectedAt >= CONNECT_TIMEOUT_NS) fail(activeGeneration, IllegalStateException("CarSensor not ready"))
            pollPipelineFallback(activeGeneration)
            return
        }
        // A service-loss callback retires the epoch immediately, including during a slow read.
        state.connected(ticket)
        val speed = runCatching { readingClient.read(SPEED) }.getOrNull()
        val gear = runCatching { readingClient.read(GEAR) }.getOrNull()
        val battery = runCatching { readingClient.read(BATTERY) }.getOrNull()
        val range = runCatching { readingClient.read(RANGE) }.getOrNull()
        val afterRead = clock() // New events may arrive during RPC, so do not compare with a pre-read clock.
        if (!current(activeGeneration) || readingClient.lost) { state.invalidate(ticket); return }
        state.publish(ticket, speed, gear, battery, afterRead, speedWanted, range)
        val primarySnap = state.snapshot(afterRead)
        val needsFallback = speed == null || gear == null || battery == null || range == null
        val fbSample = if (needsFallback) readPipeline() else null
        fallbackSample = fbSample
        activeChannelName = when {
            primarySnap != null && (primarySnap.speedKmh != null || primarySnap.gear != null ||
                primarySnap.batteryPercent != null || primarySnap.rangeKm != null) -> CHANNEL_SENSOR
            fbSample != null -> fbSample.channel
            else -> CHANNEL_NONE
        }
        // Warm-up reads count towards the Ultra declaration, even with no iPhone yet.
        // observe() never touches the connection, so idle retirement still applies.
        ultraProvider.observe(mergeSnapshot(primarySnap, fbSample?.toSnapshot()))
        runCatching {
            extendedReader.start()
            val ext = mergeExtended(extendedReader.poll(), fbSample?.toExtendedReading())
            ultraProvider.observeExtended(ext)
        }
        UltraDiagnostics.updateVehicle(fields = ultraProvider.declaredFields().size, channel = activeChannelName)
        UltraDiagnostics.clearVehicleError()
        attempts = 0
        if (afterRead - lastSummaryAt >= 30_000_000_000L) {
            Log.i(TAG, "${state.status()} channel=$activeChannelName")
            lastSummaryAt = afterRead
        }
    }

    private fun readPipeline(): VehicleTelemetrySample? = runCatching {
        val active = pipeline ?: ZeekrVehicleTelemetryPipeline(context.applicationContext, clock).also {
            pipeline = it
            it.start()
        }
        active.poll()
    }.getOrNull()

    private fun pollPipelineFallback(activeGeneration: Long) {
        if (!current(activeGeneration)) return
        val fbSample = readPipeline()
        fallbackSample = fbSample
        activeChannelName = fbSample?.channel ?: CHANNEL_NONE
        if (fbSample != null) {
            ultraProvider.observe(fbSample.toSnapshot())
            ultraProvider.observeExtended(fbSample.toExtendedReading())
            UltraDiagnostics.updateVehicle(fields = ultraProvider.declaredFields().size, channel = activeChannelName)
        }
    }

    private fun mergeSnapshot(primary: ZeekrVehicleSnapshot?, fb: ZeekrVehicleSnapshot?): ZeekrVehicleSnapshot? {
        if (primary == null) return fb
        if (fb == null) return primary
        return ZeekrVehicleSnapshot(
            gear = primary.gear ?: fb.gear,
            speedKmh = primary.speedKmh ?: fb.speedKmh,
            batteryPercent = primary.batteryPercent ?: fb.batteryPercent,
            rangeKm = primary.rangeKm ?: fb.rangeKm,
        )
    }

    private fun mergeExtended(
        primary: ZeekrExtendedVehicleReader.ExtendedReading?,
        fb: ZeekrExtendedVehicleReader.ExtendedReading?,
    ): ZeekrExtendedVehicleReader.ExtendedReading? {
        if (primary == null) return fb
        if (fb == null) return primary
        return primary.copy(
            odometerKm = primary.odometerKm ?: fb.odometerKm,
            charging = primary.charging ?: fb.charging,
            batteryEnergyKwh = primary.batteryEnergyKwh ?: fb.batteryEnergyKwh,
            tyrePressureKpa = if (primary.tyrePressureKpa.any { it != null }) primary.tyrePressureKpa else fb.tyrePressureKpa,
            tyreTemperatureC = if (primary.tyreTemperatureC.any { it != null }) primary.tyreTemperatureC else fb.tyreTemperatureC,
            outsideTemperatureC = primary.outsideTemperatureC ?: fb.outsideTemperatureC,
            cabinTemperatureC = primary.cabinTemperatureC ?: fb.cabinTemperatureC,
        )
    }

    private fun fail(activeGeneration: Long, error: Throwable) {
        if (!current(activeGeneration)) return
        state.invalidate(ticket)
        runCatching { client?.close() }
        client = null
        retryAt = clock() + 2_000_000_000L
        var cause = error
        while (cause is java.lang.reflect.InvocationTargetException && cause.targetException != null) cause = cause.targetException
        UltraDiagnostics.updateVehicle(
            fields = ultraProvider.declaredFields().size,
            error = "veh:${cause.javaClass.simpleName}",
            channel = activeChannelName,
        )
        Log.w(TAG, "CarSensor unavailable (${cause.javaClass.simpleName}); attempt=$attempts/3")
    }

    private fun retire(activeGeneration: Long) {
        val retiring = synchronized(this) {
            if (!current(activeGeneration)) return
            generation++
            state.invalidate(ticket)
            worker
        }
        // Keep the retiring worker visible until cleanup finishes; warmUp never waits on vendor RPC.
        runCatching { client?.close() }
        client = null
        runCatching { pipeline?.stop() }
        pipeline = null
        fallbackSample = null
        activeChannelName = CHANNEL_NONE
        synchronized(this) { if (worker === retiring) worker = null }
        retiring?.shutdown()
    }

    /** Terminal teardown; invalidation is immediate and vendor cleanup stays on the worker. */
    @Synchronized override fun close() {
        if (closed) return
        closed = true
        generation++
        state.invalidate(ticket)
        fallbackSample = null
        activeChannelName = CHANNEL_NONE
        val retiring = worker ?: run {
            runCatching { extendedReader.stop() }
            runCatching { pipeline?.stop() }
            pipeline = null
            return
        }
        retiring.execute {
            runCatching { client?.close() }
            client = null
            runCatching { pipeline?.stop() }
            pipeline = null
            runCatching { extendedReader.stop() }
        }
        worker = null
        retiring.shutdown()
    }

    companion object {
        private const val TAG = "DiPlay-ZeekrVehicle"
        private const val IDLE_NS = 90_000_000_000L
        private const val CONNECT_TIMEOUT_NS = 5_000_000_000L
        const val SPEED = 291504647
        const val GEAR = 289408000
        const val BATTERY = 1610612780
        const val RANGE = 1610612745
    }
}

internal interface ZeekrSensorClient : AutoCloseable {
    val lost: Boolean
    fun ready(): Boolean
    fun read(id: Int): ZeekrSensorValue?
}

/** Reuses only the public car API; no proprietary SDK binary or vehicle-property write is bundled. */
internal class ReflectiveZeekrSensorClient(context: Context, private val disconnected: () -> Unit) : ZeekrSensorClient {
    @Volatile override var lost = false
        private set
    @Volatile private var bound = false
    @Volatile private var closed = false
    private var manager: Any? = null
    private var listener: Any? = null
    private var supported = emptySet<Int>()
    private val registeredIds = LinkedHashSet<Int>()
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) { if (!closed) bound = true }
        override fun onServiceDisconnected(name: ComponentName) { bound = false; lost = true; disconnected() }
        override fun onBindingDied(name: ComponentName) { bound = false; lost = true; disconnected() }
    }
    private val car: Any = run {
        val created = createCarThreeTier(context, connection) { _, ready ->
            if (closed) return@createCarThreeTier
            if (ready) {
                bound = true
            } else {
                bound = false
                lost = true
                disconnected()
            }
        } ?: error("android.car service missing")
        try {
            if (connectCarIfNeeded(created)) bound = true
            created.car
        } catch (error: Throwable) {
            runCatching { invoke(created.car, "disconnect") }
            throw error
        }
    }

    override fun ready(): Boolean {
        if (closed || lost) return false
        if (!bound && isCarConnected(car)) bound = true
        if (!bound || !isCarConnected(car)) return false
        if (manager != null) return true
        val next = invoke(car, "getCarManager", "sensor") ?: error("CarSensor manager missing")
        supported = (invoke(next, "getSupportedSensors") as IntArray).toSet()
        val targetIds = listOf(ZeekrVehicleData.SPEED, ZeekrVehicleData.GEAR, ZeekrVehicleData.BATTERY, ZeekrVehicleData.RANGE)
        check(targetIds.any { it in supported }) { "Vehicle sensors unsupported" }
        manager = next // Retain it even when registration fails, so cleanup unregisters partial subscriptions.
        val (observer, accepted) = registerSensorListeners(next, supported, targetIds, SENSOR_RATE_NORMAL)
        listener = observer
        registeredIds.clear()
        registeredIds.addAll(accepted)
        supported = supported - (targetIds.toSet() - accepted)
        check(accepted.isNotEmpty()) { "Vehicle subscriptions rejected" }
        return true
    }

    override fun read(id: Int): ZeekrSensorValue? {
        if (closed || lost || !bound || id !in supported) return null
        val event = invoke(manager ?: return null, "getLatestSensorEvent", id) ?: return null
        val type = event.javaClass
        val timestamp = type.getField("timestamp").getLong(event)
        val availability = runCatching { type.getField("availability").getInt(event) }.getOrNull()
        val number = if (id == ZeekrVehicleData.GEAR || id == ZeekrVehicleData.RANGE) {
            (type.getField("intValues").get(event) as IntArray).firstOrNull()
        } else (type.getField("floatValues").get(event) as FloatArray).firstOrNull()
        return ZeekrSensorValue(timestamp, number, availability)
    }

    override fun close() {
        if (closed) return
        closed = true
        bound = false
        val current = manager
        val currentListener = listener
        val ids = registeredIds.toList()
        registeredIds.clear()
        if (current != null && currentListener != null) {
            unregisterSensorListener(current, currentListener, ids)
        }
        runCatching { invoke(car, "disconnect") }
        manager = null
        listener = null
    }

    private fun invoke(target: Any, name: String, vararg args: Any): Any? {
        val method = target.javaClass.methods.first { it.name == name && it.parameterTypes.size == args.size &&
            it.parameterTypes.zip(args).all { (type, arg) -> type.isInstance(arg) || type == Int::class.javaPrimitiveType && arg is Int } }
        return method.invoke(target, *args)
    }
}
