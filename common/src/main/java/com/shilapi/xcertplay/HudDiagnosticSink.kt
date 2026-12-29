package com.shilapi.xcertplay

/**
 * Shared diagnostic sink in common/src/main so flavor-specific ECARX code (common/src/zeekr)
 * and the main-source ZeekrHudHost can publish non-blocking read-only HUD state without
 * common/src/main referencing zeekr-only classes.
 */
internal interface HudDiagnosticSink {
    fun updateHostState(
        running: Boolean,
        presentationActive: Boolean,
        presentationError: String?,
        lastTickStatus: String,
        lastTickAtMs: Long,
        arHudState: String,
    )

    fun updateHabState(
        open: Boolean,
        consecutiveFailures: Int,
        lastRejectCode: Int?,
        tripped: Boolean,
        lastError: String?,
        lastCreateResult: Long? = null,
        lastOpenResult: Int? = null,
    )

    fun updateEcarxState(
        carOk: Boolean,
        fnOk: Boolean,
        dimCreated: Boolean,
        dimState: String,
        naviBound: Boolean,
        tbtStarted: Boolean,
        guidanceActive: Boolean,
        func1Supported: Boolean?,
        func2Supported: Boolean?,
        lastError: String?,
        probeSummary: String? = null,
    )

    fun updateSelfTestState(state: HudDiagnosticsStore.SelfTestState)
}

internal object HudDiagnosticsStore : HudDiagnosticSink {
    data class HostState(
        val running: Boolean = false,
        val presentationActive: Boolean = false,
        val presentationError: String? = null,
        val lastTickStatus: String = "none",
        val lastTickAtMs: Long = 0L,
        val arHudState: String = "idle",
    )

    data class HabState(
        val open: Boolean = false,
        val consecutiveFailures: Int = 0,
        val lastRejectCode: Int? = null,
        val tripped: Boolean = false,
        val lastError: String? = null,
        val lastCreateResult: Long? = null,
        val lastOpenResult: Int? = null,
    )

    data class EcarxState(
        val carOk: Boolean = false,
        val fnOk: Boolean = false,
        val dimCreated: Boolean = false,
        val dimState: String = "idle",
        val naviBound: Boolean = false,
        val tbtStarted: Boolean = false,
        val guidanceActive: Boolean = false,
        val func1Supported: Boolean? = null,
        val func2Supported: Boolean? = null,
        val lastError: String? = null,
        val probeSummary: String? = null,
    )

    data class SelfTestState(
        val ranAtMs: Long = 0L,
        val verdict: String = "none",
        val testedDisplayIds: List<Int> = emptyList(),
        val seenDisplayId: Int? = null,
        val seenNone: Boolean = true,
        val seenPhaseA: Boolean = false,
        val seenPhaseB: Boolean = false,
        val expectedDisplayId: Int? = null,
        val presentationOk: Boolean? = null,
        val presentationError: String? = null,
        val projectionStart: Boolean? = null,
        val projectionStop: Boolean? = null,
        val projectionAction: String? = null,
        val projectionError: String? = null,
        val dimService: Boolean? = null,
        val dimStatus: Boolean? = null,
        val dimStatusError: String? = null,
        val dimSetTrue: Boolean? = null,
        val dimSetFalse: Boolean? = null,
        val dimRestore: Boolean? = null,
        val dimError: String? = null,
        val settingsCanWrite: Boolean? = null,
        val settingValue: Int? = null,
        val habCreate: Long? = null,
        val habOpen: Int? = null,
        val habError: String? = null,
        val ecarxSummary: String? = null,
        val detail: String? = null,
    )

    data class Snapshot(
        val host: HostState = HostState(),
        val hab: HabState = HabState(),
        val ecarx: EcarxState = EcarxState(),
        val selfTest: SelfTestState = SelfTestState(),
    )

    @Volatile private var host = HostState()
    @Volatile private var hab = HabState()
    @Volatile private var ecarx = EcarxState()
    @Volatile private var selfTest = SelfTestState()

    @Synchronized
    override fun updateHostState(
        running: Boolean,
        presentationActive: Boolean,
        presentationError: String?,
        lastTickStatus: String,
        lastTickAtMs: Long,
        arHudState: String,
    ) {
        host = HostState(
            running = running,
            presentationActive = presentationActive,
            presentationError = presentationError,
            lastTickStatus = lastTickStatus,
            lastTickAtMs = lastTickAtMs,
            arHudState = arHudState,
        )
    }

    @Synchronized
    override fun updateHabState(
        open: Boolean,
        consecutiveFailures: Int,
        lastRejectCode: Int?,
        tripped: Boolean,
        lastError: String?,
        lastCreateResult: Long?,
        lastOpenResult: Int?,
    ) {
        hab = HabState(
            open = open,
            consecutiveFailures = consecutiveFailures,
            lastRejectCode = lastRejectCode,
            tripped = tripped,
            lastError = lastError,
            lastCreateResult = lastCreateResult,
            lastOpenResult = lastOpenResult,
        )
    }

    @Synchronized
    override fun updateEcarxState(
        carOk: Boolean,
        fnOk: Boolean,
        dimCreated: Boolean,
        dimState: String,
        naviBound: Boolean,
        tbtStarted: Boolean,
        guidanceActive: Boolean,
        func1Supported: Boolean?,
        func2Supported: Boolean?,
        lastError: String?,
        probeSummary: String?,
    ) {
        ecarx = EcarxState(
            carOk = carOk,
            fnOk = fnOk,
            dimCreated = dimCreated,
            dimState = dimState,
            naviBound = naviBound,
            tbtStarted = tbtStarted,
            guidanceActive = guidanceActive,
            func1Supported = func1Supported,
            func2Supported = func2Supported,
            lastError = lastError,
            probeSummary = probeSummary ?: ecarx.probeSummary,
        )
    }

    @Synchronized
    override fun updateSelfTestState(state: SelfTestState) {
        selfTest = state
    }

    @Synchronized
    fun resetHostAndHab() {
        host = HostState()
        hab = HabState()
    }

    fun snapshot(): Snapshot = Snapshot(host, hab, ecarx, selfTest)

    @Synchronized
    internal fun resetForTest() {
        host = HostState()
        hab = HabState()
        ecarx = EcarxState()
        selfTest = SelfTestState()
    }
}
