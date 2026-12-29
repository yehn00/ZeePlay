package com.shilapi.xcertplay.airplay

import android.media.AudioFormat as AndroidAudioFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/** Guards APAC CoreAudio-to-Android channel layout mappings against regressions. */
class ApacChannelLayoutTest {
    @Test fun atmos714LayoutPlacesSideSurroundsBeforeRearSurrounds() {
        val layout = ApacBufferedDecoder.channelLayouts[12582924]
        assertNotNull(layout)
        assertEquals(
            listOf(
                AndroidAudioFormat.CHANNEL_OUT_FRONT_LEFT,
                AndroidAudioFormat.CHANNEL_OUT_FRONT_RIGHT,
                AndroidAudioFormat.CHANNEL_OUT_FRONT_CENTER,
                AndroidAudioFormat.CHANNEL_OUT_LOW_FREQUENCY,
                AndroidAudioFormat.CHANNEL_OUT_SIDE_LEFT,
                AndroidAudioFormat.CHANNEL_OUT_SIDE_RIGHT,
                AndroidAudioFormat.CHANNEL_OUT_BACK_LEFT,
                AndroidAudioFormat.CHANNEL_OUT_BACK_RIGHT,
                AndroidAudioFormat.CHANNEL_OUT_TOP_FRONT_LEFT,
                AndroidAudioFormat.CHANNEL_OUT_TOP_FRONT_RIGHT,
                AndroidAudioFormat.CHANNEL_OUT_TOP_BACK_LEFT,
                AndroidAudioFormat.CHANNEL_OUT_TOP_BACK_RIGHT,
            ),
            layout,
        )
    }

    @Test fun known51LayoutsContainSixUniqueChannels() {
        for (tag in listOf(7929862, 7995398, 8060934, 8126470)) {
            val layout = ApacBufferedDecoder.channelLayouts[tag]
            assertNotNull("missing layout for $tag", layout)
            assertEquals(6, layout!!.size)
            assertEquals(6, layout.toSet().size)
        }
    }
}
