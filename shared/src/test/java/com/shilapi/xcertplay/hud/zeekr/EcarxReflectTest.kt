package com.shilapi.xcertplay.hud.zeekr

import android.app.Application
import android.content.Context
import android.os.Handler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class EcarxReflectTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    private class LegacyFactory private constructor() {
        companion object {
            var calls = 0
            @JvmStatic fun create(ctx: Context): LegacyFactory {
                calls++
                return LegacyFactory()
            }
        }
    }

    private class ApplicationFactory private constructor() {
        companion object {
            @JvmStatic fun create(app: Application): ApplicationFactory = ApplicationFactory()
        }
    }

    private class MultiArgFactory private constructor() {
        companion object {
            @JvmStatic fun getInstance(ctx: Context, mode: Int): MultiArgFactory = MultiArgFactory()
        }
    }

    private class NoArgFactory private constructor() {
        companion object {
            @JvmStatic fun create(): NoArgFactory = NoArgFactory()
        }
    }

    private class RenamedFactory private constructor() {
        companion object {
            @JvmStatic fun obtain(ctx: Context): RenamedFactory = RenamedFactory()
        }
    }

    interface FactoryApi
    class InterfaceFactory private constructor() : FactoryApi {
        companion object {
            @JvmStatic fun create(ctx: Context): FactoryApi = InterfaceFactory()
        }
    }

    interface ConnectionListener {
        fun onConnected(ok: Boolean)
    }

    class ListenerCar private constructor() {
        @Volatile var connected = false

        companion object {
            @JvmStatic fun create(ctx: Context, handler: Handler, listener: ConnectionListener): ListenerCar {
                requireNotNull(handler)
                requireNotNull(listener)
                return ListenerCar().also { listener.onConnected(false) }
            }
        }

        fun connect() {
            connected = true
        }

        fun getICarFunction(): Any? = if (connected) "carFunction" else null
    }

    interface NaviApi {
        fun getNaviInteraction(): Any
    }

    interface DimWatcher {
        fun onChanged(state: Int)
    }

    class InterfaceDim private constructor() : NaviApi {
        override fun getNaviInteraction(): Any = "navi"

        companion object {
            @JvmStatic fun getInstance(ctx: Context, watcher: DimWatcher): NaviApi {
                requireNotNull(watcher)
                watcher.onChanged(0)
                return InterfaceDim()
            }
        }
    }

    class ThrowingFactory private constructor() {
        init {
            throw IllegalStateException("ctor unavailable")
        }

        companion object {
            @JvmStatic fun create(ctx: Context): ThrowingFactory {
                throw IllegalStateException("permission denied")
            }
        }
    }

    class Target {
        fun getICarFunction(): Any = "carFunction"
        fun fetchNaviInteraction(): Any = "navi"
    }

    @Test
    fun createsInstancesAcrossOldAndNewFactorySignatures() {
        assertNotNull(EcarxReflect.createInstance(LegacyFactory::class.java, context))
        assertNotNull(EcarxReflect.createInstance(ApplicationFactory::class.java, context))
        assertNotNull(EcarxReflect.createInstance(MultiArgFactory::class.java, context))
        assertNotNull(EcarxReflect.createInstance(NoArgFactory::class.java, context))
        assertNotNull(EcarxReflect.createInstance(RenamedFactory::class.java, context))
        // 2026 firmware factories return the public interface instead of the concrete class.
        assertNotNull(EcarxReflect.createInstance(InterfaceFactory::class.java, context))
    }

    @Test
    fun directCreateSignatureWorksWithoutEnumeratingTheClass() {
        val result = EcarxReflect.createInstanceWithResult(LegacyFactory::class.java, context)
        assertNotNull(result.instance)
        assertTrue(result.reason, result.reason.startsWith("ok:create(Ctx)"))
    }

    @Test
    fun missingDimProvidersReportTheReflectionReason() {
        val result = EcarxReflect.createDimWithResult(context)
        if (result.instance == null) {
            assertTrue(result.reason, result.reason.contains("class_missing") || result.reason.contains("!"))
        }
    }

    @Test
    fun providerSurfaceSummaryCoversCarAndDimProviders() {
        val summary = EcarxReflect.providerSurfaceSummary()
        assertTrue(summary, summary.contains("Car["))
        assertTrue(summary, summary.contains("DimInteraction["))
        assertTrue(summary, summary.contains("DIMInteractionImpl["))
        assertTrue(summary, summary.contains("DimInteractionImpl["))
    }

    @Test
    fun buildsFactoriesThatTakeHandlerAndListenerThenWaitsForConnect() {
        val result = EcarxReflect.createInstanceWithResult(
            ListenerCar::class.java,
            context,
            ready = { (it as ListenerCar).getICarFunction() != null },
            waitMs = 1_000L,
        )
        assertNotNull(result.instance)
        assertTrue(result.reason, result.reason.contains("ready"))
        assertTrue((result.instance as ListenerCar).connected)
    }

    @Test
    fun interfaceReturningFactoryGetsListenerProxyAndBecomesReady() {
        val result = EcarxReflect.createInstanceWithResult(
            InterfaceDim::class.java,
            context,
            ready = { EcarxReflect.invokeZeroArg(it, listOf("getNaviInteraction")) != null },
            waitMs = 500L,
        )
        assertNotNull(result.instance)
        assertTrue(result.instance is NaviApi)
        assertEquals("navi", EcarxReflect.invokeZeroArg(result.instance!!, listOf("getNaviInteraction")))
    }

    @Test
    fun reportsTheRealFactoryExceptionInsteadOfSilentlyFailing() {
        val result = EcarxReflect.createInstanceWithResult(ThrowingFactory::class.java, context)
        assertNull(result.instance)
        assertTrue(result.reason, result.reason.contains("IllegalStateException"))
        assertTrue(result.reason, result.reason.contains("permission denied"))
    }

    @Test
    fun invokesZeroArgMethodsByNameOrSubstring() {
        val target = Target()
        assertEquals("carFunction", EcarxReflect.invokeZeroArg(target, listOf("getICarFunction")))
        assertEquals("navi", EcarxReflect.invokeZeroArg(target, listOf("getNaviInteraction", "Navi")))
        assertTrue(EcarxReflect.exists("android.content.Context"))
    }
}
