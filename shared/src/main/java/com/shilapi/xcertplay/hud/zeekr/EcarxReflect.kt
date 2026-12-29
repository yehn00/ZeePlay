package com.shilapi.xcertplay.hud.zeekr

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import java.lang.reflect.Array as JArray
import java.lang.reflect.Constructor
import java.lang.reflect.Executable
import java.lang.reflect.Field
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.util.concurrent.Executor

/**
 * Tolerant reflection helpers for the ECARX adaptapi.
 *
 * The 2026 Zeekr 001 firmware (AI OS 7, build 2026-10-09) keeps the
 * `com.ecarx.xui.adaptapi` class names but no longer exposes the old
 * `create(Context)` factories. Some builds expose a different factory name,
 * take Handler/Looper/Executor/listener parameters, or hand back an object
 * that only becomes usable after `connect()`.
 *
 * This mirrors the factory strategy proven on 2026 7X builds: try every
 * plausible public static factory and constructor, fill parameters we can
 * synthesize (Context, Handler, Looper, Executor, timeout, recording no-op
 * proxy for any callback interface), poll for readiness, and report the real
 * exception from each attempt instead of silently swallowing it.
 */
object EcarxReflect {
    const val CAR = "com.ecarx.xui.adaptapi.car.Car"
    const val ICAR = "com.ecarx.xui.adaptapi.car.ICar"
    const val DIM = "com.ecarx.xui.adaptapi.diminteraction.DimInteraction"

    /** Known DimInteraction providers; older builds also expose the concrete implementation class. */
    val DIM_PROVIDERS = listOf(
        DIM,
        "com.ecarx.xui.adaptapi.diminteraction.DIMInteractionImpl",
        "com.ecarx.xui.adaptapi.diminteraction.DimInteractionImpl",
    )

    data class CreationResult(val instance: Any?, val reason: String)

    private val FACTORY_NAMES = listOf(
        "create",
        "createcar",
        "getinstance",
        "newinstance",
        "createinstance",
        "getcar",
        "getdefault",
        "get",
        "obtain",
        "instance",
        "of",
    )

    private val DIRECT_FACTORY_NAMES = listOf(
        "create",
        "createCar",
        "getInstance",
        "newInstance",
        "createInstance",
        "getCar",
        "getDefault",
        "get",
        "obtain",
        "instance",
        "of",
    )

    private val SINGLETON_FIELDS = setOf("instance", "sinstance", "minstance", "default_instance", "singleton")

    @Volatile private var callbackThread: HandlerThread? = null
    @Volatile private var callbackHandler: Handler? = null

    fun load(name: String): Class<*>? = runCatching { Class.forName(name) }.getOrNull()

    fun exists(name: String): Boolean = load(name) != null

    fun createInstance(
        className: String,
        context: Context,
        ready: ((Any) -> Boolean)? = null,
        waitMs: Long = 0L,
    ): Any? = createInstanceWithResult(className, context, ready, waitMs).instance

    fun createInstance(
        cls: Class<*>,
        context: Context,
        ready: ((Any) -> Boolean)? = null,
        waitMs: Long = 0L,
    ): Any? = createInstanceWithResult(cls, context, ready, waitMs).instance

    fun createInstanceWithResult(
        className: String,
        context: Context,
        ready: ((Any) -> Boolean)? = null,
        waitMs: Long = 0L,
    ): CreationResult {
        val cls = load(className) ?: return CreationResult(null, "class missing")
        return createInstanceWithResult(cls, context, ready, waitMs)
    }

