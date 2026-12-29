package com.shilapi.xcertplay.hud.zeekr

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy

/**
 * Keeps the ECARX DimInteraction HUD projection placeholder active while the HUD
 * Presentation is shown, mirroring the shipped 8295 client:
 *
 *  - `dimProjectionScreenRequest(IProjectScreenInfo)` action 65282 (start) / 65283 (stop)
 *  - repeats the start request every 1.5 s, because the vendor service can drop it while
 *    still waking up or after the car's native HUD reclaims the panel
 *  - writes `Settings.System.key_car_settings_hud_navigation = 0` while active and restores
 *    the previous value on stop; a ContentObserver resets it again if the native HUD writes
 *    it back and immediately re-requests the placeholder.
 *
 * Every step is best-effort: failures are logged and never block the Presentation path.
 */
class EcarxHudProjection(
    private val appContext: Context,
    private val log: (String) -> Unit = { Log.i("Zeekr-HudProjection", it) },
) {
    private val handler = Handler(Looper.getMainLooper())
    private var dim: Any? = null
    private var callback: Any? = null
    private var active = false
    private var width = 0
    private var height = 0
    private var originalSetting: Int? = null
    private var observer: ContentObserver? = null
    private var lastOutcomeKey: String? = null

    /** Most recent request outcome, exposed for the HUD self-test and diagnostics. */
    @Volatile
    var lastAction: Int? = null
        private set
    @Volatile
    var lastResult: Boolean? = null
        private set
    @Volatile
    var lastError: String? = null
        private set

    private fun recordOutcome(action: Int, ok: Boolean, error: String? = null) {
        lastAction = action
        lastResult = ok
        lastError = error
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!active) return
            resetNativeHudSetting()
            request(ACTION_START, width, height)
            handler.postDelayed(this, RETRY_INTERVAL_MS)
        }
    }

    fun start(width: Int, height: Int): Boolean {
        if (active) {
            this.width = width
            this.height = height
            return true
        }
        active = true
        this.width = width
        this.height = height
        originalSetting = runCatching {
            Settings.System.getInt(appContext.contentResolver, HUD_NAV_SETTING, 0)
        }.getOrNull()
        registerObserver()
        resetNativeHudSetting()
        val ok = request(ACTION_START, width, height)
        handler.removeCallbacks(tick)
        handler.postDelayed(tick, RETRY_INTERVAL_MS)
        return ok
    }

    fun stop(): Boolean {
        if (!active) return true
        active = false
        handler.removeCallbacks(tick)
        unregisterObserver()
        val ok = request(ACTION_STOP, 0, 0)
        val restore = originalSetting
        originalSetting = null
        if (restore != null) {
            runCatching {
                Settings.System.putInt(appContext.contentResolver, HUD_NAV_SETTING, restore)
            }.onFailure { log("setting restore failed ${it.javaClass.simpleName}") }
        }
        return ok
    }

    private fun resetNativeHudSetting() {
        if (!runCatching { Settings.System.canWrite(appContext) }.getOrDefault(false)) {
            logThrottled("write_settings unavailable; request remains active")
            return
        }
        runCatching {
            val current = Settings.System.getInt(appContext.contentResolver, HUD_NAV_SETTING, 0)
            if (current != 0) Settings.System.putInt(appContext.contentResolver, HUD_NAV_SETTING, 0)
        }.onFailure { logThrottled("setting0 failed ${it.javaClass.simpleName}") }
    }

    private fun registerObserver() {
        if (observer != null) return
        val listener = object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean) {
                if (!active) return
                val current = runCatching {
                    Settings.System.getInt(appContext.contentResolver, HUD_NAV_SETTING, 0)
                }.getOrNull() ?: return
                if (current != 0) {
                    log("native HUD reclaimed (setting=$current); re-requesting projection")
                    resetNativeHudSetting()
                    request(ACTION_START, width, height)
                }
            }
        }
        runCatching {
            appContext.contentResolver.registerContentObserver(
                Settings.System.getUriFor(HUD_NAV_SETTING), false, listener,
            )
            observer = listener
        }.onFailure { log("observer register failed ${it.javaClass.simpleName}") }
    }

    private fun unregisterObserver() {
        val listener = observer ?: return
        observer = null
        runCatching { appContext.contentResolver.unregisterContentObserver(listener) }
    }

    private fun request(action: Int, width: Int, height: Int): Boolean {
        val instance = dim ?: run {
            val result = EcarxReflect.createDimWithResult(appContext)
            val created = result.instance
            if (created == null) {
                val detail = "dim_unavailable:${result.reason}".replace('\n', ' ').take(1200)
                recordOutcome(action, false, detail)
                logThrottled(detail)
                return false
            }
            dim = created
            registerCallback(created)
            created
        }
        val infoCls = infoClass(instance) ?: run {
            recordOutcome(action, false, "info_unavailable")
            logThrottled("info_unavailable")
            return false
        }
        val info = Proxy.newProxyInstance(infoCls.classLoader, arrayOf(infoCls)) { proxy, method, _ ->
            when {
                method.name.equals("toString", ignoreCase = true) -> "ZeePlayHudProjection($action)"
                method.name.equals("hashCode", ignoreCase = true) -> System.identityHashCode(proxy)
                method.name.equals("equals", ignoreCase = true) -> false
                method.name.contains("Action", ignoreCase = true) -> action
                method.name.contains("Item", ignoreCase = true) -> if (action == ACTION_START) 1 else 0
                method.name.contains("Width", ignoreCase = true) -> width
                method.name.contains("Height", ignoreCase = true) -> height
                else -> defaultValue(method.returnType)
            }
        }
        val method = findRequestMethod(instance, infoCls) ?: run {
            recordOutcome(action, false, "method_unavailable")
            logThrottled("method_unavailable")
            return false
        }
        return try {
            runCatching { method.isAccessible = true }
            val result = method.invoke(instance, info)
            val ok = when {
                method.returnType == Void.TYPE -> true
                result == null -> false
                result is Boolean -> result
                result is Number -> result.toInt() >= 0
                else -> true
            }
            val key = "$action:$ok:${result ?: "null"}"
            recordOutcome(action, ok, if (ok) null else "result=${result ?: "null"}")
            if (key != lastOutcomeKey) {
                lastOutcomeKey = key
                log("projection action=$action ok=$ok result=${result ?: "null"}")
            }
            ok
        } catch (error: Throwable) {
            var cause: Throwable = error
            while (cause is java.lang.reflect.InvocationTargetException && cause.cause != null) cause = cause.cause!!
            // A dead binder is recreated on the next tick.
            if (cause is android.os.DeadObjectException || cause is android.os.RemoteException) dim = null
            val detail = cause.javaClass.simpleName + (cause.message?.let { ": $it" } ?: "")
            recordOutcome(action, false, detail)
            logThrottled("invoke_failed:${cause.javaClass.simpleName}")
            false
        }
    }

    private fun logThrottled(message: String) {
        if (message == lastOutcomeKey) return
        lastOutcomeKey = message
        log(message)
    }

    private fun infoClass(instance: Any): Class<*>? {
        EcarxReflect.load("${EcarxReflect.DIM}\$IProjectScreenInfo")?.let { return it }
        val iface = interfacesOf(instance.javaClass)
            .firstOrNull { it.name != EcarxReflect.DIM && it.simpleName.contains("Dim", ignoreCase = true) }
        if (iface != null) {
            EcarxReflect.load("${iface.name}\$IProjectScreenInfo")?.let { return it }
        }
        return findRequestMethod(instance, null)?.parameterTypes?.firstOrNull()
    }

    private fun findRequestMethod(instance: Any, infoCls: Class<*>?): java.lang.reflect.Method? {
        val candidates = (instance.javaClass.methods.toList() + interfacesOf(instance.javaClass).flatMap { it.methods.toList() })
            .filter { !Modifier.isStatic(it.modifiers) && it.parameterCount == 1 && !it.isSynthetic }
            .distinct()
        fun fits(method: java.lang.reflect.Method): Boolean =
            infoCls == null || method.parameterTypes[0].isAssignableFrom(infoCls)
        return candidates.firstOrNull { it.name.equals("dimProjectionScreenRequest", ignoreCase = true) }?.let { method ->
            if (fits(method)) method else candidates.firstOrNull { it.name.equals("dimProjectionScreenRequest", ignoreCase = true) && fits(it) }
        }
            ?: candidates.firstOrNull { it.name.contains("ProjectionScreenRequest", ignoreCase = true) && fits(it) }
            ?: candidates.firstOrNull { it.name.contains("Projection", ignoreCase = true) && fits(it) }
            ?: candidates.firstOrNull { it.name.equals("dimProjectionScreenRequest", ignoreCase = true) }
    }

    private fun interfacesOf(cls: Class<*>): List<Class<*>> = buildList {
        var current: Class<*>? = cls
        while (current != null) {
            addAll(current.interfaces)
            current = current.superclass
        }
    }

    private fun registerCallback(instance: Any) {
        val callbackCls = EcarxReflect.load("${EcarxReflect.DIM}\$IDimProjectionScreenCallback") ?: return
        val listener = Proxy.newProxyInstance(callbackCls.classLoader, arrayOf(callbackCls)) { proxy, method, args ->
            when {
                method.name.equals("toString", ignoreCase = true) -> "ZeePlayHudProjectionCallback"
                method.name.equals("hashCode", ignoreCase = true) -> System.identityHashCode(proxy)
                method.name.equals("equals", ignoreCase = true) -> false
                else -> {
                    log("projection callback ${method.name} args=${args?.contentToString() ?: "[]"}")
                    defaultValue(method.returnType)
                }
            }
        }
        val register = instance.javaClass.methods.firstOrNull { method ->
            !Modifier.isStatic(method.modifiers) && method.parameterCount == 1 &&
                method.name.contains("ProjectionScreen", ignoreCase = true) &&
                method.name.contains("Callback", ignoreCase = true) &&
                method.parameterTypes[0].isAssignableFrom(callbackCls)
        } ?: return
        runCatching {
            runCatching { register.isAccessible = true }
            register.invoke(instance, listener)
        }
            .onSuccess { callback = listener }
            .onFailure { log("projection callback register failed ${it.javaClass.simpleName}: ${it.message}") }
    }

    private fun defaultValue(type: Class<*>): Any? = when {
        type == Boolean::class.javaPrimitiveType || type == java.lang.Boolean::class.java -> true
        type == Int::class.javaPrimitiveType || type == Integer::class.java -> 0
        type == Long::class.javaPrimitiveType || type == java.lang.Long::class.java -> 0L
        type == Float::class.javaPrimitiveType || type == java.lang.Float::class.java -> 0f
        type == Double::class.javaPrimitiveType || type == java.lang.Double::class.java -> 0.0
        type == Short::class.javaPrimitiveType -> 0.toShort()
        type == Byte::class.javaPrimitiveType -> 0.toByte()
        else -> null
    }

    companion object {
        const val ACTION_START = 65282
        const val ACTION_STOP = 65283
        private const val RETRY_INTERVAL_MS = 1_500L
        private const val HUD_NAV_SETTING = "key_car_settings_hud_navigation"
    }
}
