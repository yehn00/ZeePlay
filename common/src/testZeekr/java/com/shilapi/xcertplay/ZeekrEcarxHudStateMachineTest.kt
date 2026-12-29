package com.shilapi.xcertplay

import com.shilapi.xcertplay.hud.ClusterTurnGuidance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.lang.reflect.InvocationTargetException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], manifest = Config.NONE)
class ZeekrEcarxHudStateMachineTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private var now = 10_000L
    private val logs = ArrayList<String>()

    private class FakeGuidanceGateway : EcarxGuidanceGateway {
        var carInstance: Any? = Any()
        var fnInstance: Any? = Any()
        var createCarCalls = 0
        var disconnectCalls = 0
        val disconnectedCars = ArrayList<Any>()
        var setBytesResults = ArrayDeque<Result<Any?>>()
        val sentCalls = ArrayList<Triple<Int, Int, String>>()
        var supportMap: Map<Int, Boolean?> = mapOf(
            ZeekrEcarxGuidanceStatus.FUNC_GUIDANCE_STATUS to true,
            ZeekrEcarxGuidanceStatus.FUNC_TLA_MAIN_ACTION to true,
        )

        override fun createCar(): Any? {
            createCarCalls++
            return carInstance
        }

        override fun getICarFunction(car: Any): Any? = fnInstance

        override fun disconnectCar(car: Any) {
            disconnectCalls++
            disconnectedCars += car
        }

        override fun setBytesFunctionValue(fn: Any, funcId: Int, zone: Int, bytes: ByteArray): Any? {
            sentCalls += Triple(funcId, zone, bytes.toString(Charsets.UTF_8))
            val next = if (setBytesResults.isEmpty()) Result.success(true) else setBytesResults.removeFirst()
            return next.getOrThrow()
        }

        override fun isFunctionSupported(fn: Any, funcId: Int, zone: Int): Boolean? = supportMap[funcId]
    }

    private class FakeDimGateway : EcarxDimGateway {
        var dimInstance: Any? = Any()
        var createCalls = 0
        var disconnectCalls = 0
        var naviHandle: FakeNaviHandle? = FakeNaviHandle()
        var onConn: (() -> Unit)? = null
        var onDisconn: (() -> Unit)? = null

        class FakeNaviHandle : EcarxDimGateway.NaviHandle {
            var tbtStartCalls = 0
            var tbtStopCalls = 0
            val infos = ArrayList<Triple<Int, Long, String>>()
            var throwOnStart = false

            override fun notifyTbtStarted() {
                tbtStartCalls++
                if (throwOnStart) throw InvocationTargetException(SecurityException("denied"))
            }

            override fun notifyTbtStopped() {
                tbtStopCalls++
            }

            override fun updateNavigationInfo(turnId: Int, distMeters: Long, road: String) {
                infos += Triple(turnId, distMeters, road)
            }
        }

        override fun createDim(onConnected: () -> Unit, onDisconnected: () -> Unit): Any? {
            createCalls++
            onConn = onConnected
            onDisconn = onDisconnected
            return dimInstance
        }

        override fun getNaviInteraction(dim: Any): EcarxDimGateway.NaviHandle? = naviHandle

        override fun disconnectDim(dim: Any) {
            disconnectCalls++
        }
    }

    @Before
    fun setUp() {
        now = 10_000L
        logs.clear()
        HudDiagnosticsStore.resetForTest()
        ZeekrEcarxDiagnostics.resetForTest()
    }

    private fun guidance(dist: Int = 120, road: String = "Main Rd") =
        ClusterTurnGuidance(icon = 1, roundaboutExit = 0, distanceMeters = dist, road = road)

    @Test
    fun dimCreateNullResetsConnectingRetriesAfterCooldownAndDoesNotBlockGuidanceStatus() {
        val gGw = FakeGuidanceGateway()
        val dGw = FakeDimGateway().apply { dimInstance = null }
        val status = ZeekrEcarxGuidanceStatus(context, gGw, nowMs = { now }, log = logs::add)
        val out = ZeekrEcarxHudOutput(
            context, dGw, status, HudDiagnosticsStore,
            nowMs = { now }, log = logs::add, dumpDiagnostics = { "probe" },
            postToWorker = { it() }, quitWorker = {},
        )

        out.update(guidance(100))
        // Even though DIM failed (dim=null, navi=null), ICarFunction active + TLA still fired!
        assertEquals(1, dGw.createCalls)
        assertEquals(2, gGw.sentCalls.size)
        assertEquals(ZeekrEcarxGuidanceStatus.FUNC_GUIDANCE_STATUS, gGw.sentCalls[0].first)
        assertEquals(ZeekrEcarxGuidanceStatus.FUNC_TLA_MAIN_ACTION, gGw.sentCalls[1].first)

        // Immediate update within 5s cooldown does not hammer createDim.
        now += 1_000L
        out.update(guidance(90))
        assertEquals(1, dGw.createCalls)

        // After 5s cooldown, createDim retries and recovers once non-null.
        now += 5_000L
        dGw.dimInstance = Any()
        out.update(guidance(80))
        assertEquals(2, dGw.createCalls)
        assertEquals(1, dGw.naviHandle!!.tbtStartCalls)
        assertEquals(1, dGw.naviHandle!!.infos.size)
    }

    @Test
    fun idleNullUpdateDoesNotEmitSetActiveFalseWhereasActiveToNullDoes() {
        val gGw = FakeGuidanceGateway()
        val dGw = FakeDimGateway()
        val status = ZeekrEcarxGuidanceStatus(context, gGw, nowMs = { now }, log = logs::add)
        val out = ZeekrEcarxHudOutput(
            context, dGw, status, HudDiagnosticsStore,
            nowMs = { now }, log = logs::add, dumpDiagnostics = { null },
            postToWorker = { it() }, quitWorker = {},
        )

        out.update(null)
        assertTrue("Idle null must not send vGuidanceStatus=0", gGw.sentCalls.isEmpty())

        out.update(guidance(150))
        assertTrue(gGw.sentCalls.any { it.first == ZeekrEcarxGuidanceStatus.FUNC_GUIDANCE_STATUS && "\"value\":1" in it.third })

        out.update(null)
        assertTrue(gGw.sentCalls.any { it.first == ZeekrEcarxGuidanceStatus.FUNC_GUIDANCE_STATUS && "\"value\":0" in it.third })
    }

    @Test
    fun falseOrThrowingSendDoesNotLatchAndThrottlesIdenticalErrors() {
        val gGw = FakeGuidanceGateway()
        gGw.setBytesResults.addLast(Result.success(false)) // active=true fails with false
        gGw.setBytesResults.addLast(Result.failure(InvocationTargetException(SecurityException("no_perm")))) // tla fails
        gGw.setBytesResults.addLast(Result.success(false)) // second attempt within 30s
        gGw.setBytesResults.addLast(Result.success(null))  // second tla attempt within 30s

        val status = ZeekrEcarxGuidanceStatus(context, gGw, nowMs = { now }, log = logs::add)
        status.setActive(true)
        assertFalse(status.isActiveSent)
        status.updateTurn(2, 100, "A")

        // Because neither succeeded, repeating the exact same call retries!
        now += 1_000L
        status.setActive(true)
        status.updateTurn(2, 100, "A")
        assertEquals(4, gGw.sentCalls.size)

        // Exact same failure "rc:false:1" is throttled within 30s, so log lines do not flood.
        val activeFailLogs = logs.count { it.contains("guidance-status active=true") }
        assertEquals(1, activeFailLogs)
        assertTrue(logs.any { it.contains("SecurityException: no_perm") })

        // Succeeding now latches state so repeated identical calls become no-ops.
        now += 1_000L
        status.setActive(true)
        status.updateTurn(2, 100, "A")
        assertTrue(status.isActiveSent)
        status.setActive(true)
        status.updateTurn(2, 100, "A")
        assertEquals(6, gGw.sentCalls.size)
    }

    @Test
    fun asyncOnConnectedReplaysLastGuidanceAndOnDisconnectedRecovers() {
        val gGw = FakeGuidanceGateway()
        val dGw = FakeDimGateway()
        val initialNavi = dGw.naviHandle!!
        dGw.naviHandle = null // not ready synchronously during createDim

        val status = ZeekrEcarxGuidanceStatus(context, gGw, nowMs = { now }, log = logs::add)
        val out = ZeekrEcarxHudOutput(
            context, dGw, status, HudDiagnosticsStore,
            nowMs = { now }, log = logs::add, dumpDiagnostics = { null },
            postToWorker = { it() }, quitWorker = {},
        )

        out.update(guidance(333, "Oak"))
        assertTrue(initialNavi.infos.isEmpty())

        // Async onConnected fires once navi is ready -> replays lastGuidance!
        dGw.naviHandle = initialNavi
        dGw.onConn?.invoke()
        assertEquals(1, initialNavi.tbtStartCalls)
        assertEquals(listOf(Triple(102, 333L, "Oak")), initialNavi.infos)

        // Binder disconnect resets connected/navi/tbtStarted; subsequent onConnected recovers cleanly!
        dGw.onDisconn?.invoke()
        dGw.onConn?.invoke()
        assertEquals(2, initialNavi.tbtStartCalls)
        assertEquals(2, initialNavi.infos.size)
    }

    @Test
    fun releaseDisconnectsCarAndNullGetICarFunctionDoesNotLeakCar() {
        val gGw = FakeGuidanceGateway()
        val firstCar = Any()
        gGw.carInstance = firstCar
        gGw.fnInstance = null // Car.create ok, getICarFunction null
        val status = ZeekrEcarxGuidanceStatus(context, gGw, nowMs = { now }, log = logs::add)

        status.setActive(true)
        assertEquals(1, gGw.createCarCalls)
        assertEquals(0, gGw.disconnectCalls)

        // After cooldown, retry finds fn still null on firstCar -> disconnects firstCar before recreating!
        now += 6_000L
        val secondCar = Any()
        val validFn = Any()
        gGw.carInstance = secondCar
        // Make getICarFunction succeed on secondCar.
        val gw2 = object : EcarxGuidanceGateway by gGw {
            override fun getICarFunction(car: Any): Any? = if (car === secondCar) validFn else null
        }
        val status2 = ZeekrEcarxGuidanceStatus(context, gw2, nowMs = { now }, log = logs::add)
        gw2.let {
            val car1 = Any()
            gGw.carInstance = car1
            status2.setActive(true)
            now += 6_000L
            gGw.carInstance = secondCar
            status2.setActive(true)
            assertTrue(car1 in gGw.disconnectedCars)
            status2.release()
            assertTrue(secondCar in gGw.disconnectedCars)
        }
    }

    @Test
    fun unwrapCauseExtractsRootExceptionAndDiagnosticsRunOnlyOnceReadOnly() {
        val root = IllegalStateException("binder_dead")
        val wrapped = InvocationTargetException(InvocationTargetException(root))
        assertEquals(root, unwrapEcarxCause(wrapped))
        assertTrue(describeEcarxFailure(wrapped).contains("IllegalStateException: binder_dead"))
        val longSignature = NoSuchMethodException(
            "com.ecarx.xui.adaptapi.car.Car.create [class android.content.Context, class java.lang.String] vs " +
                "com.ecarx.xui.adaptapi.car.Car.create [class android.content.Context]",
        )
        assertTrue(
            "long signature must not be truncated before its parameter list",
            describeEcarxFailure(longSignature).contains("class java.lang.String"),
        )

        val probeLogs = ArrayList<String>()
        val first = ZeekrEcarxDiagnostics.dumpOnce(javaClass.classLoader, probeLogs::add)
        val second = ZeekrEcarxDiagnostics.dumpOnce(javaClass.classLoader, probeLogs::add)
        assertNotNull(first)
        assertEquals(null, second)
        assertEquals(1, probeLogs.size)

        val gGw = FakeGuidanceGateway()
        val sup1 = ZeekrEcarxDiagnostics.probeFunctionSupportOnce(Any(), gGw, log = probeLogs::add)
        val sup2 = ZeekrEcarxDiagnostics.probeFunctionSupportOnce(Any(), gGw, log = probeLogs::add)
        assertNotNull(sup1)
        assertEquals(null, sup2)
        assertTrue(gGw.sentCalls.isEmpty()) // strictly read-only
    }
}