    fun createInstanceWithResult(
        cls: Class<*>,
        context: Context,
        ready: ((Any) -> Boolean)? = null,
        waitMs: Long = 0L,
    ): CreationResult {
        val attempts = ArrayList<String>()
        tryDirectFactories(cls, context, ready, waitMs, attempts)?.let { return it }
        val methods = staticCandidates(cls, attempts)
        for (method in methods) {
            val plans = argumentPlans(method.parameterTypes, context)
            if (plans.isEmpty()) {
                attempts.add("${signature(method)}:unfillable")
                continue
            }
            for (args in plans) {
                val call = when (val first = invokeDetailed(method, null, args)) {
                    is CallResult.Error -> if (looksThreadBound(first.error) && Looper.myLooper() != Looper.getMainLooper()) {
                        invokeOnMain(method, args).let { second -> if (second is CallResult.Error) first else second }
                    } else first
                    else -> first
                }
                when (call) {
                    is CallResult.Null -> attempts.add("${signature(method)}=null")
                    is CallResult.Error -> attempts.add("${signature(method)}!${shortError(call.error)}")
                    is CallResult.Value -> {
                        val settled = awaitReady(call.value, ready, waitMs)
                        return CreationResult(settled.first, "ok:${signature(method)}${if (settled.second) "+ready" else ""}")
                    }
                }
            }
        }
        val fieldValue = staticSingleton(cls)
        if (fieldValue != null) {
            val settled = awaitReady(fieldValue, ready, waitMs)
            return CreationResult(settled.first, "ok:field${if (settled.second) "+ready" else ""}")
        }
        val constructors = constructorCandidates(cls, attempts)
        for (ctor in constructors) {
            val plans = argumentPlans(ctor.parameterTypes, context)
            if (plans.isEmpty()) {
                attempts.add("${ctorSignature(ctor)}:unfillable")
                continue
            }
            for (args in plans) {
                when (val call = invokeDetailed(ctor, null, args)) {
                    is CallResult.Null -> attempts.add("${ctorSignature(ctor)}=null")
                    is CallResult.Error -> attempts.add("${ctorSignature(ctor)}!${shortError(call.error)}")
                    is CallResult.Value -> {
                        val settled = awaitReady(call.value, ready, waitMs)
                        return CreationResult(settled.first, "ok:${ctorSignature(ctor)}${if (settled.second) "+ready" else ""}")
                    }
                }
            }
        }
        if (attempts.isEmpty()) attempts.add("no_factory_or_ctor")
        val reason = attempts.distinct().joinToString(";").take(1200)
        return CreationResult(null, reason)
    }

    /** Creates DimInteraction, trying the public class first and known concrete providers second. */
    fun createDimWithResult(
        context: Context,
        ready: ((Any) -> Boolean)? = null,
        waitMs: Long = 0L,
    ): CreationResult {
        val reasons = ArrayList<String>()
        for (name in DIM_PROVIDERS) {
            val cls = load(name)
            val label = name.substringAfterLast('.')
            if (cls == null) {
                reasons.add("$label:class_missing")
                continue
            }
            val result = createInstanceWithResult(cls, context, ready, waitMs)
            if (result.instance != null) return result
            reasons.add("$label:${result.reason}")
        }
        return CreationResult(null, reasons.joinToString(" | ").take(1200))
    }

    fun createDim(
        context: Context,
        ready: ((Any) -> Boolean)? = null,
        waitMs: Long = 0L,
    ): Any? = createDimWithResult(context, ready, waitMs).instance

    /**
     * Tries the known ECARX factory signatures directly before enumerating every method.
     * Newer vendor classes can reference optional types that are absent on the head unit;
     * `Class.getMethods()` then fails to resolve the whole class while `getMethod("create", Context)`
     * still works (the shipped ZCarPlay client calls it exactly this way).
     */
    private fun tryDirectFactories(
        cls: Class<*>,
        context: Context,
        ready: ((Any) -> Boolean)?,
        waitMs: Long,
        attempts: MutableList<String>,
    ): CreationResult? {
        val contextType = Context::class.java
        val handlerType = Handler::class.java
        val looperType = Looper::class.java
        val signatures = listOf(
            arrayOf<Class<*>>(contextType),
            emptyArray<Class<*>>(),
            arrayOf<Class<*>>(contextType, handlerType),
            arrayOf<Class<*>>(contextType, looperType),
        )
        val env = mainEnv()
        for (name in DIRECT_FACTORY_NAMES) {
            for (types in signatures) {
                val method = directFactoryMethod(cls, name, types) ?: continue
                val args = buildArgs(types, context, env, 0) ?: continue
                when (val call = invokeDetailed(method, null, args)) {
                    is CallResult.Null -> attempts.add("${signature(method)}=null")
                    is CallResult.Error -> attempts.add("${signature(method)}!${shortError(call.error)}")
                    is CallResult.Value -> {
                        val settled = awaitReady(call.value, ready, waitMs)
                        return CreationResult(settled.first, "ok:${signature(method)}${if (settled.second) "+ready" else ""}")
                    }
                }
            }
        }
        return null
    }

