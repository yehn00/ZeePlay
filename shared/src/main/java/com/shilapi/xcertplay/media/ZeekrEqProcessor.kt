package com.shilapi.xcertplay.media

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure-Kotlin 10-band RBJ biquad equalizer for interleaved PCM16 audio supporting 1..12 channels
 * (including 7.1.4 APAC Dolby Atmos).
 *
 * Band 0 is a low shelf (31 Hz), band 9 is a high shelf (16 kHz), and bands 1..8 are peaking
 * filters spaced at standard ISO octaves (`62, 125, 250, 500, 1k, 2k, 4k, 8k` Hz). A soft-knee
 * limiter guards the output against PCM16 overflow.
 *
 * Steady-state processing allocates zero objects. Instances hold filter history for one stream and
 * are intended to be driven from a single audio thread.
 */
class ZeekrEqProcessor(
    sampleRate: Int = DEFAULT_SAMPLE_RATE,
    @Volatile var enabled: Boolean = false,
    preset: Preset = Preset.FLAT,
) {
    /** Built-in 10-band EQ curves (dB at [BAND_FREQUENCIES_HZ]). */
    enum class Preset(private val gains: DoubleArray) {
        ZEEKR_HARMAN(doubleArrayOf(3.5, 5.0, 2.0, -3.0, -1.0, 0.8, 2.5, 3.5, 2.8, 4.0)),
        FLAT(doubleArrayOf(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)),
        VOCAL(doubleArrayOf(-2.5, -1.8, -0.5, 0.8, 2.2, 3.2, 3.8, 2.2, 1.5, 3.2)),
        BASS_BOOST(doubleArrayOf(6.5, 7.8, 5.0, -3.8, -2.5, -0.5, 2.0, 3.2, 2.8, 3.5)),
        CLASSICAL(doubleArrayOf(2.0, 2.5, 1.5, 0.5, 0.0, 0.5, 1.5, 2.5, 3.5, 4.5)),
        ROCK(doubleArrayOf(4.5, 5.0, 2.5, -1.5, -2.0, 0.5, 2.5, 4.0, 4.5, 4.0)),
        CONCERT(doubleArrayOf(2.5, 3.5, 2.2, -1.5, 1.8, 1.5, 1.8, 4.0, 5.5, 6.8)),
        ;

        /** Returns a copy of this preset's 10 band gains in dB. */
        fun gainsDb(): DoubleArray = gains.copyOf()

        internal fun copyInto(target: DoubleArray) {
            gains.copyInto(target)
        }
    }

    /**
     * When `false`, the 10-band EQ biquads are bypassed while SVC (if active) can still run.
     * Defaults to `true` so callers controlling only [enabled] keep existing behavior.
     */
    @Volatile var eqBandsEnabled: Boolean = true

    private val filters = Array(BAND_COUNT) { MultiChannelBiquad(MAX_CHANNELS) }
    private val gains = DoubleArray(BAND_COUNT)
    private val activeBands = IntArray(BAND_COUNT)
    private var activeBandCount = 0
    private var pcmScratch = ShortArray(0)
    private var smoothedSvcGain = 1.0
    private var svcSmoothAlpha = computeSvcSmoothAlpha(sampleRate.coerceIn(MIN_SAMPLE_RATE, MAX_SAMPLE_RATE))

    private var _sampleRate: Int = sampleRate.coerceIn(MIN_SAMPLE_RATE, MAX_SAMPLE_RATE)

    /** Sample rate in Hz (clamped to `8_000..192_000`). Changing it reconfigures all bands. */
    var sampleRate: Int
        get() = _sampleRate
        set(value) {
            val clamped = value.coerceIn(MIN_SAMPLE_RATE, MAX_SAMPLE_RATE)
            if (clamped != _sampleRate) {
                _sampleRate = clamped
                svcSmoothAlpha = computeSvcSmoothAlpha(clamped)
                reconfigureAllBands()
            }
        }

    private var _preset: Preset? = preset

    /** Currently active built-in preset, or `null` when custom gains have been applied. */
    var preset: Preset?
        get() = _preset
        set(value) {
            val target = value ?: Preset.FLAT
            _preset = target
            target.copyInto(gains)
            reconfigureAllBands()
        }

    /**
     * Per-band EQ gains in dB (`-12.0..+12.0`) corresponding to [BAND_FREQUENCIES_HZ].
     * Assigning a new array clears [preset] to `null` and clamps each band to the valid range.
     */
    var bandGainsDb: DoubleArray
        get() = gains.copyOf()
        set(value) {
            require(value.size == BAND_COUNT) {
                "bandGainsDb must have length $BAND_COUNT, was ${value.size}"
            }
            for (i in 0 until BAND_COUNT) {
                gains[i] = clampGainDb(value[i])
            }
            _preset = null
            reconfigureAllBands()
        }

    init {
        preset.copyInto(gains)
        reconfigureAllBands()
    }

    /** Updates a single band's gain in dB (`-12.0..+12.0`) without heap allocation. */
    fun setBandGainDb(bandIndex: Int, gainDb: Double) {
        require(bandIndex in 0 until BAND_COUNT) {
            "bandIndex must be in 0..${BAND_COUNT - 1}, was $bandIndex"
        }
        val clamped = clampGainDb(gainDb)
        gains[bandIndex] = clamped
        _preset = null
        configureBand(bandIndex, clamped)
        rebuildActiveBands()
    }

    /** Applies a built-in [Preset]. */
    fun applyPreset(preset: Preset) {
        this.preset = preset
    }

    /** Clears filter delay state across all bands and channels, and resets SVC gain smoothing. */
    fun reset() {
        for (i in 0 until BAND_COUNT) {
            filters[i].reset()
        }
        smoothedSvcGain = 1.0
    }

    /** Returns the combined magnitude response of the active EQ curve in dB at [freqHz]. */
    fun magnitudeDb(freqHz: Double): Double {
        var magSq = 1.0
        val sr = _sampleRate.toDouble()
        for (i in 0 until activeBandCount) {
            magSq *= filters[activeBands[i]].magnitudeSquared(freqHz, sr)
        }
        return 10.0 * log10(magSq.coerceAtLeast(1.0e-12))
    }

    /**
     * Processes [frames] interleaved PCM16 frames in place within [samples] starting at [offset].
     *
     * When [enabled] is `false`, or when both EQ bands and SVC are inactive, [samples] is left
     * untouched. SVC ramps smoothly per frame (one gain for all channels) and feeds the soft-knee
     * limiter to avoid clipping.
     */
    fun process(
        samples: ShortArray,
        channels: Int,
        frames: Int = samples.size / channels,
        offset: Int = 0,
    ) {
        require(channels in MIN_CHANNELS..MAX_CHANNELS) {
            "channels must be in $MIN_CHANNELS..$MAX_CHANNELS, was $channels"
        }
        require(frames >= 0) { "frames must be >= 0, was $frames" }
        val totalSamples = frames * channels
        require(offset >= 0 && offset <= samples.size - totalSamples) {
            "sample range out of bounds: offset=$offset count=$totalSamples size=${samples.size}"
        }
        val targetSvcDb = if (svcEnabled) svcGainDb(currentSpeedKph) else 0.0
        val targetSvcGain = if (targetSvcDb > 0.0) 10.0.pow(targetSvcDb / 20.0) else 1.0
        val svcActive = targetSvcGain != 1.0 || abs(smoothedSvcGain - 1.0) > SVC_SETTLE_EPSILON
        val runEq = eqBandsEnabled && activeBandCount > 0
        if (!enabled || frames == 0 || (!runEq && !svcActive)) {
            if (!svcActive) smoothedSvcGain = 1.0
            return
        }

        val filters = this.filters
        val active = activeBands
        val activeCount = activeBandCount
        var svcGain = smoothedSvcGain
        val svcAlpha = svcSmoothAlpha
        var idx = offset
        for (frame in 0 until frames) {
            if (svcActive) {
                svcGain += (targetSvcGain - svcGain) * svcAlpha
                if (targetSvcGain == 1.0 && abs(svcGain - 1.0) <= SVC_SETTLE_EPSILON) {
                    svcGain = 1.0
                }
            }
            for (ch in 0 until channels) {
                var x = samples[idx].toDouble()
                if (runEq) {
                    for (b in 0 until activeCount) {
                        x = filters[active[b]].processSample(ch, x)
                    }
                }
                if (svcActive) {
                    x *= svcGain
                }
                val safe = if (x.isFinite()) x else 0.0
                val limited = applySoftKneeLimiter(safe)
                samples[idx] = limited.roundToInt()
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    .toShort()
                idx++
            }
        }
        smoothedSvcGain = if (svcActive) svcGain else 1.0
    }

    /** In-place processing for little-endian interleaved PCM16 bytes (zero alloc in steady state). */
    fun processPcm16Le(data: ByteArray, offset: Int, length: Int, channels: Int) {
        val targetSvcDb = if (svcEnabled) svcGainDb(currentSpeedKph) else 0.0
        val svcActive = targetSvcDb > 0.0 || abs(smoothedSvcGain - 1.0) > SVC_SETTLE_EPSILON
        val runEq = eqBandsEnabled && activeBandCount > 0
        if (!enabled || (!runEq && !svcActive) || channels !in MIN_CHANNELS..MAX_CHANNELS) return
        val frames = (length / 2) / channels
        if (frames <= 0) return
        val usableSamples = frames * channels
        if (pcmScratch.size < usableSamples) pcmScratch = ShortArray(usableSamples)
        var byteIdx = offset
        for (i in 0 until usableSamples) {
            val lo = data[byteIdx].toInt() and 0xff
            val hi = data[byteIdx + 1].toInt()
            pcmScratch[i] = ((hi shl 8) or lo).toShort()
            byteIdx += 2
        }
        process(pcmScratch, channels, frames, 0)
        byteIdx = offset
        for (i in 0 until usableSamples) {
            val s = pcmScratch[i].toInt()
            data[byteIdx] = (s and 0xff).toByte()
            data[byteIdx + 1] = ((s ushr 8) and 0xff).toByte()
            byteIdx += 2
        }
    }

    private fun reconfigureAllBands() {
        for (i in 0 until BAND_COUNT) {
            configureBand(i, gains[i])
        }
        rebuildActiveBands()
    }

    private fun configureBand(bandIndex: Int, gainDb: Double) {
        val sr = _sampleRate.toDouble()
        val freqHz = BAND_FREQUENCIES_HZ[bandIndex]
        val filter = filters[bandIndex]
        when (bandIndex) {
            0 -> filter.setLowShelf(sr, freqHz, SHELF_SLOPE, gainDb)
            BAND_COUNT - 1 -> filter.setHighShelf(sr, freqHz, SHELF_SLOPE, gainDb)
            else -> filter.setPeaking(sr, freqHz, PEAKING_Q, gainDb)
        }
    }

    private fun rebuildActiveBands() {
        var count = 0
        for (i in 0 until BAND_COUNT) {
            if (!filters[i].isFlat) {
                activeBands[count++] = i
            }
        }
        activeBandCount = count
    }

    private fun clampGainDb(db: Double): Double =
        if (db.isFinite()) db.coerceIn(MIN_GAIN_DB, MAX_GAIN_DB) else 0.0

    /** Direct Form II Transposed multi-channel RBJ biquad filter. */
    private class MultiChannelBiquad(maxChannels: Int) {
        private var b0 = 1.0
        private var b1 = 0.0
        private var b2 = 0.0
        private var a1 = 0.0
        private var a2 = 0.0
        var isFlat = true
            private set

        private val z1 = DoubleArray(maxChannels)
        private val z2 = DoubleArray(maxChannels)

        fun setIdentity() {
            b0 = 1.0
            b1 = 0.0
            b2 = 0.0
            a1 = 0.0
            a2 = 0.0
            isFlat = true
        }

        fun setPeaking(sampleRate: Double, freqHz: Double, q: Double, gainDb: Double) {
            if (abs(gainDb) < FLAT_THRESHOLD_DB || freqHz <= 10.0 || freqHz >= 0.48 * sampleRate) {
                setIdentity()
                return
            }
            val a = 10.0.pow(gainDb / 40.0)
            val w = (2.0 * PI * freqHz) / sampleRate
            val cosW = cos(w)
            val alpha = sin(w) / (2.0 * q.coerceAtLeast(0.2))
            val alphaMulA = alpha * a
            val alphaDivA = alpha / a
            val invA0 = 1.0 / (1.0 + alphaDivA)
            b0 = (1.0 + alphaMulA) * invA0
            b1 = (-2.0 * cosW) * invA0
            b2 = (1.0 - alphaMulA) * invA0
            a1 = b1
            a2 = (1.0 - alphaDivA) * invA0
            isFlat = false
        }

        fun setLowShelf(sampleRate: Double, freqHz: Double, slope: Double, gainDb: Double) {
            if (abs(gainDb) < FLAT_THRESHOLD_DB || freqHz <= 10.0 || freqHz >= 0.48 * sampleRate) {
                setIdentity()
                return
            }
            val a = 10.0.pow(gainDb / 40.0)
            val w = (2.0 * PI * freqHz) / sampleRate
            val cosW = cos(w)
            val s = slope.coerceIn(0.2, 1.5)
            val twoSqrtAAlpha = sqrt(a) * sin(w) * sqrt(((a + 1.0 / a) * (1.0 / s - 1.0)) + 2.0)
            val aPlus1 = a + 1.0
            val aMinus1 = a - 1.0
            val aMinus1Cos = aMinus1 * cosW
            val aPlus1Cos = aPlus1 * cosW
            val lowTerm = aPlus1 - aMinus1Cos
            val highTerm = aPlus1 + aMinus1Cos
            val invA0 = 1.0 / (highTerm + twoSqrtAAlpha)
            b0 = a * (lowTerm + twoSqrtAAlpha) * invA0
            b1 = 2.0 * a * (aMinus1 - aPlus1Cos) * invA0
            b2 = a * (lowTerm - twoSqrtAAlpha) * invA0
            a1 = -2.0 * (aMinus1 + aPlus1Cos) * invA0
            a2 = (highTerm - twoSqrtAAlpha) * invA0
            isFlat = false
        }

        fun setHighShelf(sampleRate: Double, freqHz: Double, slope: Double, gainDb: Double) {
            if (abs(gainDb) < FLAT_THRESHOLD_DB || freqHz <= 10.0 || freqHz >= 0.48 * sampleRate) {
                setIdentity()
                return
            }
            val a = 10.0.pow(gainDb / 40.0)
            val w = (2.0 * PI * freqHz) / sampleRate
            val cosW = cos(w)
            val s = slope.coerceIn(0.2, 1.5)
            val twoSqrtAAlpha = sqrt(a) * sin(w) * sqrt(((a + 1.0 / a) * (1.0 / s - 1.0)) + 2.0)
            val aPlus1 = a + 1.0
            val aMinus1 = a - 1.0
            val aMinus1Cos = aMinus1 * cosW
            val aPlus1Cos = aPlus1 * cosW
            val highTerm = aPlus1 + aMinus1Cos
            val lowTerm = aPlus1 - aMinus1Cos
            val invA0 = 1.0 / (lowTerm + twoSqrtAAlpha)
            b0 = a * (highTerm + twoSqrtAAlpha) * invA0
            b1 = -2.0 * a * (aMinus1 + aPlus1Cos) * invA0
            b2 = a * (highTerm - twoSqrtAAlpha) * invA0
            a1 = 2.0 * (aMinus1 - aPlus1Cos) * invA0
            a2 = (lowTerm - twoSqrtAAlpha) * invA0
            isFlat = false
        }

        fun processSample(channel: Int, x: Double): Double {
            val y = b0 * x + z1[channel]
            z1[channel] = (b1 * x - a1 * y) + z2[channel]
            z2[channel] = b2 * x - a2 * y
            return y
        }

        fun reset() {
            z1.fill(0.0)
            z2.fill(0.0)
        }

        fun magnitudeSquared(freqHz: Double, sampleRate: Double): Double {
            if (isFlat) return 1.0
            val w = (2.0 * PI * freqHz) / sampleRate
            val cosW = cos(w)
            val cos2W = cos(2.0 * w)
            val sinW = sin(w)
            val sin2W = sin(2.0 * w)
            val numRe = b0 + b1 * cosW + b2 * cos2W
            val numIm = -(b1 * sinW + b2 * sin2W)
            val denRe = 1.0 + a1 * cosW + a2 * cos2W
            val denIm = -(a1 * sinW + a2 * sin2W)
            val numSq = numRe * numRe + numIm * numIm
            val denSq = (denRe * denRe + denIm * denIm).coerceAtLeast(1.0e-18)
            return (numSq / denSq).coerceAtLeast(1.0e-12)
        }
    }

    companion object {
        const val DEFAULT_SAMPLE_RATE = 48_000
        const val MIN_SAMPLE_RATE = 8_000
        const val MAX_SAMPLE_RATE = 192_000
        const val MIN_CHANNELS = 1
        const val MAX_CHANNELS = 12
        const val BAND_COUNT = 10
        const val MIN_GAIN_DB = -12.0
        const val MAX_GAIN_DB = 12.0
        const val PEAKING_Q = 1.25
        const val SHELF_SLOPE = 0.82

        /** Runtime toggle applied to media audio sinks (enabled by default on Zeekr). */
        @Volatile var defaultEnabled: Boolean = false
        @Volatile var defaultPreset: Preset = Preset.ZEEKR_HARMAN

        /** Speed-compensated volume/EQ gain toggle and latest vehicle speed in km/h. */
        @Volatile var svcEnabled: Boolean = false
        @Volatile var currentSpeedKph: Float = 0f

        private const val SVC_MIN_SPEED_KPH = 30.0
        private const val SVC_MAX_SPEED_KPH = 120.0
        private const val SVC_MAX_GAIN_DB = 5.0
        private const val SVC_CLAMP_MAX_DB = 5.5
        private const val SVC_SMOOTH_SECONDS = 0.050
        private const val SVC_SETTLE_EPSILON = 1.0e-4

        /**
         * Speed-compensated volume gain in dB: 0.0 dB at or below 30 km/h, linear up to +5.0 dB
         * at 120 km/h, clamped to `[0.0, 5.5]`.
         */
        fun svcGainDb(speedKph: Float): Double {
            if (!speedKph.isFinite() || speedKph <= SVC_MIN_SPEED_KPH.toFloat()) return 0.0
            val raw = ((speedKph.toDouble() - SVC_MIN_SPEED_KPH) / (SVC_MAX_SPEED_KPH - SVC_MIN_SPEED_KPH)) * SVC_MAX_GAIN_DB
            return raw.coerceIn(0.0, SVC_CLAMP_MAX_DB)
        }

        private fun computeSvcSmoothAlpha(sampleRate: Int): Double =
            1.0 - exp(-1.0 / (SVC_SMOOTH_SECONDS * sampleRate))

        val BAND_FREQUENCIES_HZ = doubleArrayOf(
            31.0, 62.0, 125.0, 250.0, 500.0, 1000.0, 2000.0, 4000.0, 8000.0, 16000.0,
        )

        private const val FLAT_THRESHOLD_DB = 0.01
        private const val SOFT_KNEE_THRESHOLD = 31200.0
        private const val SOFT_KNEE_HEADROOM = 1566.0

        private fun applySoftKneeLimiter(value: Double): Double {
            val absValue = abs(value)
            if (absValue <= SOFT_KNEE_THRESHOLD) return value
            val excess = absValue - SOFT_KNEE_THRESHOLD
            val limited = SOFT_KNEE_THRESHOLD + (excess / (excess + SOFT_KNEE_HEADROOM)) * SOFT_KNEE_HEADROOM
            return if (value < 0.0) -limited else limited
        }
    }
}
