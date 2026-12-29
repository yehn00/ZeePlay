package com.shilapi.xcertplay

import android.content.Context
import android.os.Bundle
import com.shilapi.xcertplay.hud.zeekr.EcarxReflect
import java.lang.reflect.Array as RArray
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy

private const val CAR_READY_WAIT_MS = 4_000L
private const val DIM_READY_WAIT_MS = 3_000L

internal fun unwrapEcarxCause(error: Throwable): Throwable {
    var current: Throwable = error
    while (current is InvocationTargetException && current.cause != null) {
        current = current.cause!!
    }
    return current
}

internal fun describeEcarxFailure(error: Throwable): String {
    val root = unwrapEcarxCause(error)
    val msg = root.message?.replace('\n', ' ')?.trim()?.take(200)
    return if (msg.isNullOrEmpty()) root.javaClass.simpleName else "${root.javaClass.simpleName}: $msg"
}

internal interface EcarxGuidanceGateway {
    fun createCar(): Any?
    fun getICarFunction(car: Any): Any?
    fun disconnectCar(car: Any)
    fun setBytesFunctionValue(fn: Any, funcId: Int, zone: Int, bytes: ByteArray): Any?
    fun isFunctionSupported(fn: Any, funcId: Int, zone: Int): Boolean?
    fun invalidateCache() {}
}

internal interface EcarxDimGateway {
    interface NaviHandle {
        fun notifyTbtStarted()
        fun notifyTbtStopped()
        fun updateNavigationInfo(turnId: Int, distMeters: Long, road: String)
    }

    fun createDim(onConnected: () -> Unit, onDisconnected: () -> Unit): Any?
    fun getNaviInteraction(dim: Any): NaviHandle?
    fun disconnectDim(dim: Any)
}

