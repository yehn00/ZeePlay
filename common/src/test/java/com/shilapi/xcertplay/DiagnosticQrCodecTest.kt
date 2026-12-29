package com.shilapi.xcertplay

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.shilapi.xcertplay.hud.zeekr.ZeekrDisplayClassifier
import org.junit.After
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], manifest = Config.NONE)
class DiagnosticQrCodecTest {
    @Before
    fun setUp() {
        DiagnosticLogBuffer.resetForTest(1_000L)
        HudDiagnosticsStore.resetForTest()
    }

    @After
    fun tearDown() {
        DiagnosticLogBuffer.resetForTest()
        HudDiagnosticsStore.resetForTest()
    }

    private fun sampleSnapshot(
        rows: List<DiagnosticQrCodec.DisplayRow> = listOf(
            DiagnosticQrCodec.DisplayRow(0, 2560, 1600, 0x3, "primary", "Built-in_Screen"),
            DiagnosticQrCodec.DisplayRow(1, 2560, 536, 0x8, "excl:cluster_geom", "ClusterDisplay"),
            DiagnosticQrCodec.DisplayRow(5, 3072, 864, 0x8, "unclass_pres", "arhud_ext"),
        ),
        errors: List<DiagnosticLogBuffer.LogEntry> = listOf(
            DiagnosticLogBuffer.LogEntry(1_500L, 'E', "DISP", "unclass_pres(id=5,3072x864)"),
            DiagnosticLogBuffer.LogEntry(8_000L, 'E', "HAB", "open_fail(-1)"),
            DiagnosticLogBuffer.LogEntry(9_000L, 'W', "ECX", "bindNavi_null"),
        ),
        modesSummary: String? = "owns=1 route=1 appStates={appStateID~3,entity~1}",
        ecarxError: String? = null,
    ) = DiagnosticQrCodec.DiagnosticSnapshot(
        timestampMillis = 10_000L,
        uptimeSeconds = 412L,
        versionName = "0.2.30-zeekr-test",
        versionCode = 49L,
        edition = "zeekr",
        model = "Zeekr_001",
        device = "sa8295",
        sdkInt = 33,
        osDisplay = "AIOS7_2026",
        hudEnabled = true,
        hudMode = "compact",
        hudDark = true,
        ecEnabled = true,
        habSupported = false,
        habSupportReason = "no_lib64",
        habLibs = "sys:0,vnd:0,odm:0,ext:0",
        habWidth = 780,
        habHeight = 244,
        hudSizePercent = 30,
        mapStreamWidth = 240,
        mapStreamHeight = 224,
        hostRunning = true,
        hostPresentationActive = false,
        hostPresentationError = null,
        hostTickStatus = "ok",
        hostTickAgeSeconds = 1L,
        hostArState = "inactive",
        link = "WCP",
        stage = "ACT",
        connectDurationMs = 3420L,
        disconnectCount = 0,
        usbAttachedCount = 0,
        netMode = "P2P/AP1",
        mainActive = true,
        mainWidth = 1920,
        mainHeight = 1080,
        cardWanted = false,
        cardSession = false,
        cardWidth = 0,
        cardHeight = 0,
        mapWanted = false,
        mapSession = false,
        mapWidth = 0,
        mapHeight = 0,
        phoneOwnsGuidance = true,
        routeGuidanceActive = true,
        turnGuidancePresent = true,
        turnGuidanceAgeSeconds = 2L,
        modesSummary = modesSummary,
        milestones = listOf(
            DiagnosticLogBuffer.Milestone(100L, "init"),
            DiagnosticLogBuffer.Milestone(1200L, "host:none"),
            DiagnosticLogBuffer.Milestone(2100L, "cp_act"),
        ),
        displayCount = rows.size,
        selectedDisplayId = null,
        selectedLevel = "none",
        displayRows = rows,
        habOpen = false,
        habConsecutiveFailures = 3,
        habLastRejectCode = -1,
        habTripped = true,
        habLastError = "habOpen=-1",
        ecarxCarOk = true,
        ecarxFnOk = true,
        ecarxDimCreated = true,
        ecarxDimState = "conn",
        ecarxNaviBound = true,
        ecarxTbtStarted = false,
        ecarxGuidanceActive = false,
        ecarxFunc1Supported = true,
        ecarxFunc2Supported = false,
        ecarxLastError = ecarxError,
        errors = errors,
    )