    private fun directFactoryMethod(cls: Class<*>, name: String, types: Array<Class<*>>): Method? {
        val method = runCatching { cls.getMethod(name, *types) }.getOrNull()
            ?: runCatching { cls.getDeclaredMethod(name, *types) }.getOrNull()
            ?: return null
        if (!Modifier.isStatic(method.modifiers) || method.isSynthetic) return null
        if (method.returnType.isPrimitive || method.returnType == Void.TYPE || method.returnType == String::class.java) {
            return null
        }
        return method
    }

    private fun staticCandidates(cls: Class<*>, attempts: MutableList<String>): List<Method> {
        val all = LinkedHashSet<Method>()
        runCatching { all.addAll(cls.methods.toList()) }.onFailure { attempts.add("methods!${shortError(it)}") }
        runCatching { all.addAll(cls.declaredMethods.toList()) }.onFailure { attempts.add("declared!${shortError(it)}") }
        return all
            .filter { method ->
                Modifier.isStatic(method.modifiers) && !method.isSynthetic &&
                    method.parameterCount <= 4 &&
                    !method.returnType.isPrimitive && method.returnType != Void.TYPE &&
                    method.returnType != String::class.java
            }
            .sortedWith(
                compareBy<Method>(
                    { rank(cls, it) },
                    { it.parameterCount },
                    { it.name.lowercase() },
                ).thenBy { signature(it) },
            )
            .take(28)
    }

    private fun rank(cls: Class<*>, method: Method): Int {
        val lower = method.name.lowercase()
        val returnType = method.returnType
        return when {
            lower == "create" -> 0
            lower in FACTORY_NAMES -> 1 + FACTORY_NAMES.indexOf(lower)
            lower.startsWith("create") || lower.contains("instance") || lower.contains("factory") -> 20
            cls.isAssignableFrom(returnType) || returnType.isAssignableFrom(cls) || returnType.isInterface -> 30
            else -> 50
        }
    }

    private fun constructorCandidates(cls: Class<*>, attempts: MutableList<String>): List<Constructor<*>> {
        val all = try {
            cls.constructors.toList() + runCatching { cls.declaredConstructors.toList() }.getOrDefault(emptyList())
        } catch (error: Throwable) {
            attempts.add("ctors!${shortError(error)}")
            emptyList()
        }
        return all.filter { !it.isSynthetic && it.parameterCount <= 4 }
            .distinct()
            .sortedBy { it.parameterCount }
    }

    private fun staticSingleton(cls: Class<*>): Any? {
        val fields: List<Field> = runCatching { cls.declaredFields.toList() }.getOrDefault(emptyList())
        for (field in fields) {
            if (!Modifier.isStatic(field.modifiers)) continue
            val lower = field.name.lowercase()
            val nameLooksRight = lower in SINGLETON_FIELDS || lower.contains("instance")
            if (!nameLooksRight) continue
            val value = runCatching {
                runCatching { field.isAccessible = true }
                field.get(null)
            }.getOrNull() ?: continue
            if (cls.isAssignableFrom(value.javaClass) || value.javaClass.interfaces.any { it.name == cls.name }) {
                return value
            }
            // Factories can return the public interface instead of the concrete class.
            if (field.type.isInterface && field.type.isAssignableFrom(value.javaClass)) return value
        }
        return null
    }

    private sealed class CallResult {
        class Value(val value: Any) : CallResult()
        object Null : CallResult()
        class Error(val error: Throwable) : CallResult()
    }

