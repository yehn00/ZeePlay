package com.shilapi.xcertplay

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.util.Log
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy

/**
 * Kotlin port of `PilotTurnSignalClient.java`: binds `com.zeekr.autopilotservice`'s exported
 * `PilotService` via reflection to receive passive left/right turn signal and real-time speed
 * callbacks with zero third-party SDK dependencies.
 *
 * Requires `<queries><package android:name="com.zeekr.autopilotservice" /></queries>` in the
 * manifest on Android 11+. All transaction codes are resolved dynamically at runtime.
 */
internal class ZeekrPilotSignalClient(context: Context) {
    private val appContext = context.applicationContext ?: context
    private val stateLock = Any()

    @Volatile private var bound = false
    @Volatile private var started = false
    @Volatile private var epoch = 0L
    @Volatile private var pilotProxy: Any? = null
    @Volatile private var watcherProxy: Any? = null
    @Volatile private var unregisterMethod: Method? = null

    private var leftActive = false
    private var rightActive = false

    /** Current turn signal state: 0=off, 1=left, 2=right, 3=hazard. */
    @Volatile var turnSignal: Int = 0
        private set

    /** Latest speed in km/h from PilotService, or null if not yet reported / disconnected. */
    @Volatile var speedKmh: Double? = null
        private set

    /** Optional listener invoked whenever [turnSignal] changes (0/1/2/3). */
    @Volatile var onTurnSignal: ((Int) -> Unit)? = null

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service ?: return
            val activeEpoch = epoch
            if (!started) return
            Thread({ registerObserver(binder, activeEpoch) }, "zeekr-pilot-bind").apply {
                isDaemon = true
                start()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            clearRemoteState()
            resetSignals()
            Log.w(TAG, "PilotService disconnected")
        }