    @Test
    fun selfTestLineIsConciseAndAppearsInsideQrCap() {
        val snap = sampleSnapshot().copy(
            selfTest = HudDiagnosticsStore.SelfTestState(
                ranAtMs = 12_000L,
                verdict = HudSelfTestVerdict.PRES_OK,
                testedDisplayIds = listOf(2, 3, 4),
                seenDisplayId = 4,
                seenNone = false,
                seenPhaseA = true,
                seenPhaseB = true,
                expectedDisplayId = 4,
                presentationOk = true,
                projectionStart = true,
                projectionStop = true,
                dimService = true,
                dimStatus = true,
                dimSetTrue = true,
                dimSetFalse = true,
                settingsCanWrite = true,
                settingValue = 1,
                habCreate = 0L,
                habOpen = -1,
            ),
        )
        val encoded = DiagnosticQrCodec.encode(snap)
        assertTrue(encoded.byteCount <= DiagnosticQrCodec.MAX_BYTES)
        assertTrue(encoded.text, encoded.text.contains("SELF "))
        assertTrue(encoded.text, encoded.text.contains("v=V_PRES_OK"))
        assertTrue(encoded.text, encoded.text.contains("seen=4AB"))
        assertTrue(encoded.text, encoded.text.contains("hc=0"))
        assertTrue(encoded.text, encoded.text.contains("ho=-1"))
        val human = DiagnosticQrCodec.formatHumanSummary(RuntimeEnvironment.getApplication(), snap)
        assertTrue(human.contains("V_PRES_OK"))
    }

    @Test
    fun selfTestLineIncludesCompactHabProbeAndDimNaviServiceWithinByteCap() {
        val snapOk = sampleSnapshot().copy(
            selfTest = HudDiagnosticsStore.SelfTestState(
                ranAtMs = 12_000L,
                verdict = HudSelfTestVerdict.PENDING,
                testedDisplayIds = listOf(2, 3, 4),
                expectedDisplayId = 4,
                habCreate = 0L,
                habOpen = -1,
                detail = "habProbe=dl=ok sym=C:1,O:1,X:1,R:1 hc=0 ho1702=-1 err=13\ndimNaviService=1",
            ),
        )
        val encodedOk = DiagnosticQrCodec.encode(snapOk)
        assertTrue(encodedOk.byteCount <= DiagnosticQrCodec.MAX_BYTES)
        assertTrue(encodedOk.text, encodedOk.text.contains("hp=err=13"))
        assertTrue(encodedOk.text, encodedOk.text.contains("dns=1"))

        val snapFail = sampleSnapshot().copy(
            selfTest = HudDiagnosticsStore.SelfTestState(
                ranAtMs = 12_000L,
                verdict = HudSelfTestVerdict.PENDING,
                testedDisplayIds = listOf(2, 3, 4),
                expectedDisplayId = 4,
                detail = "habProbe=dl=fail dlerr=dlopen failed: library not found\ndimNaviService=0",
            ),
        )
        val encodedFail = DiagnosticQrCodec.encode(snapFail)
        assertTrue(encodedFail.byteCount <= DiagnosticQrCodec.MAX_BYTES)
        assertTrue(encodedFail.text, encodedFail.text.contains("hp=dl=fail"))
        assertTrue(encodedFail.text, encodedFail.text.contains("dns=0"))
    }

    @Test
    fun longEcarxFactoryFailureKeepsReasonInsideQrCap() {
        val error = "NoSuchMethodException: com.ecarx.xui.adaptapi.car.Car:" +
            "create(Ctx)!IllegalStateException:permission denied;" +
            "getInstance(Ctx,Handler)!NullPointerException:listener;" +
            "new(Ctx)!SecurityException:vendor_api"
        val encoded = DiagnosticQrCodec.encode(
            sampleSnapshot(
                errors = listOf(
                    DiagnosticLogBuffer.LogEntry(1_500L, 'E', "ECX", "Ecarx HUD: ICarFunction resolve failed ($error)"),
                    DiagnosticLogBuffer.LogEntry(9_000L, 'E', "ECX", "Ecarx HUD: DIM failed ($error)"),
                ),
                ecarxError = "car:$error | dim:$error",
            ),
        )
        assertTrue("Expected <= ${DiagnosticQrCodec.MAX_BYTES}, got ${encoded.byteCount}", encoded.byteCount <= DiagnosticQrCodec.MAX_BYTES)
        assertTrue(encoded.text, encoded.text.contains("IllegalStateException"))
    }