    private fun invokeDetailed(executable: Executable, target: Any?, args: Array<Any?>): CallResult {
        val result = runCatching {
            runCatching { executable.isAccessible = true }
            if (executable is Method) executable.invoke(target, *args) else (executable as Constructor<*>).newInstance(*args)
        }
        return result.fold(
            onSuccess = { value -> if (value == null) CallResult.Null else CallResult.Value(value) },
            onFailure = { error -> CallResult.Error(unwrap(error)) },
        )
    }

    private fun looksThreadBound(error: Throwable): Boolean {
        val text = (error.message ?: "") + " " + error.javaClass.simpleName
        return text.contains("looper", ignoreCase = true) ||
            text.contains("thread", ignoreCase = true) ||
            text.contains("main", ignoreCase = true)
    }

    private fun invokeOnMain(method: Method, args: Array<Any?>): CallResult {
        val latch = java.util.concurrent.CountDownLatch(1)
        var outcome: CallResult = CallResult.Error(IllegalStateException("main thread timeout"))
        val posted = runCatching {
            Handler(Looper.getMainLooper()).post {
                outcome = invokeDetailed(method, null, args)
                latch.countDown()
            }
        }.isSuccess
        if (posted) runCatching { latch.await(800, java.util.concurrent.TimeUnit.MILLISECONDS) }
        return outcome
    }

    private fun unwrap(error: Throwable): Throwable {
        var current = error
        while (current is InvocationTargetException && current.cause != null) current = current.cause!!
        return current
    }

    private fun shortError(error: Throwable): String {
        val msg = error.message?.replace('\n', ' ')?.trim()?.take(36)
        return error.javaClass.simpleName + if (msg.isNullOrEmpty()) "" else ":$msg"
    }

