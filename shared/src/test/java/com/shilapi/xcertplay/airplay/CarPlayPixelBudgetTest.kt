package com.shilapi.xcertplay.airplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CarPlayPixelBudgetTest {
    private val main = AirPlayDisplayConfig(
        widthPixels = 2560, heightPixels = 1600, widthPhysicalMm = 340, heightPhysicalMm = 212,
        safeArea = AirPlayInsets(top = 40, bottom = 80, left = 100, right = 100),
        viewAreas = listOf(AirPlayViewArea(width = 2560, height = 1600)),
    )
    private val cluster = AirPlayDisplayConfig(widthPixels = 1920, heightPixels = 720)

    @Test fun fullTierDeclaresExactlyWhatWasDeclaredBefore() {
        val (declaredMain, declaredCluster) = CarPlayPixelBudget.apply(main, cluster, CarPlayPixelBudget.Tier.FULL)
        assertSame(main, declaredMain)
        assertSame(cluster, declaredCluster)
        assertEquals(CarPlayPixelBudget.Tier.FULL, CarPlayPixelBudget.DEFAULT)
    }

    @Test fun aPairAlreadyWithinBudgetIsUnchanged() {
        val small = AirPlayDisplayConfig(widthPixels = 1280, heightPixels = 720)
        val (declaredMain, declaredCluster) =
            CarPlayPixelBudget.apply(small, null, CarPlayPixelBudget.Tier.MP_2_7)
        assertSame(small, declaredMain)
        assertNull(declaredCluster)
    }

    @Test fun lowerTierCapsMainPlusClusterTotalAndKeepsEvenDimensions() {
        val (declaredMain, declaredCluster) =
            CarPlayPixelBudget.apply(main, cluster, CarPlayPixelBudget.Tier.MP_3_7)
        assertEquals(2102, declaredMain.widthPixels)
        assertEquals(1314, declaredMain.heightPixels)
        assertEquals(1576, declaredCluster!!.widthPixels)
        assertEquals(590, declaredCluster.heightPixels)
        assertTrue(CarPlayPixelBudget.totalPixels(declaredMain, declaredCluster) <= 3_700_000L)
        listOf(declaredMain, declaredCluster).forEach {
            assertEquals(0, it.widthPixels % 2)
            assertEquals(0, it.heightPixels % 2)
        }
    }

    @Test fun lowestTierShrinksFurtherWithoutAClusterToo() {
        val (declaredMain, declaredCluster) =
            CarPlayPixelBudget.apply(main, cluster, CarPlayPixelBudget.Tier.MP_2_7)
        assertEquals(1796, declaredMain.widthPixels)
        assertEquals(1122, declaredMain.heightPixels)
        assertEquals(1346, declaredCluster!!.widthPixels)
        assertEquals(504, declaredCluster.heightPixels)
        assertTrue(CarPlayPixelBudget.totalPixels(declaredMain, declaredCluster) <= 2_700_000L)

        val (solo, noCluster) = CarPlayPixelBudget.apply(main, null, CarPlayPixelBudget.Tier.MP_2_7)
        assertNull(noCluster)
        assertTrue(CarPlayPixelBudget.totalPixels(solo, null) <= 2_700_000L)
        assertTrue(solo.widthPixels > declaredMain.widthPixels)
    }

    @Test fun shrinkingScalesInsetsAndViewAreasButNotPhysicalSize() {
        val (declaredMain, _) = CarPlayPixelBudget.apply(main, cluster, CarPlayPixelBudget.Tier.MP_3_7)
        assertEquals(main.widthPhysicalMm, declaredMain.widthPhysicalMm)
        assertEquals(main.heightPhysicalMm, declaredMain.heightPhysicalMm)
        val safeArea = declaredMain.safeArea!!
        assertTrue(safeArea.left in 1 until main.safeArea!!.left)
        assertTrue(safeArea.left + safeArea.right < declaredMain.widthPixels)
        assertTrue(safeArea.top + safeArea.bottom < declaredMain.heightPixels)
        assertEquals(declaredMain.widthPixels, declaredMain.viewAreas!!.single().width)
        assertEquals(declaredMain.heightPixels, declaredMain.viewAreas!!.single().height)
    }

    @Test fun unknownStoredTierFallsBackToFull() {
        assertEquals(CarPlayPixelBudget.Tier.FULL, CarPlayPixelBudget.fromName(null))
        assertEquals(CarPlayPixelBudget.Tier.FULL, CarPlayPixelBudget.fromName("MP_9_9"))
        assertEquals(CarPlayPixelBudget.Tier.MP_3_7, CarPlayPixelBudget.fromName("MP_3_7"))
    }
}