    @Test
    fun singleQrIncludesCompactApiRawDisplaysAndDimReason() {
        val encoded = DiagnosticQrCodec.encode(
            sampleSnapshot(
                errors = listOf(
                    DiagnosticLogBuffer.LogEntry(2_000L, 'E', "HUD", "dim_unavailable:Dim:methods!NCDFE:Opt|DIMImpl:getInstance!SE|DimImpl:class_missing"),
                ),
            ).copy(
                rawDisplays = "D0:2560x1600:f3:s2:Builtin;D2:1920x720:f8:s2:Cluster;D4:1280x640:f8:s2:HUD",
                providerSurface = "Car[f=create(Ctx)];Dim[e=m:NCDFE:Opt];DIMImpl[f=getInstance(Ctx,Handler)];DimImpl!CNFE",
            ),
        )
        assertTrue("Expected <= ${DiagnosticQrCodec.MAX_BYTES}, got ${encoded.byteCount}", encoded.byteCount <= DiagnosticQrCodec.MAX_BYTES)
        assertTrue(encoded.text, encoded.text.contains("API "))
        assertTrue(encoded.text, encoded.text.contains("DIMImpl[f=getInstance(Ctx,Handler)]"))
        assertTrue(encoded.text, encoded.text.contains("DIM dim_unavailable:"))
        assertTrue(encoded.text, encoded.text.contains("RAW D0:2560x1600"))
    }

    @Test
    fun trunc3KeepsUltApiHabSelfDispAndFullRawDisplays() {
        val raw = "D0:2560x1600:f3:s2:Built-in;D2:1920x720:f8:s2:Cluster;D3:2560x536:f8:s2:MiniHud;D4:1280x640:f139:s2:ARHUD"
        val snap = sampleSnapshot(
            rows = listOf(
                DiagnosticQrCodec.DisplayRow(0, 2560, 1600, 0x3, "primary", "Built-in_Screen"),
                DiagnosticQrCodec.DisplayRow(2, 1920, 720, 0x8, "excl:cluster_geom", "ClusterDisplay"),
                DiagnosticQrCodec.DisplayRow(3, 2560, 536, 0x8, "excl:cluster_geom", "MiniHudDisplay"),
                DiagnosticQrCodec.DisplayRow(4, 1280, 640, 0x8b, "sel:hud_geom", "ARHUD"),
            ),
            errors = listOf(
                DiagnosticLogBuffer.LogEntry(1_500L, 'E', "HUD", "dim_unavailable:Dim:methods!NCDFE:Opt|DIMImpl:getInstance!SE|DimImpl:class_missing"),
                DiagnosticLogBuffer.LogEntry(8_000L, 'E', "HAB", "open_fail(-1) very long error detail padding 0123456789"),
                DiagnosticLogBuffer.LogEntry(9_000L, 'E', "ECX", "bindNavi_null very long error detail padding 0123456789"),
            ),
            ecarxError = "NoSuchMethodException:com.ecarx.xui.adaptapi.car.Car:create(Ctx)!IllegalStateException:denied",
        ).copy(
            ultraEnabled = true,
            ultraSupported = false,
            ultraRuntime = "veh=1(ch=sensor,f=4) clim=1(b=1,r=0,f=6,p=1) err=clim:no_svc",
            habLastCreateResult = 0L,
            habLastOpenResult = -1,
            rawDisplays = raw,
            providerSurface = "Car[f=create(Ctx)];Dim[e=m:NCDFE:Opt];DIMImpl[f=getInstance(Ctx,Handler)];DimImpl!CNFE",
            selfTest = HudDiagnosticsStore.SelfTestState(
                ranAtMs = 12_000L,
                verdict = HudSelfTestVerdict.PENDING,
                testedDisplayIds = listOf(2, 3, 4),
                seenDisplayId = null,
                seenNone = false,
                expectedDisplayId = 4,
                presentationOk = true,
                presentationError = null,
                projectionStart = false,
                projectionStop = false,
                dimService = false,
                settingsCanWrite = false,
                settingValue = 1,
                habCreate = null,
                habOpen = null,
                habError = "UnsatisfiedLinkError",
            ),
        )
        val encoded = DiagnosticQrCodec.encode(snap)
        assertTrue("Expected <= ${DiagnosticQrCodec.MAX_BYTES}, got ${encoded.byteCount}:\n${encoded.text}", encoded.byteCount <= DiagnosticQrCodec.MAX_BYTES)
        assertFalse("Unexpected hard truncation:\n${encoded.text}", encoded.text.contains("~TRUNC"))
        assertTrue(encoded.text, encoded.text.contains("ULT en=1 sup=0 veh=1(ch=sensor,f=4) clim=1(b=1,r=0,f=6,p=1) err=clim:no_svc"))
        assertTrue(encoded.text, encoded.text.contains("API "))
        assertTrue(encoded.text, encoded.text.contains("HAB "))
        assertTrue(encoded.text, encoded.text.contains("hc=0 ho=-1"))
        assertTrue(encoded.text, encoded.text.contains("SELF v=pending seen=?"))
        assertTrue(encoded.text, encoded.text.contains("he=UnsatisfiedLinkErr"))
        assertTrue(encoded.text, encoded.text.contains("DISP cnt=4 sel=none"))
        assertTrue(encoded.text, encoded.text.contains("D4:1280x640:f139:s2:ARHUD"))
    }