    private fun awaitReady(instance: Any, ready: ((Any) -> Boolean)?, waitMs: Long): Pair<Any, Boolean> {
        if (ready == null) return instance to true
        if (runCatching { ready(instance) }.getOrDefault(false)) return instance to true
        val connect = findZeroArg(instance, listOf("connect", "bind", "init"))
        runCatching { runCatching { connect?.isAccessible = true }; connect?.invoke(instance) }
        if (waitMs <= 0L) return instance to false
        val deadline = System.nanoTime() + waitMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (runCatching { ready(instance) }.getOrDefault(false)) return instance to true
            try {
                Thread.sleep(READY_POLL_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        return instance to runCatching { ready(instance) }.getOrDefault(false)
    }

    private fun findZeroArg(target: Any, names: List<String>): Method? {
        val methods = runCatching { target.javaClass.methods.toList() }.getOrDefault(emptyList())
        for (name in names) {
            methods.firstOrNull {
                !Modifier.isStatic(it.modifiers) && it.parameterCount == 0 && it.name.equals(name, ignoreCase = true)
            }?.let { return it }
        }
        return null
    }

    /** Invokes a zero-argument instance method by exact name, then by a name substring. */
    fun invokeZeroArg(target: Any, names: List<String>): Any? {
        val methods = allInstanceMethods(target)
            .filter { !Modifier.isStatic(it.modifiers) && it.parameterCount == 0 && !it.isSynthetic }
        for (name in names) {
            val exact = methods.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: continue
            invokeQuietly(exact, target)?.let { return it }
        }
        for (name in names) {
            for (method in methods) {
                if (!method.name.contains(name, ignoreCase = true)) continue
                invokeQuietly(method, target)?.let { return it }
            }
        }
        // Obfuscated vendor builds may rename the getter but keep the public return type.
        for (name in names) {
            for (method in methods) {
                if (!method.returnType.name.contains(name, ignoreCase = true)) continue
                invokeQuietly(method, target)?.let { return it }
            }
        }
        return null
    }

    /** Invokes the first instance method matching one of [names] with values built for its parameters. */
    fun invokeNamed(target: Any, names: List<String>, context: Context? = null): Any? {
        val methods = allInstanceMethods(target)
            .filter { !Modifier.isStatic(it.modifiers) && !it.isSynthetic }
        val ordered = methods.filter { method -> names.any { method.name.equals(it, ignoreCase = true) } }
            .sortedBy { it.parameterCount }
        for (method in ordered) {
            if (method.parameterCount == 0) {
                invokeQuietly(method, target)?.let { return it }
                continue
            }
            for (args in argumentPlans(method.parameterTypes, context)) {
                invokeQuietly(method, target, *args)?.let { return it }
            }
        }
        return null
    }

    private fun invokeQuietly(method: Method, target: Any?, vararg args: Any?): Any? = runCatching {
        runCatching { method.isAccessible = true }
        method.invoke(target, *args)
    }.getOrNull()

    private fun allInstanceMethods(target: Any): List<Method> {
        val cls = target.javaClass
        val out = LinkedHashSet<Method>()
        runCatching { out.addAll(cls.methods.toList()) }
        var current: Class<*>? = cls
        while (current != null) {
            runCatching { out.addAll(current.interfaces.flatMap { it.methods.toList() }) }
            current = current.superclass
        }
        return out.toList()
    }

    private class EnvPlan(
        val handler: () -> Handler,
        val looper: () -> Looper,
        val executor: () -> Executor,
    )

    private fun mainEnv(): EnvPlan {
        val handler by lazy { Handler(Looper.getMainLooper()) }
        return EnvPlan({ handler }, { Looper.getMainLooper() }, { Executor { r -> handler.post(r) } })
    }

    private fun callbackEnv(): EnvPlan {
        val handler by lazy { callbackHandler() }
        return EnvPlan({ handler }, { handler.looper }, { Executor { r -> handler.post(r) } })
    }

    private fun currentEnv(): EnvPlan? {
        val looper = Looper.myLooper() ?: return null
        val handler by lazy { Handler(looper) }
        return EnvPlan({ handler }, { looper }, { Executor { r -> handler.post(r) } })
    }

    private fun callbackHandler(): Handler {
        callbackHandler?.let { return it }
        synchronized(this) {
            callbackHandler?.let { return it }
            val thread = HandlerThread("ecarx-reflect-callback").apply {
                isDaemon = true
                start()
            }
            callbackThread = thread
            val handler = Handler(thread.looper)
            callbackHandler = handler
            return handler
        }
    }

    private fun needsEnv(types: Array<Class<*>>): Boolean = types.any {
        it == Handler::class.java || it == Looper::class.java || it == Executor::class.java
    }

    private fun argumentPlans(types: Array<Class<*>>, context: Context?): List<Array<Any?>> {
        if (types.isEmpty()) return listOf(arrayOf())
        val envs: List<EnvPlan> = if (!needsEnv(types)) {
            listOf(mainEnv())
        } else {
            val list = ArrayList<EnvPlan>(3)
            list.add(mainEnv())
            list.add(callbackEnv())
            val current = currentEnv()
            if (current != null) list.add(current)
            list
        }
        val variantSensitive = types.any {
            it == String::class.java || it == CharSequence::class.java ||
                it == Int::class.javaPrimitiveType || it == Integer::class.java ||
                it == Boolean::class.javaPrimitiveType || it == java.lang.Boolean::class.java
        }
        val variants = if (variantSensitive) 0..1 else 0..0
        val plans = ArrayList<Array<Any?>>(4)
        for (env in envs) {
            for (variant in variants) {
                val args = buildArgs(types, context, env, variant) ?: continue
                if (plans.none { it.contentDeepEquals(args) }) plans.add(args)
            }
        }
        return plans
    }

    private fun buildArgs(types: Array<Class<*>>, context: Context?, env: EnvPlan, variant: Int): Array<Any?>? {
        val args = arrayOfNulls<Any?>(types.size)
        for (i in types.indices) {
            val type = types[i]
            args[i] = when {
                context != null && type.isInstance(context) -> context
                type == Context::class.java || type == android.app.Application::class.java -> context
                type == Handler::class.java -> env.handler()
                type == Looper::class.java -> env.looper()
                type == Executor::class.java -> env.executor()
                type == String::class.java || type == CharSequence::class.java ->
                    if (variant == 0) context?.packageName.orEmpty() else ""
                type == Int::class.javaPrimitiveType || type == Integer::class.java ->
                    if (variant == 1) 1 else 0
                type == Long::class.javaPrimitiveType || type == java.lang.Long::class.java -> 5_000L
                type == Boolean::class.javaPrimitiveType || type == java.lang.Boolean::class.java ->
                    variant == 1
                type == Float::class.javaPrimitiveType || type == java.lang.Float::class.java -> 0f
                type == Double::class.javaPrimitiveType || type == java.lang.Double::class.java -> 0.0
                type == Short::class.javaPrimitiveType || type == java.lang.Short::class.java -> 0.toShort()
                type == Byte::class.javaPrimitiveType || type == java.lang.Byte::class.java -> 0.toByte()
                type == Char::class.javaPrimitiveType || type == Character::class.java -> '\u0000'
                type == ByteArray::class.java -> ByteArray(0)
                type == Bundle::class.java -> Bundle()
                type.isArray -> JArray.newInstance(type.componentType ?: Any::class.java, 0)
                List::class.java.isAssignableFrom(type) -> emptyList<Any>()
                Set::class.java.isAssignableFrom(type) -> emptySet<Any>()
                Map::class.java.isAssignableFrom(type) -> emptyMap<Any, Any>()
                type.isInterface -> interfaceStub(type)
                else -> null
            }
        }
        return args
    }

    private fun interfaceStub(type: Class<*>): Any? = runCatching {
        Proxy.newProxyInstance(
            type.classLoader ?: EcarxReflect::class.java.classLoader,
            arrayOf(type),
        ) { proxy, method, args ->
            when {
                method.name == "toString" -> "EcarxStub(${type.simpleName})"
                method.name == "hashCode" -> System.identityHashCode(proxy)
                method.name == "equals" -> proxy === args?.firstOrNull()
                else -> defaultReturn(method.returnType)
            }
        }
    }.getOrNull()

    private fun defaultReturn(type: Class<*>): Any? = when {
        type == Boolean::class.javaPrimitiveType || type == java.lang.Boolean::class.java -> false
        type == Int::class.javaPrimitiveType || type == Integer::class.java -> 0
        type == Short::class.javaPrimitiveType || type == java.lang.Short::class.java -> 0.toShort()
        type == Byte::class.javaPrimitiveType || type == java.lang.Byte::class.java -> 0.toByte()
        type == Char::class.javaPrimitiveType || type == Character::class.java -> '\u0000'
        type == Long::class.javaPrimitiveType || type == java.lang.Long::class.java -> 0L
        type == Float::class.javaPrimitiveType || type == java.lang.Float::class.java -> 0f
        type == Double::class.javaPrimitiveType || type == java.lang.Double::class.java -> 0.0
        type == String::class.java || type == CharSequence::class.java -> ""
        else -> null
    }

    /** Complete list of static factory signatures, for diagnostics. */
    fun factorySummary(cls: Class<*>): String =
        runCatching { cls.methods.toList() }.getOrDefault(emptyList())
            .filter {
                Modifier.isStatic(it.modifiers) && !it.isSynthetic &&
                    it.returnType != Void.TYPE && !it.returnType.isPrimitive &&
                    it.returnType != String::class.java
            }
            .sortedBy { rank(cls, it) }
            .map(::signature)
            .distinct()
            .joinToString(",")

    /** Complete list of constructor signatures, for diagnostics. */
    fun constructorSummary(cls: Class<*>): String {
        val all = LinkedHashSet<Constructor<*>>()
        runCatching { all.addAll(cls.constructors.toList()) }
        runCatching { all.addAll(cls.declaredConstructors.toList()) }
        return all.filter { !it.isSynthetic }
            .sortedBy { it.parameterCount }
            .map(::ctorSignature)
            .distinct()
            .joinToString(",")
    }

    /** Full API surface for diagnostics, including factories, constructors and all method names. */
    fun apiSummary(cls: Class<*>): String {
        val errs = ArrayList<String>()
        val all = LinkedHashSet<Method>()
        runCatching { all.addAll(cls.methods.toList()) }.onFailure { errs.add("methods!${shortError(it)}") }
        runCatching { all.addAll(cls.declaredMethods.toList()) }.onFailure { errs.add("declared!${shortError(it)}") }
        val methods = all.filter { it.declaringClass != Any::class.java && !it.isSynthetic }
        val statics = methods.filter { Modifier.isStatic(it.modifiers) }.map(::signature).distinct()
        val constructors = constructorSummary(cls).split(",").filter { it.isNotBlank() }
        val names = methods.map { it.name }.distinct().sorted()
        val errSuffix = if (errs.isEmpty()) "" else " e=[${errs.joinToString(",")}]"
        return "${cls.simpleName}[n=${methods.size} f=[${statics.joinToString(",")}] " +
            "c=[${constructors.joinToString(",")}] m=[${names.joinToString(",")}]$errSuffix]"
    }

    /** Read-only dump of ECARX provider classes, factories, constructors, and linkage errors. */
    fun providerSurfaceSummary(): String = (listOf(CAR) + DIM_PROVIDERS).joinToString(" ; ") { name ->
        val label = name.substringAfterLast('.')
        try {
            val cls = Class.forName(name, false, EcarxReflect::class.java.classLoader)
            apiSummary(cls)
        } catch (error: Throwable) {
            "$label[load!${shortError(error)}]"
        }
    }

    /** Ultra-compact, QR-friendly summary: factories, constructors, projection methods, and errors only. */
    fun compactProviderSummary(): String = (listOf(CAR) + DIM_PROVIDERS).joinToString(";") { name ->
        val label = when (name) {
            CAR -> "Car"
            DIM -> "Dim"
            else -> name.substringAfterLast('.')
                .replace("DIMInteractionImpl", "DIMImpl")
                .replace("DimInteractionImpl", "DimImpl")
        }
        val cls = try {
            Class.forName(name, false, EcarxReflect::class.java.classLoader)
        } catch (error: Throwable) {
            return@joinToString "$label!${compactErr(error)}"
        }
        val errs = ArrayList<String>()
        val all = LinkedHashSet<Method>()
        runCatching { all.addAll(cls.methods.toList()) }.onFailure { errs.add("m:${compactErr(it)}") }
        runCatching { all.addAll(cls.declaredMethods.toList()) }.onFailure { errs.add("d:${compactErr(it)}") }
        val methods = all.filter { it.declaringClass != Any::class.java && !it.isSynthetic }
        val statics = methods.filter { Modifier.isStatic(it.modifiers) }
            .map(::signature).distinct().take(4).joinToString(",")
        val ctors = constructorSummary(cls).split(",").filter { it.isNotBlank() }.take(3).joinToString(",")
        val proj = methods.map { it.name }.filter {
            val l = it.lowercase()
            "proj" in l || "hud" in l || "screen" in l
        }.distinct().take(4).joinToString(",")
        val parts = ArrayList<String>(4)
        if (statics.isNotEmpty()) parts.add("f=$statics")
        if (ctors.isNotEmpty()) parts.add("c=$ctors")
        if (proj.isNotEmpty()) parts.add("p=$proj")
        if (errs.isNotEmpty()) parts.add("e=${errs.joinToString(",")}")
        if (parts.isEmpty()) "$label[n=${methods.size}]" else "$label[${parts.joinToString("|")}]"
    }

    private fun compactErr(error: Throwable): String = when (error) {
        is NoSuchMethodException -> "NSME"
        is NoClassDefFoundError -> "NCDFE:${error.message?.substringAfterLast('.')?.take(24) ?: "?"}"
        is ClassNotFoundException -> "CNFE"
        is SecurityException -> "SE"
        else -> error.javaClass.simpleName.take(16)
    }

    private fun signature(method: Method): String =
        method.name + method.parameterTypes.joinToString(",", "(", ")") { shortType(it) }

    private fun ctorSignature(ctor: Constructor<*>): String =
        "new " + ctor.parameterTypes.joinToString(",", "(", ")") { shortType(it) }

    private fun shortType(type: Class<*>): String = when (type) {
        Context::class.java -> "Ctx"
        android.app.Application::class.java -> "App"
        Handler::class.java -> "Handler"
        Looper::class.java -> "Looper"
        Executor::class.java -> "Executor"
        else -> type.simpleName
    }

    private const val READY_POLL_MS = 100L
}
