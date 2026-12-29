package com.shilapi.xcertplay.media

import android.media.AudioFormat
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pins the fixed APAC stereo fold: L = 0.4142 * (FL + 0.7071 * FC + 0.7071 * BL),
 * mirrored for R, LFE dropped. Expected values are the exact rounded results of
 * those coefficients, so a coefficient or gain change fails here first.
 */
class ApacStereoFoldTest {
    // 5.1 frames in Android positional-mask order: FL, FR, FC, LFE, BL, BR.
    private fun fold51(vararg frames: IntArray, skipFrames: Int = 0): ShortArray =
        stereo(ApacStereoFold(AudioFormat.CHANNEL_OUT_5POINT1).pcm(rtp(*frames), skipFrames))

    private fun rtp(vararg frames: IntArray): ByteArray {
        val bytes = ByteArray(12 + frames.sumOf { it.size } * 2)
        var offset = 12
        for (frame in frames) for (sample in frame) {
            bytes[offset] = (sample shr 8).toByte() // big-endian, as on the wire
            bytes[offset + 1] = sample.toByte()
            offset += 2
        }
        return bytes
    }

    private fun stereo(pcm: ByteArray): ShortArray = ShortArray(pcm.size / 2) { index ->
        ((pcm[index * 2].toInt() and 255) or (pcm[index * 2 + 1].toInt() shl 8)).toShort()
    }

    @Test fun frontChannelsPassAtMasterGainToTheirOwnSideOnly() {
        // 10000 * 0.41421354 = 4142.1; no leakage into the opposite side.
        assertArrayEquals(shortArrayOf(4142, 0), fold51(intArrayOf(10000, 0, 0, 0, 0, 0)))
        assertArrayEquals(shortArrayOf(0, 4142), fold51(intArrayOf(0, 10000, 0, 0, 0, 0)))
    }

    @Test fun centreFoldsEquallyIntoBothSidesAtMinusThreeDb() {
        // 10000 * 0.70710677 * 0.41421354 = 2928.9.
        assertArrayEquals(shortArrayOf(2929, 2929), fold51(intArrayOf(0, 0, 10000, 0, 0, 0)))
    }

    @Test fun surroundsFoldIntoTheirOwnSideAtMinusThreeDb() {
        assertArrayEquals(shortArrayOf(2929, 0), fold51(intArrayOf(0, 0, 0, 0, 10000, 0)))
        assertArrayEquals(shortArrayOf(0, 2929), fold51(intArrayOf(0, 0, 0, 0, 0, 10000)))
    }

    @Test fun lfeIsDroppedNotFolded() {
        assertArrayEquals(shortArrayOf(0, 0), fold51(intArrayOf(0, 0, 0, 32767, 0, 0)))
        assertArrayEquals(shortArrayOf(0, 0), fold51(intArrayOf(0, 0, 0, -32768, 0, 0)))
    }

    @Test fun mixedFrameMatchesTheFixedCoefficients() {
        // L = 0.4142 * (1000 + 0.7071 * 2000 + 0.7071 * 4000) = 2171.6
        // R = 0.4142 * (-1000 + 0.7071 * 2000 - 0.7071 * 4000) = -1000.0, LFE ignored.
        assertArrayEquals(
            shortArrayOf(2172, -1000),
            fold51(intArrayOf(1000, -1000, 2000, 32000, 4000, -4000)),
        )
    }

    @Test fun coherentFullScale51LandsExactlyAtFullScaleWithoutClipping() {
        // (1 + 2 * 0.7071) * 0.4142 = 1, so the worst-case sum neither clips nor
        // leaves headroom; this identity is the loudness contract of the fold.
        assertArrayEquals(shortArrayOf(32767, 32767), fold51(IntArray(6) { 32767 }))
        assertArrayEquals(shortArrayOf(-32768, -32768), fold51(IntArray(6) { -32768 }))
    }

    @Test fun skipFramesDropsAlreadyWrittenFrames() {
        val out = fold51(
            intArrayOf(10000, 0, 0, 0, 0, 0),
            intArrayOf(0, 10000, 0, 0, 0, 0),
            skipFrames = 1,
        )
        assertArrayEquals(shortArrayOf(0, 4142), out)
    }

    @Test fun sideChannelsUseTheSameSurroundWeight() {
        // 7.1 mask order: FL, FR, FC, LFE, BL, BR, SL, SR.
        val fold = ApacStereoFold(AudioFormat.CHANNEL_OUT_7POINT1_SURROUND)
        val left = stereo(fold.pcm(rtp(intArrayOf(0, 0, 0, 0, 0, 0, 10000, 0))))
        val right = stereo(fold.pcm(rtp(intArrayOf(0, 0, 0, 0, 0, 0, 0, 10000))))
        assertArrayEquals(shortArrayOf(2929, 0), left)
        assertArrayEquals(shortArrayOf(0, 2929), right)
    }

    @Test fun widerLayoutsClipAtFullScaleInsteadOfWrapping() {
        // 7.1 reuses the 5.1 gain, so a coherent full-scale sum (1.29x) exceeds
        // full scale; it must saturate, never wrap to the opposite sign.
        val fold = ApacStereoFold(AudioFormat.CHANNEL_OUT_7POINT1_SURROUND)
        val out = stereo(fold.pcm(rtp(IntArray(8) { 32767 })))
        assertEquals(32767, out[0].toInt())
        assertEquals(32767, out[1].toInt())
    }
}