internal class ReflectionEcarxGuidanceGateway(
    private val appContext: Context,
) : EcarxGuidanceGateway {
    private var cachedFnClass: Class<*>? = null
    private var cachedSetBytesMethod: Method? = null
    private var cachedSupportClass: Class<*>? = null
    private var cachedSupportMethod2: Method? = null
    private var cachedSupportMethod1: Method? = null

    override fun createCar(): Any? {
        val carCls = EcarxReflect.load(EcarxReflect.CAR)
            ?: throw ClassNotFoundException(EcarxReflect.CAR)
        val result = EcarxReflect.createInstanceWithResult(
            carCls,
            appContext,
            ready = { car ->
                getICarFunction(car) != null ||
                    EcarxReflect.invokeZeroArg(car, listOf("getSensorManager", "SensorManager", "Sensor")) != null
            },
            waitMs = CAR_READY_WAIT_MS,
        )
        return result.instance
            ?: throw NoSuchMethodException("${EcarxReflect.CAR}:${result.reason}")
    }

    override fun getICarFunction(car: Any): Any? {
        val names = listOf("getICarFunction", "ICarFunction", "getCarFunction")
        EcarxReflect.invokeZeroArg(car, names)?.let { return it }
        val icar = EcarxReflect.load(EcarxReflect.ICAR)
        if (icar != null && icar.isInstance(car)) {
            val method = icar.methods.firstOrNull { m ->
                m.parameterCount == 0 && names.any { m.name.equals(it, ignoreCase = true) }
            } ?: icar.methods.firstOrNull { m ->
                m.parameterCount == 0 && names.any { m.name.contains(it, ignoreCase = true) }
            }
            if (method != null) runCatching { method.invoke(car) }.getOrNull()?.let { return it }
        }
        return null
    }

    override fun disconnectCar(car: Any) {
        runCatching {
            val connectable = EcarxReflect.load("com.ecarx.xui.adaptapi.binder.IConnectable")
            if (connectable != null && connectable.isInstance(car)) {
                EcarxReflect.invokeZeroArg(car, listOf("disconnect", "release", "close"))?.let { return }
            }
            EcarxReflect.invokeZeroArg(car, listOf("disconnect", "release", "close"))
            return
        }
        car.javaClass.getMethod("disconnect").invoke(car)
    }

    override fun setBytesFunctionValue(fn: Any, funcId: Int, zone: Int, bytes: ByteArray): Any? {
        val cls = fn.javaClass
        val cached = cachedSetBytesMethod?.takeIf { cachedFnClass === cls }
        val method = cached ?: run {
            val methods = cls.methods.filter { !Modifier.isStatic(it.modifiers) && !it.isSynthetic }
            val exact = runCatching {
                cls.getMethod(
                    "setBytesFunctionValue",
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    ByteArray::class.java,
                )
            }.getOrNull()
            exact
                ?: methods.firstOrNull { m ->
                    m.parameterCount == 3 && m.takesTwoInts() && m.parameterTypes[2] == ByteArray::class.java
                }
                ?: methods.firstOrNull { m ->
                    m.parameterCount == 2 && m.takesIntAt(0) && m.parameterTypes[1] == ByteArray::class.java
                }
                ?: throw NoSuchMethodException(
                    "${cls.name}.setBytesFunctionValue(Int,Int,ByteArray) not found; " +
                        "methods=${methods.map { it.name }.distinct().sorted().take(20)}"
                )
        }
        cachedFnClass = cls
        cachedSetBytesMethod = method
        return if (method.parameterCount == 2) method.invoke(fn, funcId, bytes)
        else method.invoke(fn, funcId, zone, bytes)
    }

    override fun isFunctionSupported(fn: Any, funcId: Int, zone: Int): Boolean? {
        val cls = fn.javaClass
        if (cachedSupportClass !== cls) {
            cachedSupportClass = cls
            cachedSupportMethod2 = runCatching {
                cls.getMethod("isFunctionSupported", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            }.getOrNull() ?: cls.methods.firstOrNull { m ->
                m.parameterCount == 2 && m.takesTwoInts() && "FunctionSupported" in m.name
            }
            cachedSupportMethod1 = runCatching {
                cls.getMethod("isFunctionSupported", Int::class.javaPrimitiveType)
            }.getOrNull() ?: cls.methods.firstOrNull { m ->
                m.parameterCount == 1 && m.takesIntAt(0) && "FunctionSupported" in m.name
            }
        }
        val raw = cachedSupportMethod2?.let { m ->
            runCatching { m.invoke(fn, funcId, zone) }.getOrNull()
        } ?: cachedSupportMethod1?.let { m ->
            runCatching { m.invoke(fn, funcId) }.getOrNull()
        } ?: return null
        return when (raw) {
            is Boolean -> raw
            is Enum<*> -> raw.name == "SUPPORTED" || raw.name == "ACTIVE"
            is Number -> raw.toInt() == 1 || raw.toInt() == 0 && false
            else -> null
        }
    }

    private fun Method.takesIntAt(index: Int): Boolean {
        val t = parameterTypes[index]
        return t == Int::class.javaPrimitiveType || t == Integer::class.java
    }

    private fun Method.takesTwoInts(): Boolean = takesIntAt(0) && takesIntAt(1)

    override fun invalidateCache() {
        cachedFnClass = null
        cachedSetBytesMethod = null
        cachedSupportClass = null
        cachedSupportMethod2 = null
        cachedSupportMethod1 = null
    }
}

internal class ReflectionEcarxDimGateway(
    private val appContext: Context,
) : EcarxDimGateway {
    override fun createDim(onConnected: () -> Unit, onDisconnected: () -> Unit): Any? {
        val result = EcarxReflect.createDimWithResult(
            appContext,
            ready = { dim -> EcarxReflect.invokeZeroArg(dim, listOf("getNaviInteraction", "NaviInteraction")) != null },
            waitMs = DIM_READY_WAIT_MS,
        )
        val instance = result.instance
            ?: throw NoSuchMethodException("${EcarxReflect.DIM}:${result.reason}")
        val watcherCls = resolveConnectWatcher(instance.javaClass)
        if (watcherCls != null) {
            val watcher = Proxy.newProxyInstance(watcherCls.classLoader, arrayOf(watcherCls)) { proxy, method, args ->
                when {
                    method.name.equals("toString", ignoreCase = true) -> "ZeekrEcarxConnectWatcher"
                    method.name.equals("hashCode", ignoreCase = true) -> System.identityHashCode(proxy)
                    method.name.equals("equals", ignoreCase = true) -> proxy === args?.getOrNull(0)
                    method.name.contains("disconnect", ignoreCase = true) -> {
                        onDisconnected()
                        defaultFor(method.returnType)
                    }
                    method.name.contains("connect", ignoreCase = true) -> {
                        val state = args?.firstOrNull() as? Number
                        if (state != null && state.toInt() == 0) onDisconnected() else onConnected()
                        defaultFor(method.returnType)
                    }
                    else -> defaultFor(method.returnType)
                }
            }
            val register = instance.javaClass.methods.firstOrNull { m ->
                !Modifier.isStatic(m.modifiers) && m.parameterCount == 1 &&
                    m.name.contains("Watcher", ignoreCase = true) &&
                    m.parameterTypes[0].isAssignableFrom(watcherCls)
            } ?: EcarxReflect.load("com.ecarx.xui.adaptapi.binder.IConnectable")?.methods?.firstOrNull { m ->
                !Modifier.isStatic(m.modifiers) && m.parameterCount == 1 &&
                    m.name.contains("Watcher", ignoreCase = true) &&
                    m.parameterTypes[0].isAssignableFrom(watcherCls)
            }
            runCatching { register?.invoke(instance, watcher) }
        }
        // Newer adaptapi builds may connect inside create(); if not, connect() is optional.
        if (EcarxReflect.invokeZeroArg(instance, listOf("getNaviInteraction", "NaviInteraction")) == null) {
            runCatching {
                instance.javaClass.methods.firstOrNull { m ->
                    !Modifier.isStatic(m.modifiers) && m.parameterCount == 0 &&
                        m.name.equals("connect", ignoreCase = true)
                }?.let { method ->
                    runCatching { method.isAccessible = true }
                    method.invoke(instance)
                }
            }
        }
        return instance
    }

    private fun resolveConnectWatcher(dimCls: Class<*>): Class<*>? {
        EcarxReflect.load("com.ecarx.xui.adaptapi.binder.IConnectable\$IConnectWatcher")?.let { return it }
        val direct = dimCls.methods.firstOrNull { m ->
            !Modifier.isStatic(m.modifiers) && m.parameterCount == 1 &&
                m.name.contains("Watcher", ignoreCase = true) && m.parameterTypes[0].isInterface
        }?.parameterTypes?.get(0)
        if (direct != null) return direct
        return dimCls.classes.firstOrNull { nested ->
            nested.isInterface && nested.simpleName.contains("Watcher", ignoreCase = true)
        }
    }

    override fun getNaviInteraction(dim: Any): EcarxDimGateway.NaviHandle? {
        val n = EcarxReflect.invokeZeroArg(dim, listOf("getNaviInteraction", "NaviInteraction")) ?: return null
        val naviCls = EcarxReflect.load("com.ecarx.xui.adaptapi.diminteraction.INaviInteraction")
        val naviMethods = (naviCls?.methods?.toList().orEmpty() + n.javaClass.methods.toList()).distinct()
        val mUpdateNavInfo = naviMethods.firstOrNull { m ->
            m.name.equals("updateNavigationInfo", ignoreCase = true) && m.parameterCount == 1
        } ?: naviMethods.firstOrNull { m ->
            m.parameterCount == 1 && m.name.contains("NavigationInfo", ignoreCase = true)
        } ?: naviMethods.firstOrNull { m ->
            m.parameterCount == 1 && m.parameterTypes[0].name.contains("NavigationInfo", ignoreCase = true)
        } ?: naviMethods.firstOrNull { m ->
            m.parameterCount == 3 && m.takesIntAt(0) && m.parameterTypes[1].let { it == Long::class.javaPrimitiveType || it == java.lang.Long::class.java } &&
                m.parameterTypes[2] == String::class.java
        }
        val mTbtStart = findNaviMethod(naviMethods, listOf("notifyTurnByTurnStarted"), listOf("tbtstart", "turnbystart", "turnbystarted"))
        val mTbtStop = findNaviMethod(naviMethods, listOf("notifyTurnByTurnStopped"), listOf("tbtstop", "turnbystop", "turnbystopped"))
        val infoParamType = mUpdateNavInfo?.takeIf { it.parameterCount == 1 }?.parameterTypes?.get(0)
            ?: EcarxReflect.load("com.ecarx.xui.adaptapi.diminteraction.INaviInteraction\$INavigationInfo")
        return object : EcarxDimGateway.NaviHandle {
            override fun notifyTbtStarted() {
                val method = mTbtStart
                    ?: throw NoSuchMethodException("INaviInteraction.notifyTurnByTurnStarted not found")
                method.invoke(n)
            }

            override fun notifyTbtStopped() {
                val method = mTbtStop
                    ?: throw NoSuchMethodException("INaviInteraction.notifyTurnByTurnStopped not found")
                method.invoke(n)
            }

            override fun updateNavigationInfo(turnId: Int, distMeters: Long, road: String) {
                val method = mUpdateNavInfo
                    ?: throw NoSuchMethodException("INaviInteraction.updateNavigationInfo not found")
                if (method.parameterCount == 3) {
                    method.invoke(n, turnId, distMeters, road)
                    return
                }
                val infoCls = infoParamType
                    ?: throw ClassNotFoundException("INaviInteraction\$INavigationInfo")
                val info = Proxy.newProxyInstance(infoCls.classLoader, arrayOf(infoCls)) { proxy, m, args ->
                    if (m.declaringClass == Any::class.java) {
                        return@newProxyInstance when (m.name) {
                            "hashCode" -> System.identityHashCode(proxy)
                            "equals" -> proxy === args?.getOrNull(0)
                            "toString" -> "ZeekrNavInfo(turnId=$turnId)"
                            else -> null
                        }
                    }
                    when (m.name) {
                        "getNavigationTurnId" -> turnId
                        "getNavigationTurnSVG" -> ""
                        "getNextGuidancePointName" -> road
                        "getDistanceToNextGuidancePoint" -> distMeters
                        "getNavigationStatus" -> 0 // stock leaves naviStatus at 0
                        else -> defaultFor(m.returnType)
                    }
                }
                method.invoke(n, info)
            }
        }
    }

    private fun findNaviMethod(methods: List<Method>, names: List<String>, contains: List<String>): Method? {
        for (name in names) {
            methods.firstOrNull { it.name.equals(name, ignoreCase = true) && it.parameterCount == 0 }?.let { return it }
        }
        return methods.firstOrNull { m ->
            m.parameterCount == 0 && contains.any { key ->
                m.name.lowercase().replace("_", "").contains(key)
            }
        }
    }

    private fun Method.takesIntAt(index: Int): Boolean {
        val t = parameterTypes[index]
        return t == Int::class.javaPrimitiveType || t == Integer::class.java
    }

    override fun disconnectDim(dim: Any) {
        if (EcarxReflect.invokeZeroArg(dim, listOf("disconnect", "release", "close")) != null) return
        dim.javaClass.getMethod("disconnect").invoke(dim)
    }

    private fun defaultFor(t: Class<*>): Any? = when {
        t == java.lang.Boolean.TYPE -> false
        t == java.lang.Integer.TYPE || t == java.lang.Short.TYPE ||
            t == java.lang.Byte.TYPE || t == Character.TYPE -> 0
        t == java.lang.Long.TYPE -> 0L
        t == java.lang.Float.TYPE -> 0f
        t == java.lang.Double.TYPE -> 0.0
        t == String::class.java -> ""
        t == Bundle::class.java -> Bundle()
        t.isArray -> RArray.newInstance(t.componentType ?: Any::class.java, 0)
        else -> null
    }
}