    @Test
    fun payloadContainsAllRequiredSectionsIsPureAsciiAndUnderCap() {
        val encoded = DiagnosticQrCodec.encode(sampleSnapshot())
        assertTrue("Expected <= ${DiagnosticQrCodec.MAX_BYTES}, got ${encoded.byteCount}", encoded.byteCount <= DiagnosticQrCodec.MAX_BYTES)
        assertTrue("Normal snapshot should stay <= ${DiagnosticQrCodec.TARGET_BYTES}, got ${encoded.byteCount}", encoded.byteCount <= DiagnosticQrCodec.TARGET_BYTES)
        for (ch in encoded.text) {
            assertTrue("Non-ASCII char U+${ch.code.toString(16)}", ch == '\n' || ch in '\u0020'..'\u007e')
        }
        for (section in listOf("ZPDIAG v1", "APP ", "CFG ", "ULT ", "HOST ", "NET ", "STR ", "NAV ", "BOOT ", "DISP ", "HAB ", "ECX ", "SELF ", "ERR(")) {
            assertTrue("Missing section $section in:\n${encoded.text}", encoded.text.contains(section))
        }
        assertTrue(encoded.text.contains("3072x864"))
        assertTrue(encoded.text.contains("unclass_pres"))
        assertTrue(encoded.text.contains("no_lib64"))
        assertTrue(encoded.text.contains("F1:1,F2:0"))
        assertTrue(encoded.text.contains("card=0/0/"))
        assertTrue(encoded.text.contains("map=0/0/"))
    }

    @Test
    fun piiIsRedactedAcrossAllFieldsAndNeverLeaks() {
        val dirty = sampleSnapshot(
            rows = listOf(
                DiagnosticQrCodec.DisplayRow(0, 2560, 1600, 0x3, "primary", "我的屏-30.2741"),
                DiagnosticQrCodec.DisplayRow(5, 3072, 864, 0x8, "unclass_pres", "AA:BB:CC:DD:EE:FF"),
            ),
            errors = listOf(
                DiagnosticLogBuffer.LogEntry(1_100L, 'E', "ECX", "VIN LSGJA52U2NS123456 at 30.2741,120.1551 ip 192.168.10.23"),
                DiagnosticLogBuffer.LogEntry(1_200L, 'E', "NET", "ssid=HomeSecret password=12345 name=AlicePhone"),
                DiagnosticLogBuffer.LogEntry(1_300L, 'E', "BT", "mac AA:BB:CC:DD:EE:FF ipv6 fe80::1ff:fe23:4567:890a"),
            ),
            modesSummary = "vin=LSGJA52U2NS123456 loc=30.2741,120.1551",
        )
        val encoded = DiagnosticQrCodec.encode(dirty)
        assertTrue(encoded.byteCount <= DiagnosticQrCodec.MAX_BYTES)
        val forbidden = listOf(
            "LSGJA52U2NS123456",
            "30.2741",
            "120.1551",
            "AA:BB:CC:DD:EE:FF",
            "192.168.10.23",
            "fe80::1ff:fe23:4567:890a",
            "HomeSecret",
            "12345",
            "AlicePhone",
            "我的屏",
        )
        for (secret in forbidden) {
            assertFalse("Leaked $secret in:\n${encoded.text}", encoded.text.contains(secret))
        }
    }

