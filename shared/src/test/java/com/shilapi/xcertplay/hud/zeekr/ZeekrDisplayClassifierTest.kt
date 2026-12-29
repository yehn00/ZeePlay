package com.shilapi.xcertplay.hud.zeekr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ZeekrDisplayClassifierTest {
    private val F_PRES = ZeekrDisplayClassifier.FLAG_PRESENTATION
    private val F_PRIV = ZeekrDisplayClassifier.FLAG_PRIVATE

    private fun primary() = ZeekrDisplayClassifier.DisplaySnapshot(
        id = 0, name = "Built-in Screen", width = 2560, height = 1600, flags = 0x3, isValid = true, inPresentationCategory = false,
    )

    private fun cluster() = ZeekrDisplayClassifier.DisplaySnapshot(
        id = 1, name = "ClusterDisplay", width = 2560, height = 536, flags = F_PRES, isValid = true, inPresentationCategory = true,
    )

    @Test fun standard001ThreeScreensPicks1024x576HudViaL2() {
        val hud = ZeekrDisplayClassifier.DisplaySnapshot(
            id = 2, name = "DSI-1", width = 1024, height = 576, flags = F_PRES, isValid = true, inPresentationCategory = true,
        )
        val res = ZeekrDisplayClassifier.classify(listOf(primary(), cluster(), hud))
        assertEquals(2, res.selected?.id)
        assertEquals(ZeekrDisplayClassifier.MatchLevel.L2_SIZE, res.level)
        assertTrue(res.unclassifiedPresentations.isEmpty())
    }

    @Test fun legacyFirmware1024x576WithoutPresentationFlagStillMatchesWithoutRegression() {
        val legacyHud = ZeekrDisplayClassifier.DisplaySnapshot(
            id = 3, name = "Display-3", width = 1024, height = 576, flags = 0, isValid = true, inPresentationCategory = false,
        )
        val res = ZeekrDisplayClassifier.classify(listOf(primary(), cluster(), legacyHud))
        assertEquals(3, res.selected?.id)
        assertEquals(ZeekrDisplayClassifier.MatchLevel.L2_LEGACY, res.level)
    }

    @Test fun l1StrongNameMatchIsCompletelyIndependentOfResolution() {
        val sizesAndNames = listOf(
            Triple("Zeekr-HUD", 1280, 720),
            Triple("head-up", 1920, 720),
            Triple("windshield", 3072, 864),
            Triple("ARHUD-Panel", 1600, 600),
            Triple("whud_ext", 800, 320),
        )
        for ((name, w, h) in sizesAndNames) {
            val candidate = ZeekrDisplayClassifier.DisplaySnapshot(
                id = 7, name = name, width = w, height = h, flags = F_PRES, isValid = true, inPresentationCategory = true,
            )
            val res = ZeekrDisplayClassifier.classify(listOf(primary(), cluster(), candidate))
            assertEquals("Expected L1 for $name (${w}x$h)", 7, res.selected?.id)
            assertEquals("Expected L1_NAME for $name (${w}x$h)", ZeekrDisplayClassifier.MatchLevel.L1_NAME, res.level)
        }
    }

    @Test fun zeekr2026Selects1280x640HudDespiteGenericHdmiNameAndLeaves1920x1080RearScreenAlone() {
        val primary2026 = ZeekrDisplayClassifier.DisplaySnapshot(
            id = 0, name = "内置屏幕", width = 3200, height = 2000, flags = 0x83, isValid = true, inPresentationCategory = false,
        )
        val hdmiRear = ZeekrDisplayClassifier.DisplaySnapshot(
            id = 2, name = "HDMI 屏幕", width = 1920, height = 1080, flags = 0x8b, isValid = true, inPresentationCategory = true,
        )
        val hdmiCluster = ZeekrDisplayClassifier.DisplaySnapshot(
            id = 3, name = "HDMI 屏幕", width = 2560, height = 536, flags = 0x8b, isValid = true, inPresentationCategory = true,
        )
        val hdmiHud = ZeekrDisplayClassifier.DisplaySnapshot(
            id = 4, name = "HDMI 屏幕", width = 1280, height = 640, flags = 0x8b, isValid = true, inPresentationCategory = true,
        )
        val res = ZeekrDisplayClassifier.classify(listOf(primary2026, hdmiRear, hdmiCluster, hdmiHud))
        assertEquals(4, res.selected?.id)
        assertEquals(ZeekrDisplayClassifier.MatchLevel.L2_SIZE, res.level)
        val reasons = res.entries.associate { it.snapshot.id to it.reason }
        assertEquals("unclass_pres", reasons[2])
        assertEquals("excl:cluster_geom", reasons[3])
        assertEquals("sel:L2", reasons[4])
    }

    @Test fun unknown2026PresentationSizeIsNeverAutoSelectedAndIsReportedAsUnclassified() {
        val unknownPres = ZeekrDisplayClassifier.DisplaySnapshot(
            id = 5, name = "DSI-2", width = 3072, height = 864, flags = F_PRES, isValid = true, inPresentationCategory = true,
        )
        val res = ZeekrDisplayClassifier.classify(listOf(primary(), cluster(), unknownPres))
        assertNull(res.selected)
        assertEquals(ZeekrDisplayClassifier.MatchLevel.NONE, res.level)
        assertEquals(1, res.unclassifiedPresentations.size)
        val unclass = res.unclassifiedPresentations.single()
        assertEquals(5, unclass.snapshot.id)
        assertEquals(3072, unclass.snapshot.width)
        assertEquals(864, unclass.snapshot.height)
        assertEquals("unclass_pres", unclass.reason)
        val diag = res.diagnosticSummary()
        assertTrue(diag.contains("id=5"))
        assertTrue(diag.contains("3072x864"))
        assertTrue(diag.contains("f=0x8"))
        assertTrue(diag.contains("r=unclass_pres"))
    }

    @Test fun hudNameWithExclusionWordOrWithoutPresentationFlagOrPrivateIsRejected() {
        val mirrorHud = ZeekrDisplayClassifier.DisplaySnapshot(
            id = 4, name = "mirror-hud", width = 1024, height = 576, flags = F_PRES, isValid = true, inPresentationCategory = true,
        )
        val clusterHud = ZeekrDisplayClassifier.DisplaySnapshot(
            id = 5, name = "cluster-hud", width = 1280, height = 720, flags = F_PRES, isValid = true, inPresentationCategory = true,
        )
        val rearHud = ZeekrDisplayClassifier.DisplaySnapshot(
            id = 6, name = "rear-hud", width = 1280, height = 720, flags = F_PRES, isValid = true, inPresentationCategory = true,
        )
        val virtualHud = ZeekrDisplayClassifier.DisplaySnapshot(
            id = 7, name = "virtual-hud", width = 1280, height = 720, flags = F_PRES, isValid = true, inPresentationCategory = true,
        )
        val privateHud = ZeekrDisplayClassifier.DisplaySnapshot(
            id = 8, name = "hud-private", width = 1280, height = 720, flags = F_PRES or F_PRIV, isValid = true, inPresentationCategory = true,
        )
        val noFlagHud = ZeekrDisplayClassifier.DisplaySnapshot(
            id = 9, name = "external-hud", width = 1280, height = 720, flags = 0, isValid = true, inPresentationCategory = false,
        )
        val res = ZeekrDisplayClassifier.classify(
            listOf(primary(), mirrorHud, clusterHud, rearHud, virtualHud, privateHud, noFlagHud),
        )
        assertNull(res.selected)
        assertEquals(ZeekrDisplayClassifier.MatchLevel.NONE, res.level)
        val reasons = res.entries.associate { it.snapshot.id to it.reason }
        assertEquals("excl:mirror", reasons[4])
        assertEquals("excl:cluster", reasons[5])
        assertEquals("excl:rear", reasons[6])
        assertEquals("excl:virtual", reasons[7])
        assertEquals("private_flag", reasons[8])
        assertEquals("no_pres_flag", reasons[9])
    }

    @Test fun multiple800x480HdmiDisplaysAreNotPickedAmbiguously() {
        val hdmi1 = ZeekrDisplayClassifier.DisplaySnapshot(
            id = 10, name = "HDMI-1", width = 800, height = 480, flags = F_PRES, isValid = true, inPresentationCategory = true,
        )
        val hdmi2 = ZeekrDisplayClassifier.DisplaySnapshot(
            id = 11, name = "HDMI-2", width = 800, height = 480, flags = F_PRES, isValid = true, inPresentationCategory = true,
        )
        val ambiguous = ZeekrDisplayClassifier.classify(listOf(primary(), hdmi1, hdmi2))
        assertNull(ambiguous.selected)
        assertEquals(ZeekrDisplayClassifier.MatchLevel.NONE, ambiguous.level)
        assertEquals(2, ambiguous.unclassifiedPresentations.size)
        assertTrue(ambiguous.unclassifiedPresentations.all { it.reason == "ambig_hdmi" })

        val single = ZeekrDisplayClassifier.classify(listOf(primary(), hdmi1))
        assertNotNull(single.selected)
        assertEquals(10, single.selected?.id)
        assertEquals(ZeekrDisplayClassifier.MatchLevel.L3_HDMI, single.level)
    }

    @Test fun diagnosticSummaryAvoidsRedactorDroppedKeys() {
        val hud = ZeekrDisplayClassifier.DisplaySnapshot(
            id = 2, name = "MyDeviceName=Secret", width = 1280, height = 720, flags = F_PRES, isValid = true, inPresentationCategory = true,
        )
        val summary = ZeekrDisplayClassifier.classify(listOf(primary(), hud)).diagnosticSummary()
        assertFalse(summary.contains("name=", ignoreCase = true))
        assertFalse(summary.contains("token=", ignoreCase = true))
        assertTrue(summary.contains("nm="))
    }
}
