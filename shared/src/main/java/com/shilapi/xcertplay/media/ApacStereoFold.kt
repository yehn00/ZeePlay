package com.shilapi.xcertplay.media

import android.media.AudioFormat
import kotlin.math.roundToInt

/**
 * APAC multichannel-to-stereo fold, used only when the head unit rejects the
 * multichannel AudioTrack mask; the same stream then continues in stereo.
 *
 * Channels arrive in Android positional-mask order (ascending channel bit),
 * which is the order the APAC decoder reorders its output into; for
 * 5.1 that is FL, FR, FC, LFE, BL, BR. Coefficients are fixed:
 *
 *     L = MASTER_GAIN * (FL + 0.7071 * FC + 0.7071 * BL)
 *     R = MASTER_GAIN * (FR + 0.7071 * FC + 0.7071 * BR)
 *
 * Front channels pass at unity, centre and same-side surround/side/height
 * channels at 1/sqrt(2) (-3 dB, constant power), opposite-side channels are
 * excluded, and LFE is dropped rather than folded (bass management belongs to
 * the car; folding full-scale LFE into both sides would only consume headroom).
 *
 * Loudness: MASTER_GAIN = sqrt(2) - 1 = 1 / (1 + 2 * 0.7071), so a coherent
 * full-scale 5.1 signal lands exactly at full scale and never clips, at the
 * cost of front-only material sitting 7.7 dB below the multichannel level.
 * Wider layouts (7.1, 7.1.4) reuse the same coefficients, so their coherent
 * full-scale sum exceeds full scale (1.29x / 1.88x) and hard-clips in
 * [writeSample] instead of wrapping. That behaviour is deliberately unchanged:
 * renormalising per layout would drop those paths by several dB, which needs
 * in-car A/B evidence before it can be called a gain. Pinned by
 * ApacStereoFoldTest.
 */
internal class ApacStereoFold(channelMask: Int) {
    private val channels = (0..30).map { 1 shl it }.filter { channelMask and it != 0 }
    private val left = weights(LEFT, AudioFormat.CHANNEL_OUT_FRONT_LEFT)
    private val right = weights(RIGHT, AudioFormat.CHANNEL_OUT_FRONT_RIGHT)

    private fun weights(side: Int, front: Int): FloatArray = FloatArray(channels.size) { index ->
        val channel = channels[index]
        when {
            channel == front -> FRONT_WEIGHT
            channel == AudioFormat.CHANNEL_OUT_LOW_FREQUENCY -> 0f
            channel == AudioFormat.CHANNEL_OUT_FRONT_CENTER || channel and side != 0 ->
                CENTRE_AND_SURROUND_WEIGHT
            else -> 0f
        }
    }

    /** The buffered stream carries signed big-endian samples; AudioTrack expects little-endian PCM. */
    fun pcm(rtp: ByteArray, skipFrames: Int = 0): ByteArray {
        val frameBytes = channels.size * 2
        val frames = (rtp.size - 12) / frameBytes
        return ByteArray((frames - skipFrames) * 4).also { stereo ->
            for (frame in skipFrames until frames) {
                var leftSample = 0f
                var rightSample = 0f
                for (channel in channels.indices) {
                    val offset = 12 + frame * frameBytes + channel * 2
                    val sample = (rtp[offset].toInt() shl 8) or (rtp[offset + 1].toInt() and 255)
                    leftSample += sample * left[channel]
                    rightSample += sample * right[channel]
                }
                val out = (frame - skipFrames) * 4
                writeSample(stereo, out, leftSample)
                writeSample(stereo, out + 2, rightSample)
            }
        }
    }

    private fun writeSample(output: ByteArray, offset: Int, sample: Float) {
        val value = (sample * MASTER_GAIN).roundToInt().coerceIn(-32768, 32767)
        output[offset] = value.toByte()
        output[offset + 1] = (value shr 8).toByte()
    }

    private companion object {
        const val FRONT_WEIGHT = 1f
        const val CENTRE_AND_SURROUND_WEIGHT = 0.70710677f // 1/sqrt(2)
        const val MASTER_GAIN = 0.41421354f // sqrt(2) - 1 = 1 / (1 + 2/sqrt(2))

        val LEFT = AudioFormat.CHANNEL_OUT_FRONT_LEFT or AudioFormat.CHANNEL_OUT_BACK_LEFT or
            AudioFormat.CHANNEL_OUT_SIDE_LEFT or AudioFormat.CHANNEL_OUT_TOP_FRONT_LEFT or
            AudioFormat.CHANNEL_OUT_TOP_BACK_LEFT
        val RIGHT = AudioFormat.CHANNEL_OUT_FRONT_RIGHT or AudioFormat.CHANNEL_OUT_BACK_RIGHT or
            AudioFormat.CHANNEL_OUT_SIDE_RIGHT or AudioFormat.CHANNEL_OUT_TOP_FRONT_RIGHT or
            AudioFormat.CHANNEL_OUT_TOP_BACK_RIGHT
    }
}
