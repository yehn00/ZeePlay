package com.shilapi.xcertplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HudSelfTestVerdictTest {
    private fun run(
        expected: Int? = 4,
        presentationOk: Boolean? = true,
        presentationError: String? = null,
        dim: GeelyClusterProjection.SelfTestProbe = GeelyClusterProjection.SelfTestProbe(
            serviceExists = true,
            status = true,
            writeTrue = true,
            writeFalse = true,
            restoreOk = true,
            canWriteSettings = true,
        ),
        canWrite: Boolean? = true,
        habCreate: Long? = 0L,
        habOpen: Int? = -1,
    ) = HudSelfTestRun(
        startedAtMs = 1_000L,
        finishedAtMs = 8_000L,
        expectedDisplayId = expected,
        testedDisplayIds = listOf(2, 3, 4),
        displayResults = listOf(
            HudSelfTestDisplayResult(2, 1920, 1080, true, null, "A+B"),
            HudSelfTestDisplayResult(3, 2560, 536, true, null, "A+B"),
            HudSelfTestDisplayResult(4, 1280, 640, true, null, "A+B"),
        ),
        presentationOk = presentationOk,
        presentationError = presentationError,
        projectionStart = true,
        projectionStop = true,
        projectionAction = "start:65282:true;stop:65283:true",
        projectionError = null,
        dim = dim,
        canWriteSettings = canWrite,
        settingValue = 1,
        habCreate = habCreate,
        habOpen = habOpen,
        habError = null,
        ecarxSummary = null,
    )

    @Test
    fun seesExpectedScreenInPhaseAIsPresentationOk() {
        assertEquals(HudSelfTestVerdict.PRES_OK, HudSelfTestVerdict.compute(run(), 4, seenA = true, seenB = false))
    }

    @Test
    fun seesExpectedScreenOnlyAfterProjectionIsProjectionOk() {
        assertEquals(HudSelfTestVerdict.PROJ_OK, HudSelfTestVerdict.compute(run(), 4, seenA = false, seenB = true))
    }

    @Test
    fun seesAnotherScreenIsWrongDisplay() {
        assertEquals(HudSelfTestVerdict.WRONG_DISP, HudSelfTestVerdict.compute(run(), 2, seenA = true, seenB = true))
    }

    @Test
    fun dimServiceWriteFailureIsDimNaviVerdict() {
        val dim = GeelyClusterProjection.SelfTestProbe(
            serviceExists = true,
            status = true,
            writeTrue = false,
            writeFalse = true,
            restoreOk = true,
            error = "SecurityException: denied",
        )
        assertEquals(HudSelfTestVerdict.DIMNAVI, HudSelfTestVerdict.compute(run(dim = dim, habOpen = -1), null, false, false))
    }

    @Test
    fun healthyDimAndHabIsHabOkVerdict() {
        assertEquals(HudSelfTestVerdict.HAB_OK, HudSelfTestVerdict.compute(run(habOpen = 0), null, false, false))
    }

    @Test
    fun presentationSecurityFailureIsLockedVerdict() {
        assertEquals(
            HudSelfTestVerdict.LOCKED,
            HudSelfTestVerdict.compute(
                run(presentationOk = false, presentationError = "SecurityException: display locked"),
                null, false, false,
            ),
        )
    }

    @Test
    fun inconclusiveMachineProbeIsUnknownVerdict() {
        val dim = GeelyClusterProjection.SelfTestProbe(serviceExists = false, error = null)
        assertEquals(
            HudSelfTestVerdict.UNKNOWN,
            HudSelfTestVerdict.compute(run(dim = dim, habOpen = -1), null, false, false),
        )
    }

    @Test
    fun pendingStatePreservesHabReturnCodesWithoutClaimingSeenNone() {
        val state = run(habCreate = 0L, habOpen = -5).toState(
            seenId = null,
            seenA = false,
            seenB = false,
            verdict = HudSelfTestVerdict.PENDING,
            seenAnswered = false,
        )
        assertEquals(HudSelfTestVerdict.PENDING, state.verdict)
        assertFalse(state.seenNone)
        assertEquals(0L, state.habCreate)
        assertEquals(-5, state.habOpen)
    }

    @Test
    fun oneLineSummaryFormatsNativeProbeFieldsAndFallback() {
        val okRun = run(habCreate = 0L, habOpen = -1).copy(
            habProbeSummary = "dl=ok sym=C:1,O:1,X:1,R:1 hc=0 ho1702=-1 err=13",
            dimNaviServiceCheck = 1,
        )
        assertEquals(
            "dl=ok sym=C:1,O:1,X:1,R:1 hc=0 ho1702=-1 errno=13 dns=1 dim=1/1 pres=1 hm=0/-1",
            okRun.oneLineSummary(),
        )

        val failRun = run(habCreate = 2L, habOpen = -5).copy(
            habProbeSummary = "dl=fail dlerr=dlopen failed: not found",
            dimNaviServiceCheck = 0,
        )
        assertEquals(
            "dl=fail sym=? hc=2 ho1702=-5 errno=? dns=0 dim=1/1 pres=1 hm=2/-5 dlerr=dlopen_failed:_not_found",
            failRun.oneLineSummary(),
        )
    }

    @Test
    fun reportTextIncludesOneLineSummary() {
        HudDiagnosticsStore.resetForTest()
        try {
            val state = run(habCreate = 0L, habOpen = -1).copy(
                habProbeSummary = "dl=ok sym=C:1,O:1,X:1,R:1 hc=0 ho1702=-1 err=13",
                dimNaviServiceCheck = 1,
            ).toState(null, false, false, HudSelfTestVerdict.PENDING, seenAnswered = false)
            HudDiagnosticsStore.updateSelfTestState(state)
            val report = HudSelfTestReport.reportText()
            assertTrue(report, report.contains("habProbe=dl=ok sym=C:1,O:1,X:1,R:1 hc=0 ho1702=-1 err=13"))
            assertTrue(report, report.contains("summary=dl=ok sym=C:1,O:1,X:1,R:1 hc=0 ho1702=-1 errno=13 dns=1 dim=1/1 pres=1 hm=0/-1"))
        } finally {
            HudDiagnosticsStore.resetForTest()
        }
    }
}
