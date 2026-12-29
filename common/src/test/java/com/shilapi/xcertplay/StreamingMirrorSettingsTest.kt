package com.shilapi.xcertplay

import android.util.Size
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StreamingMirrorSettingsTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val settings = StreamingMirrorSettings

    @Test
    fun requiresAnExplicitSecondaryDisplayAndPreservesSelectionWhenDisabled() {
        assertFalse(settings.enabled(context))
        assertTrue(settings.flip(context))
        settings.setCamera(context, "0")
        settings.setDisplay(context, 0)
        assertNull(settings.selection(context))

        settings.setDisplay(context, 2)
        settings.setEnabled(context, true)
        assertTrue(settings.enabled(context))
        settings.setEnabled(context, false)
        assertEquals(StreamingMirrorSettings.Selection("0", 2), settings.selection(context))
    }

    @Test
    fun keepsNotesSeparateAndRestoresTransformSettings() {
        settings.setNote(context, "camera_2", " Rear ")
        settings.setNote(context, "display_2", "Cluster")
        assertEquals("Rear", settings.note(context, "camera_2"))
        assertEquals("Cluster", settings.note(context, "display_2"))
        settings.setNote(context, "camera_2", "")
        assertEquals("", settings.note(context, "camera_2"))
        assertEquals("Cluster", settings.note(context, "display_2"))

        settings.setCrop(context, 2)
        settings.setFlip(context, false)
        assertEquals(1.25f, settings.cropPresets[settings.crop(context)], 0f)
        assertFalse(settings.flip(context))
        settings.setCrop(context, Int.MAX_VALUE)
        assertEquals(1.45f, settings.cropPresets[settings.crop(context)], 0f)
    }

    @Test
    fun fitsTheFullFrameOnAnUltrawideClusterBeforeApplyingCrop() {
        val (x, y) = MirrorFraming.scale(16f / 9, 2560f / 536, 1f, false)
        assertEquals(0.37222f, x, 0.0001f)
        assertEquals(1f, y, 0f)
        val (croppedX, croppedY) = MirrorFraming.scale(16f / 9, 2560f / 536, 1.45f, true)
        assertEquals(-0.53972f, croppedX, 0.0001f)
        assertEquals(1.45f, croppedY, 0f)
        assertEquals(
            Size(1920, 960),
            MirrorFraming.previewSize(
                listOf(Size(3840, 2160), Size(1920, 1080), Size(1920, 960), Size(1280, 720)),
                2560, 536,
            ),
        )
    }
}
