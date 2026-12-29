package com.shilapi.xcertplay

import java.lang.reflect.Modifier
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One-shot, strictly read-only reflection diagnostics for ECARX adaptapi classes.
 * Never writes to ICarFunction or DimInteraction, and never opens a stray Car connection.
 */
internal object ZeekrEcarxDiagnostics {
    private val metadataDumped = AtomicBoolean(false)
    private val functionSupportProbed = AtomicBoolean(false)
    private val FILTER = Regex("(?i)(navi|hud|tla|guidance|dim|project|connect|function|byte|support|create|instance)")

    fun dumpOnce(
        classLoader: ClassLoader? = ZeekrEcarxDiagnostics::class.java.classLoader,
        log: (String) -> Unit = { WheelKeyLog.note(it) },
    ): String? {
        if (!metadataDumped.compareAndSet(false, true)) return null
        val summary = buildMetadataSummary(classLoader)
        log(summary)
        return summary
    }

    /** Read-only metadata summary that can be called again by the HUD self-test. */
    fun metadataSummary(
        classLoader: ClassLoader? = ZeekrEcarxDiagnostics::class.java.classLoader,
    ): String = buildMetadataSummary(classLoader)

    fun probeFunctionSupportOnce(
        fn: Any,
        gateway: EcarxGuidanceGateway,
        funcIds: List<Int> = listOf(1342245632, 1342243328),
        zone: Int = Int.MIN_VALUE,
        log: (String) -> Unit = { WheelKeyLog.note(it) },
    ): Map<Int, Boolean?>? {
        if (!functionSupportProbed.compareAndSet(false, true)) return null
        val results = LinkedHashMap<Int, Boolean?>()
        for (id in funcIds) {
            results[id] = runCatching { gateway.isFunctionSupported(fn, id, zone) }.getOrNull()
        }
        val text = results.entries.joinToString(" ") { (id, sup) ->
            "$id=${when (sup) { true -> "1"; false -> "0"; null -> "?" }}"
        }
        log("Ecarx probe support: $text")
        return results
    }

    private fun buildMetadataSummary(loader: ClassLoader?): String {
        val carApi = className("com.ecarx.xui.adaptapi.car.Car", loader)
            ?.let { runCatching { com.shilapi.xcertplay.hud.zeekr.EcarxReflect.apiSummary(it) }.getOrElse { e -> "err:${e.javaClass.simpleName}" } }
            ?: "absent"
        val dimApi = className("com.ecarx.xui.adaptapi.diminteraction.DimInteraction", loader)
            ?.let { runCatching { com.shilapi.xcertplay.hud.zeekr.EcarxReflect.apiSummary(it) }.getOrElse { e -> "err:${e.javaClass.simpleName}" } }
            ?: "absent"
        val dimMethods = methodsOf("com.ecarx.xui.adaptapi.diminteraction.DimInteraction", loader)
        val naviMethods = methodsOf("com.ecarx.xui.adaptapi.diminteraction.INaviInteraction", loader)
        val infoMethods = methodsOf("com.ecarx.xui.adaptapi.diminteraction.INaviInteraction\$INavigationInfo", loader)
        val fnMethods = methodsOf("com.ecarx.xui.adaptapi.car.base.ICarFunction", loader)
        val navConsts = navConstants(loader)
        return "Ecarx probe: car=$carApi dimApi=$dimApi dim=$dimMethods navi=$naviMethods info=$infoMethods fn=$fnMethods consts=$navConsts"
    }

    private fun className(name: String, loader: ClassLoader?): Class<*>? =
        runCatching { Class.forName(name, false, loader) }.getOrNull()

    private fun methodsOf(className: String, loader: ClassLoader?): String {
        val cls = className(className, loader) ?: return "absent"
        val all = runCatching { cls.methods.toList() }.getOrElse {
            return "${cls.simpleName}[methods:${it.javaClass.simpleName}]"
        }
        val publicMethods = all.filter { it.declaringClass != Any::class.java && !it.isSynthetic }
        val factories = publicMethods
            .filter { it.parameterCount == 0 || it.parameterTypes.isNotEmpty() }
            .filter {
                Modifier.isStatic(it.modifiers) &&
                    !it.returnType.isPrimitive && it.returnType != Void.TYPE && it.returnType != String::class.java
            }
            .map { signature(it) }
            .distinct()
        val selected = publicMethods.filter { FILTER.containsMatchIn(it.name) }
            .ifEmpty { publicMethods }
            .map { it.name }
            .distinct()
            .sorted()
        val ctors = runCatching { cls.constructors.toList() + cls.declaredConstructors.toList() }
            .getOrDefault(emptyList())
            .filter { !it.isSynthetic }
            .distinct()
            .sortedBy { it.parameterCount }
            .map { ctor -> ctor.parameterTypes.joinToString(",", "new(", ")") { it.simpleName } }
            .distinct()
        val head = selected.joinToString(",")
        val factoryPart = if (factories.isEmpty()) "" else " f=[${factories.joinToString(",")}]"
        val ctorPart = if (ctors.isEmpty()) "" else " c=[${ctors.joinToString(",")}]"
        return "${cls.simpleName}[n=${publicMethods.size}$factoryPart$ctorPart m=[$head]]"
    }

    private fun signature(method: java.lang.reflect.Method): String =
        method.name + method.parameterTypes.joinToString(",", "(", ")") { it.simpleName }

    private fun navConstants(loader: ClassLoader?): String {
        val cls = runCatching {
            Class.forName("com.ecarx.xui.adaptapi.navigation.INavigation", false, loader)
        }.getOrNull() ?: return "absent"
        val items = cls.fields
            .filter {
                Modifier.isStatic(it.modifiers) &&
                    (it.type == Int::class.javaPrimitiveType || it.type == Integer::class.java) &&
                    FILTER.containsMatchIn(it.name)
            }
            .take(10)
            .mapNotNull { f ->
                runCatching { "${f.name.removePrefix("SETTING_FUNC_")}=${f.getInt(null)}" }.getOrNull()
            }
        return if (items.isEmpty()) "[]" else "[${items.joinToString(",")}]"
    }

    internal fun resetForTest() {
        metadataDumped.set(false)
        functionSupportProbed.set(false)
    }
}