        override fun onBindingDied(name: ComponentName?) {
            clearRemoteState()
            resetSignals()
            Log.w(TAG, "PilotService binding died")
        }
    }

    /** Binds to `PilotService`. Safe to call repeatedly; never throws. */
    fun start(): Boolean {
        if (bound) return true
        return try {
            started = true
            epoch++
            val intent = Intent().setComponent(ComponentName(PILOT_PKG, PILOT_SVC))
            val ok = appContext.bindService(intent, connection, Context.BIND_AUTO_CREATE)
            bound = ok
            if (!ok) {
                started = false
                Log.w(TAG, "bindService returned false; verify <queries> declares $PILOT_PKG")
            }
            ok
        } catch (tr: Throwable) {
            started = false
            bound = false
            Log.w(TAG, "Failed to bind PilotService (${tr.javaClass.simpleName})")
            false
        }
    }

    /** Unregisters the watcher, unbinds `PilotService`, and clears cached values. Never throws. */
    fun stop() {
        started = false
        epoch++
        val proxy = pilotProxy
        val watcher = watcherProxy
        val unreg = unregisterMethod
        clearRemoteState()
        resetSignals()
        if (proxy != null && watcher != null && unreg != null) {
            try {
                unreg.invoke(proxy, watcher)
            } catch (_: Throwable) {
                // Best-effort unregister.
            }
        }
        if (bound) {
            bound = false
            try {
                appContext.unbindService(connection)
            } catch (_: Throwable) {
                // Best-effort unbind.
            }
        }
    }

    private fun clearRemoteState() {
        pilotProxy = null
        watcherProxy = null
        unregisterMethod = null
    }

    private fun resetSignals() {
        val changed = synchronized(stateLock) {
            leftActive = false
            rightActive = false
            val prev = turnSignal
            turnSignal = 0
            speedKmh = null
            prev != 0
        }
        if (changed) onTurnSignal?.invoke(0)
    }

    private fun updateTurnSide(isLeft: Boolean, active: Boolean) {
        val next = synchronized(stateLock) {
            if (isLeft) leftActive = active else rightActive = active
            val combined = combineTurnSignals(leftActive, rightActive)
            if (combined == turnSignal) return
            turnSignal = combined
            combined
        }
        onTurnSignal?.invoke(next)
    }

    private fun registerObserver(binder: IBinder, activeEpoch: Long) {
        try {
            if (!started || epoch != activeEpoch) return
            val cl = appContext.createPackageContext(
                PILOT_PKG,
                Context.CONTEXT_INCLUDE_CODE or Context.CONTEXT_IGNORE_SECURITY,
            ).classLoader
            val iPilot = cl.loadClass(PILOT_DESC)
            val asInterface = cl.loadClass("$PILOT_DESC\$Stub").getMethod("asInterface", IBinder::class.java)
            val iWatcher = cl.loadClass(WATCHER_DESC)
            val iWatcherStub = cl.loadClass("$WATCHER_DESC\$Stub")

            var regMethod: Method? = null
            var unregMethod: Method? = null
            var getSpeedMethod: Method? = null
            for (m in iPilot.methods) {
                val params = m.parameterTypes
                when {
                    m.name == "registerObserver" && params.size == 1 && params[0] == iWatcher -> regMethod = m
                    m.name == "unregisterObserver" && params.size == 1 && params[0] == iWatcher -> unregMethod = m
                    m.name == "getCurrentCarSpeed" && params.isEmpty() -> getSpeedMethod = m
                }
            }
            if (regMethod == null) return

            val watcherMethods = iWatcher.declaredMethods.associateBy { it.name }
            val retTypes = HashMap<Int, Class<*>>()
            var txUnity = -1
            var txSpeed = -1
            for (field in iWatcherStub.declaredFields) {
                if (Modifier.isStatic(field.modifiers) &&
                    field.type == Int::class.javaPrimitiveType &&
                    field.name.startsWith("TRANSACTION_")
                ) {
                    field.isAccessible = true
                    val code = field.getInt(null)
                    val methodName = field.name.substring("TRANSACTION_".length)
                    watcherMethods[methodName]?.let { retTypes[code] = it.returnType }
                    if (methodName == "onUnityFunctionValueChanged") txUnity = code
                    else if (methodName == "onCarSpeedChanged") txSpeed = code
                }
            }
            if (txUnity < 0) return

            val finalTxUnity = txUnity
            val finalTxSpeed = txSpeed
            val watcherBinder = object : Binder() {
                override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                    if (code == INTERFACE_TRANSACTION) {
                        reply?.writeString(WATCHER_DESC)
                        return true
                    }
                    try {
                        data.enforceInterface(WATCHER_DESC)
                        if (code == finalTxUnity) {
                            val funcId = data.readInt()
                            val value = data.readInt()
                            when (funcId) {
                                FUNC_LEFT_TURN -> updateTurnSide(isLeft = true, active = value > 0)
                                FUNC_RIGHT_TURN -> updateTurnSide(isLeft = false, active = value > 0)
                            }
                        } else if (code == finalTxSpeed) {
                            speedMsToKmh(data.readFloat())?.let { speedKmh = it }
                        }
                        if ((flags and FLAG_ONEWAY) == 0 && reply != null) {
                            reply.writeNoException()
                            when (retTypes[code]) {
                                Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType -> reply.writeInt(0)
                                Long::class.javaPrimitiveType -> reply.writeLong(0L)
                                Float::class.javaPrimitiveType -> reply.writeFloat(0f)
                            }
                        }
                        return true
                    } catch (_: Throwable) {
                        return true
                    }
                }
            }
            watcherBinder.attachInterface(null, WATCHER_DESC)

            val watcher = Proxy.newProxyInstance(cl, arrayOf(iWatcher)) { proxy, method, args ->
                when (method.name) {
                    "asBinder" -> watcherBinder
                    "toString" -> "ZeekrPilotSignalWatcher"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> args != null && args.isNotEmpty() && proxy === args[0]
                    else -> null
                }
            }

            if (!started || epoch != activeEpoch) return
            val proxy = asInterface.invoke(null, binder) ?: return
            regMethod.invoke(proxy, watcher)

            if (!started || epoch != activeEpoch) {
                try {
                    unregMethod?.invoke(proxy, watcher)
                } catch (_: Throwable) {
                    // Best-effort cleanup if stop() raced registration.
                }
                return
            }

            pilotProxy = proxy
            watcherProxy = watcher
            unregisterMethod = unregMethod
            Log.i(TAG, "PilotService observer registered")

            if (getSpeedMethod != null) {
                val spd = getSpeedMethod.invoke(proxy)
                if (spd is Number) {
                    speedMsToKmh(spd.toFloat())?.let { speedKmh = it }
                }
            }
        } catch (tr: Throwable) {
            Log.w(TAG, "Failed to register PilotService observer (${tr.javaClass.simpleName})")
        }
    }

    companion object {
        private const val TAG = "DiPlay-ZeekrPilot"
        private const val PILOT_PKG = "com.zeekr.autopilotservice"
        private const val PILOT_SVC = "com.zeekr.autopilot.library.pilot.service.PilotService"
        private const val PILOT_DESC = "com.zeekr.autopilot.library.IPilotService"
        private const val WATCHER_DESC = "com.zeekr.autopilot.library.IPilotWatcher"

        const val FUNC_LEFT_TURN = 0x21051100
        const val FUNC_RIGHT_TURN = 0x21051200

        /** Combines left/right active booleans into 0=off, 1=left, 2=right, 3=hazard. */
        internal fun combineTurnSignals(leftActive: Boolean, rightActive: Boolean): Int = when {
            leftActive && rightActive -> 3
            leftActive -> 1
            rightActive -> 2
            else -> 0
        }

        /** Converts raw PilotService speed (m/s) to km/h, dropping NaN / out-of-range values. */
        internal fun speedMsToKmh(speedMs: Float): Double? {
            if (!speedMs.isFinite()) return null
            val kmh = speedMs.toDouble() * 3.6
            return kmh.takeIf { it in 0.0..350.0 }
        }
    }
}
