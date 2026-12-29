package com.shilapi.xcertplay.media

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure-Kotlin stereo-to-surround PCM16 linear matrix upmixer with surround high-pass guards,
 * optional LFE low-pass extraction with clean-bass envelope compression, 8 ms decorrelation delay
 * lines, and a soft-knee limiter.
 *
 * Output channel layouts match standard WAVE / Android order:
 * - [Mode.OFF]: `FL, FR` (2 channels, passthrough)
 * - [Mode.SURROUND_5_1]: `FL, FR, FC, LFE, BL, BR` (6 channels)
 * - [Mode.SURROUND_7_1]: `FL, FR, FC, LFE, BL, BR, SL, SR` (8 channels)
 *
 * Steady-state processing allocates zero objects. Instances hold filter/delay state for one stream
 * and are intended to be driven from a single audio thread.
 */
class SurroundUpmixer(
    sampleRate: Int = DEFAULT_SAMPLE_RATE,
    @Volatile var enabled: Boolean = false,
    @Volatile var mode: Mode = Mode.OFF,
    @Volatile var lfeEnabled: Boolean = true,
    @Volatile var softLimiterEnabled: Boolean = true,
) {
    enum class Mode(val channels: Int) {
        OFF(STEREO_CHANNELS),
        SURROUND_5_1(CHANNELS_5_1),
        SURROUND_7_1(CHANNELS_7_1),
    }

    init {
        require(sampleRate > 0) { "sampleRate must be > 0, was $sampleRate" }
    }

    val sampleRate: Int = sampleRate

    /** Number of interleaved channels emitted for the current [enabled] and [mode] settings. */
    val outputChannels: Int
        get() = if (enabled) mode.channels else STEREO_CHANNELS

    /** Returns the required output `ShortArray` length in samples for [inputFrames] stereo frames. */
    fun outputSamplesFor(inputFrames: Int): Int {
        require(inputFrames >= 0) { "inputFrames must be >= 0, was $inputFrames" }
        return inputFrames * outputChannels
    }

    private val centerAlpha: Float
    private val lfeEnvAttack: Float
    private val lfeEnvRelease: Float
    private val lfeGainSmoothAlpha: Float

    private val lfeB0: Double
    private val lfeB1: Double
    private val lfeB2: Double
    private val lfeA1: Double
    private val lfeA2: Double

    private val rearSideDelay: FloatArray
    private val rearMidDelay: FloatArray
    private val midHighPass: SurroundHighPass
    private val sideHighPass: SurroundHighPass

    private var cursor = 0
    private var centerLow = 0f
    private var lfeZ1 = 0.0
    private var lfeZ2 = 0.0
    private var lfeEnv = 0f
    private var lfeSmoothCompGain = 1f

    init {
        val sr = sampleRate.toDouble()
        val maxCutoff = 0.4 * sr
        centerAlpha = (1.0 - exp((-2.0 * PI * min(75.0, maxCutoff)) / sr)).toFloat()

        lfeEnvAttack = (1.0 - exp(-1.0 / (0.012 * sr))).toFloat()
        lfeEnvRelease = (1.0 - exp(-1.0 / (0.220 * sr))).toFloat()
        lfeGainSmoothAlpha = (1.0 - exp(-1.0 / (0.015 * sr))).toFloat()

        val lfeW = (2.0 * PI * min(80.0, maxCutoff)) / sr
        val lfeCos = cos(lfeW)
        val lfeSin = sin(lfeW) / 1.3
        val lfeInvA0 = 1.0 / (1.0 + lfeSin)
        val oneMinusCos = 1.0 - lfeCos
        lfeB0 = 0.5 * oneMinusCos * lfeInvA0
        lfeB1 = oneMinusCos * lfeInvA0
        lfeB2 = lfeB0
        lfeA1 = -2.0 * lfeCos * lfeInvA0
        lfeA2 = (1.0 - lfeSin) * lfeInvA0

        val delayLength = ((sampleRate.toLong() * DECORRELATION_DELAY_MS) / 1000L).toInt().coerceAtLeast(1)
        rearSideDelay = FloatArray(delayLength)
        rearMidDelay = FloatArray(delayLength)

        midHighPass = SurroundHighPass(sampleRate, MID_SURROUND_HP_HZ)
        sideHighPass = SurroundHighPass(sampleRate, SIDE_SURROUND_HP_HZ)
    }

    /** Clears all filter and decorrelation delay state. */
    fun reset() {
        rearSideDelay.fill(0f)
        rearMidDelay.fill(0f)
        cursor = 0
        centerLow = 0f
        lfeZ1 = 0.0
        lfeZ2 = 0.0
        lfeEnv = 0f
        lfeSmoothCompGain = 1f
        midHighPass.reset()
        sideHighPass.reset()
    }

    /**
     * Processes [inputFrames] interleaved stereo PCM16 frames from [input] (starting at
     * [inputOffset]) into [output] (starting at [outputOffset]).
     *
     * When [enabled] is `false` or [mode] is [Mode.OFF], stereo samples are copied unchanged.
     * In-place operation (`input === output`) is supported only for passthrough mode.
     *
     * @return the number of interleaved PCM16 samples written to [output].
     */
    fun process(
        input: ShortArray,
        output: ShortArray,
        inputFrames: Int = (input.size) / STEREO_CHANNELS,
        inputOffset: Int = 0,
        outputOffset: Int = 0,
    ): Int {
        require(inputFrames >= 0) { "inputFrames must be >= 0, was $inputFrames" }
        require(inputOffset >= 0 && inputOffset <= input.size - inputFrames * STEREO_CHANNELS) {
            "input range out of bounds: offset=$inputOffset frames=$inputFrames size=${input.size}"
        }
        val activeMode = if (enabled) mode else Mode.OFF
        val outChannels = activeMode.channels
        val outSamples = inputFrames * outChannels
        require(outputOffset >= 0 && outputOffset <= output.size - outSamples) {
            "output range out of bounds: offset=$outputOffset needed=$outSamples size=${output.size}"
        }
        if (inputFrames == 0) return 0

        if (activeMode == Mode.OFF) {
            if (input !== output || inputOffset != outputOffset) {
                input.copyInto(output, outputOffset, inputOffset, inputOffset + outSamples)
            }
            return outSamples
        }

        require(input !== output) { "in-place upmixing from stereo to $outChannels channels is not supported" }

        val delayLen = rearSideDelay.size
        val halfDelay = delayLen / 2
        val useLfe = lfeEnabled
        val useSoftLimit = softLimiterEnabled

        var localCursor = cursor
        var localCenterLow = centerLow
        var localLfeZ1 = lfeZ1
        var localLfeZ2 = lfeZ2
        var localLfeEnv = lfeEnv
        var localLfeGain = lfeSmoothCompGain

        val lfeB0 = this.lfeB0
        val lfeB1 = this.lfeB1
        val lfeB2 = this.lfeB2
        val lfeA1 = this.lfeA1
        val lfeA2 = this.lfeA2
        val envAttack = lfeEnvAttack
        val envRelease = lfeEnvRelease
        val gainSmooth = lfeGainSmoothAlpha
        val centerAlpha = this.centerAlpha
        val sideDelay = rearSideDelay
        val midDelay = rearMidDelay
        val midHp = midHighPass
        val sideHp = sideHighPass

        var inIdx = inputOffset
        var outIdx = outputOffset

        for (frame in 0 until inputFrames) {
            val left = input[inIdx].toFloat()
            val right = input[inIdx + 1].toFloat()
            inIdx += STEREO_CHANNELS

            val mid = (left + right) * 0.5f
            val side = (left - right) * 0.5f

            // Bass-managed center channel (low-frequency energy anchored to LFE/mains).
            localCenterLow += (mid - localCenterLow) * centerAlpha
            val center = mid - localCenterLow

            // Optional LFE low-pass extraction with clean-bass envelope compression.
            val lfeSample: Float
            if (useLfe) {
                // Double precision prevents pole-near-unit-circle cancellation drift at 80 Hz / 48 kHz.
                val midD = mid.toDouble()
                val filteredD = lfeB0 * midD + localLfeZ1
                localLfeZ1 = lfeB1 * midD - lfeA1 * filteredD + localLfeZ2
                localLfeZ2 = lfeB2 * midD - lfeA2 * filteredD
                val filtered = filteredD.toFloat()
                val absLfe = abs(filtered)
                val coeff = if (absLfe > localLfeEnv) envAttack else envRelease
                localLfeEnv += (absLfe - localLfeEnv) * coeff
                val targetGain = if (localLfeEnv > CLEAN_LFE_THRESHOLD) {
                    val excess = localLfeEnv - CLEAN_LFE_THRESHOLD
                    val compressed = CLEAN_LFE_THRESHOLD +
                        excess / (1f + (CLEAN_LFE_EXCESS_RATIO * excess) / (excess + CLEAN_LFE_KNEE))
                    compressed / localLfeEnv
                } else {
                    1f
                }
                localLfeGain += (targetGain - localLfeGain) * gainSmooth
                lfeSample = filtered * localLfeGain * CLEAN_LFE_BASE_GAIN
            } else {
                lfeSample = 0f
            }

            // High-pass guard prevents bass bleed into surround channels.
            val guardedMid = midHp.process(mid).coerceIn(PCM_MIN_F, PCM_MAX_F)
            val guardedSide = sideHp.process(side).coerceIn(PCM_MIN_F, PCM_MAX_F)

            val rearSide = sideDelay[localCursor]
            val rearMid = midDelay[localCursor]
            var halfIdx = localCursor + halfDelay
            if (halfIdx >= delayLen) halfIdx -= delayLen
            val sideMid = midDelay[halfIdx]

            sideDelay[localCursor] = guardedSide
            midDelay[localCursor] = guardedMid
            localCursor++
            if (localCursor == delayLen) localCursor = 0

            val fl = left * FRONT_GAIN
            val fr = right * FRONT_GAIN
            val fc = center * CENTER_GAIN
            val rearCommon = rearMid * REAR_MID_GAIN
            val rearDiff = rearSide * REAR_SIDE_GAIN
            val bl = rearDiff + rearCommon
            val br = -rearDiff + rearCommon

            output[outIdx] = toPcm16(fl, useSoftLimit)
            output[outIdx + 1] = toPcm16(fr, useSoftLimit)
            output[outIdx + 2] = toPcm16(fc, useSoftLimit)
            output[outIdx + 3] = toPcm16(lfeSample, useSoftLimit)
            output[outIdx + 4] = toPcm16(bl, useSoftLimit)
            output[outIdx + 5] = toPcm16(br, useSoftLimit)

            if (activeMode == Mode.SURROUND_7_1) {
                val sideCommon = sideMid * SIDE_MID_GAIN
                val sideDiff = guardedSide * SIDE_DIFF_GAIN
                output[outIdx + 6] = toPcm16(sideDiff + sideCommon, useSoftLimit)
                output[outIdx + 7] = toPcm16(-sideDiff + sideCommon, useSoftLimit)
            }
            outIdx += outChannels
        }

        cursor = localCursor
        centerLow = localCenterLow
        lfeZ1 = localLfeZ1
        lfeZ2 = localLfeZ2
        lfeEnv = localLfeEnv
        lfeSmoothCompGain = localLfeGain

        return outSamples
    }

    private fun toPcm16(value: Float, softLimit: Boolean): Short {
        val safe = if (value.isFinite()) value else 0f
        val limited = if (softLimit) applySoftKneeLimiter(safe) else safe
        return limited.roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
    }

    /** 2nd-order Butterworth high-pass biquad (Direct Form II Transposed). */
    private class SurroundHighPass(sampleRate: Int, cutoffHz: Double) {
        private val b: Double
        private val a1: Double
        private val a2: Double
        private var z1 = 0.0
        private var z2 = 0.0

        init {
            val w = min(cutoffHz / sampleRate.toDouble(), 0.4) * 2.0 * PI
            val cosW = cos(w)
            val alpha = sin(w) / SQRT2
            val invA0 = 1.0 / (1.0 + alpha)
            b = 0.5 * (1.0 + cosW) * invA0
            a1 = -2.0 * cosW * invA0
            a2 = (1.0 - alpha) * invA0
        }

        fun process(x: Float): Float {
            val d = b * x.toDouble()
            val y = z1 + d
            z1 = (z2 - 2.0 * d) - a1 * y
            z2 = d - a2 * y
            return y.toFloat()
        }

        fun reset() {
            z1 = 0.0
            z2 = 0.0
        }
    }

    companion object {
        const val DEFAULT_SAMPLE_RATE = 48_000
        const val STEREO_CHANNELS = 2
        const val CHANNELS_5_1 = 6
        const val CHANNELS_7_1 = 8

        /**
         * Runtime surround mode applied to new stereo media AudioTracks.
         * Defaults to [Mode.OFF] so stereo-only amplifiers never lose audio.
         * Ordinals: OFF=0, SURROUND_5_1=1, SURROUND_7_1=2.
         */
        @Volatile var defaultMode: Mode = Mode.OFF

        private const val DECORRELATION_DELAY_MS = 8
        private const val MID_SURROUND_HP_HZ = 180.0
        private const val SIDE_SURROUND_HP_HZ = 130.0
        private const val FRONT_GAIN = 0.84f
        private const val CENTER_GAIN = 0.38f
        private const val REAR_SIDE_GAIN = 0.78f
        private const val REAR_MID_GAIN = 0.30f
        private const val SIDE_DIFF_GAIN = 0.65f
        private const val SIDE_MID_GAIN = 0.24f

        private const val CLEAN_LFE_BASE_GAIN = 0.42f
        private const val CLEAN_LFE_THRESHOLD = 6538.0f
        private const val CLEAN_LFE_KNEE = 4115.5f
        private const val CLEAN_LFE_EXCESS_RATIO = 2.5f

        private const val SOFT_KNEE_THRESHOLD = 31200.0f
        private const val SOFT_KNEE_HEADROOM = 1566.0f
        private const val PCM_MIN_F = -32768.0f
        private const val PCM_MAX_F = 32767.0f

        private val SQRT2 = sqrt(2.0)

        /** Applies a smooth soft-knee saturation curve above +/-31200 in PCM16 scale. */
        fun applySoftKneeLimiter(value: Float): Float {
            if (!value.isFinite()) return 0f
            val absValue = abs(value)
            if (absValue <= SOFT_KNEE_THRESHOLD) return value
            val excess = absValue - SOFT_KNEE_THRESHOLD
            val limited = SOFT_KNEE_THRESHOLD + (excess / (excess + SOFT_KNEE_HEADROOM)) * SOFT_KNEE_HEADROOM
            return if (value < 0f) -limited else limited
        }
    }
}