    @Test
    fun oversizedSnapshotTruncatesWithin1050BytesWhileKeepingSkeletonAndFirstPlusLatestErrors() {
        val manyRows = (0..10).map { idx ->
            DiagnosticQrCodec.DisplayRow(
                id = idx,
                width = 1920 + idx,
                height = 720,
                flags = 0x8,
                reason = if (idx == 5) "unclass_pres" else "excl:rear",
                sanitizedName = "VeryLongDisplayName_$idx",
            )
        }
        val manyErrors = listOf(
            DiagnosticLogBuffer.LogEntry(1_000L, 'E', "BOOT", "first-cold-start-failure-very-detailed-message-here"),
            DiagnosticLogBuffer.LogEntry(2_000L, 'E', "HAB", "middle-error-1-with-extra-padding-characters-0123456789"),
            DiagnosticLogBuffer.LogEntry(3_000L, 'E', "HAB", "middle-error-2-with-extra-padding-characters-0123456789"),
            DiagnosticLogBuffer.LogEntry(4_000L, 'E', "ECX", "middle-error-3-with-extra-padding-characters-0123456789"),
            DiagnosticLogBuffer.LogEntry(5_000L, 'E', "ECX", "middle-error-4-with-extra-padding-characters-0123456789"),
            DiagnosticLogBuffer.LogEntry(6_000L, 'E', "HOST", "middle-error-5-with-extra-padding-characters-0123456789"),
            DiagnosticLogBuffer.LogEntry(7_000L, 'E', "DISP", "latest-error-1-with-extra-padding-characters"),
            DiagnosticLogBuffer.LogEntry(8_000L, 'E', "ECX", "latest-error-2-with-extra-padding-characters"),
        )
        val encoded = DiagnosticQrCodec.encode(
            sampleSnapshot(
                rows = manyRows,
                errors = manyErrors,
                modesSummary = "owns=1_route=1_appStates={appStateID~3,entity~1,extra~verylongstringdata1234567890}",
            ),
        )
        assertTrue("Expected <= 1050B, got ${encoded.byteCount}", encoded.byteCount <= DiagnosticQrCodec.MAX_BYTES)
        assertTrue(encoded.truncationLevel >= 1)
        assertTrue(encoded.text.contains("ZPDIAG v1"))
        assertTrue(encoded.text.contains("DISP cnt=11"))
        assertTrue(encoded.text.contains("first-cold-start-failure"))
        assertTrue(encoded.text.contains("more=+"))
    }

    @Test
    fun qrCodeRendererRoundTripsExactPayloadViaZxingReaderWithWhiteQuietZone() {
        val encoded = DiagnosticQrCodec.encode(sampleSnapshot())
        val bitmap: Bitmap = QrCodeRenderer.render(encoded.text, 480)
        assertEquals(bitmap.width, bitmap.height)
        // Quiet zone corners must be pure white (never inverted).
        assertEquals(Color.WHITE, bitmap.getPixel(0, 0))
        assertEquals(Color.WHITE, bitmap.getPixel(bitmap.width - 1, bitmap.height - 1))

        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        val source = RGBLuminanceSource(bitmap.width, bitmap.height, pixels)
        val decoded = QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source)))
        assertEquals(encoded.text, decoded.text)
    }

    @Test
    fun classifierSummaryPassesDiagnosticRedactor() {
        val res = ZeekrDisplayClassifier.classify(
            listOf(
                ZeekrDisplayClassifier.DisplaySnapshot(0, "Built-in", 2560, 1600, 3, true, false),
                ZeekrDisplayClassifier.DisplaySnapshot(5, "HUD-Ext", 1280, 720, 8, true, true),
            ),
        )
        val summary = res.diagnosticSummary()
        assertNotNull(DiagnosticRedactor.redact(summary))
    }

    @Test
    fun collectRunsSafelyOnRobolectricContext() {
        val ctx = RuntimeEnvironment.getApplication()
        val snap = DiagnosticQrCodec.collect(ctx)
        val encoded = DiagnosticQrCodec.encode(snap)
        assertTrue(encoded.byteCount <= DiagnosticQrCodec.MAX_BYTES)
        assertTrue(DiagnosticQrCodec.formatHumanSummary(ctx, snap).isNotBlank())
        if (com.shilapi.xcertplay.host.BuildConfig.IS_ZEEKR) {
            assertNotNull("Expected ZeekrVehicleState.supported(...) to resolve", snap.ultraSupported)
            assertFalse(encoded.text, encoded.text.contains("ULT en=" + (if (snap.ultraEnabled) "1" else "0") + " sup=?"))
        }
    }
}
