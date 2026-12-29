package com.shilapi.xcertplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], manifest = Config.NONE)
class ZeekrHudSettingsTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Before
    fun clearPrefs() {
        context.getSharedPreferences("zeekr_hud", 0).edit().clear().commit()
    }

    @Test
    fun mapStreamSizeMatchesOriginal1024x576FormulaPixelForPixel() {
        for (pct in listOf(20, 30, 38, 50, 75, 100, 125, 150, 180)) {
            ZeekrHudSettings.setLayoutSizePercent(context, ZeekrHudSettings.MODE_MAP, pct)
            val clamped = pct.coerceIn(38, 150)
            fun r16(v: Int) = ((v + 8) / 16) * 16
            val expected = r16(640 * clamped / 100).coerceAtLeast(240) to r16(576 * clamped / 100).coerceAtLeast(208)
            assertEquals("no-arg pct=$pct", expected, ZeekrHudSettings.mapStreamSize(context))
            assertEquals("explicit 1024x576 pct=$pct", expected, ZeekrHudSettings.mapStreamSize(context, 1024, 576))
        }
    }

    @Test
    fun mapStreamSizeAdaptsOtherPanelsWith16AlignmentAndMinimumFloor() {
        ZeekrHudSettings.setLayoutSizePercent(context, ZeekrHudSettings.MODE_MAP, 30) // clamped to 38
        val small = ZeekrHudSettings.mapStreamSize(context, 800, 480)
        assertEquals(0, small.first % 16)
        assertEquals(0, small.second % 16)
        assertTrue(small.first >= 240)
        assertTrue(small.second >= 208)

        ZeekrHudSettings.setLayoutSizePercent(context, ZeekrHudSettings.MODE_MAP, 100)
        val wide = ZeekrHudSettings.mapStreamSize(context, 3072, 864)
        assertEquals(0, wide.first % 16)
        assertEquals(0, wide.second % 16)
        assertEquals(1920 to 864, wide)
    }
}
