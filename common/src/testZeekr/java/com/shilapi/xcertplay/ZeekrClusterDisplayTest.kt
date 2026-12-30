package com.shilapi.xcertplay

import android.hardware.display.DisplayManager
import android.view.Display
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDisplayManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class ZeekrClusterDisplayTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val manager get() = context.getSystemService(DisplayManager::class.java)

    @Test fun matchesZeekr001And007ClusterGeometries() {
        val supported = listOf(
            2560 to 536,  // Zeekr 001
            1920 to 720,  // Zeekr 007
            1920 to 532,  // Zeekr 007
            1920 to 600,  // 007GT / 7X / MIX
            1600 to 600,
            1440 to 540,
            2048 to 720,
            1920 to 480,  // 8155 ZK 仪表屏
        )
        for ((w, h) in supported) {
            assertTrue("expected cluster match for ${w}x$h",
                ZeekrClusterDisplay.matches(1, w, h, Display.FLAG_PRESENTATION))
        }
    }

    @Test fun rejectsHudsRearCenterAndDefaultDisplays() {
        val rejected = listOf(
            1280 to 640,  // 2026 Zeekr 001 AR-HUD (2.00:1)
            1024 to 576,  // Zeekr 001 HUD (1.78:1)
            800 to 480,   // HDMI HUD (1.67:1)
            1920 to 1080, // rear / passenger 16:9
            2560 to 1600, // center screen
            3200 to 2000, // center screen
            1920 to 900,  // height > 820 and ratio < 2.15
            1199 to 480,  // width < 1200
            1920 to 359,  // height < 360
        )
        for ((w, h) in rejected) {
            assertFalse("expected reject for ${w}x$h",
                ZeekrClusterDisplay.matches(1, w, h, Display.FLAG_PRESENTATION))
        }
        assertFalse(ZeekrClusterDisplay.matches(Display.DEFAULT_DISPLAY, 2560, 536, Display.FLAG_PRESENTATION))
        assertFalse(ZeekrClusterDisplay.matches(1, 1920, 720, 0))
    }

    @Test fun matchesNamedClusterAndLegacyDisplayButRejectsHudNames() {
        val clusterId = addDisplay("Cluster Display", "w1100dp-h500dp-mdpi")
        val legacyId = addDisplay("ZK 仪表屏", "w1920dp-h480dp-mdpi")
        val dimId = addDisplay("DIM Projection", "w1100dp-h500dp-mdpi")
        val instrumentId = addDisplay("Instrument Panel", "w1100dp-h500dp-mdpi")
        val hudNameId = addDisplay("Cluster HUD", "w1100dp-h500dp-mdpi")
        val hudSizeId = addDisplay("Cluster Display", "w1280dp-h640dp-mdpi")
        try {
            assertTrue(ZeekrClusterDisplay.matches(manager.getDisplay(clusterId), 1100, 500))
            assertTrue(ZeekrClusterDisplay.matches(manager.getDisplay(legacyId), 1920, 480))
            assertTrue(ZeekrClusterDisplay.matches(manager.getDisplay(dimId), 1100, 500))
            assertTrue(ZeekrClusterDisplay.matches(manager.getDisplay(instrumentId), 1100, 500))
            assertFalse(ZeekrClusterDisplay.matches(manager.getDisplay(hudNameId), 1100, 500))
            assertFalse(ZeekrClusterDisplay.matches(manager.getDisplay(hudSizeId), 1280, 640))
            assertFalse(ZeekrClusterDisplay.matches(manager.getDisplay(Display.DEFAULT_DISPLAY), 2560, 536))
        } finally {
            listOf(clusterId, legacyId, dimId, instrumentId, hudNameId, hudSizeId)
                .forEach(ShadowDisplayManager::removeDisplay)
        }
    }

    @Test fun namedClusterHelperExcludesHudCaseInsensitively() {
        assertTrue(ZeekrClusterDisplay.isNamedCluster("Cluster Display"))
        assertTrue(ZeekrClusterDisplay.isNamedCluster("ZK 仪表屏"))
        assertTrue(ZeekrClusterDisplay.isNamedCluster("dim-nav"))
        assertTrue(ZeekrClusterDisplay.isNamedCluster("Instrument"))
        assertFalse(ZeekrClusterDisplay.isNamedCluster("HUD Cluster"))
        assertFalse(ZeekrClusterDisplay.isNamedCluster("Dim hud"))
        assertFalse(ZeekrClusterDisplay.isNamedCluster("Passenger Screen"))
    }

    private fun addDisplay(name: String, spec: String): Int {
        val id = ShadowDisplayManager.addDisplay(spec, 5)
        shadowOf(manager.getDisplay(id)).apply {
            setName(name)
            setFlags(Display.FLAG_PRESENTATION)
        }
        return id
    }
}
