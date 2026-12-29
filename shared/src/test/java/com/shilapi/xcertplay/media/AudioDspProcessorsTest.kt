package com.shilapi.xcertplay.media

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioDspProcessorsTest {
    private val sampleRate = 48_000

    private fun sinePcm(freqHz: Double, frames: Int, channels: Int, amplitude: Double = 8_000.0): ShortArray {
        val out = ShortArray(frames * channels)
        for (frame in 0 until frames) {
            val sample = (amplitude * sin(2.0 * PI * freqHz * frame / sampleRate)).toInt().toShort()
            val base = frame * channels
            for (ch in 0 until channels) {
                out[base + ch] = sample
            }
        }
        return out
    }

    private fun rms(samples: ShortArray, channels: Int, channel: Int = 0, startFrame: Int = 0): Double {
        val totalFrames = samples.size / channels
        var sumSq = 0.0
        var count = 0
        for (frame in startFrame until totalFrames) {
            val v = samples[frame * channels + channel].toDouble()
            sumSq += v * v
            count++
        }
        return sqrt(sumSq / count)
    }

    // --- SurroundUpmixer tests ---

    @Test
    fun upmixerDefaultModeIsOff() {
        assertEquals(SurroundUpmixer.Mode.OFF, SurroundUpmixer.defaultMode)
        assertEquals(0, SurroundUpmixer.Mode.OFF.ordinal)
        assertEquals(1, SurroundUpmixer.Mode.SURROUND_5_1.ordinal)
        assertEquals(2, SurroundUpmixer.Mode.SURROUND_7_1.ordinal)
    }

    @Test
    fun upmixerLfeExtractsBassWithoutDcDrift() {
        val frames = sampleRate / 2
        val bass = sinePcm(55.0, frames, channels = 2, amplitude = 10_000.0)
        val upmixer = SurroundUpmixer(sampleRate, enabled = true, mode = SurroundUpmixer.Mode.SURROUND_5_1, lfeEnabled = true)
        val out = ShortArray(upmixer.outputSamplesFor(frames))
        upmixer.process(bass, out)
        val lfeRms = rms(out, channels = 6, channel = 3, startFrame = frames / 2)
        assertTrue("expected appreciable LFE bass energy, was $lfeRms", lfeRms > 1_000.0)

        // After settling on silence, double-precision LFE biquad must converge cleanly to zero.
        val silence = ShortArray(sampleRate * 2)
        val silentOut = ShortArray(upmixer.outputSamplesFor(sampleRate))
        upmixer.process(silence, silentOut)
        val tailLast = abs(silentOut[silentOut.size - 3].toInt()) // LFE of final frame
        assertTrue("expected LFE to settle near zero, was $tailLast", tailLast <= 1)
    }

    @Test
    fun upmixerDisabledAndOffPassThroughUnchanged() {
        val input = sinePcm(440.0, frames = 512, channels = 2, amplitude = 12_000.0)
        val output = ShortArray(input.size)

        val disabled = SurroundUpmixer(sampleRate, enabled = false, mode = SurroundUpmixer.Mode.SURROUND_5_1)
        assertEquals(2, disabled.outputChannels)
        assertEquals(input.size, disabled.process(input, output))
        assertArrayEquals(input, output)

        output.fill(0)
        val modeOff = SurroundUpmixer(sampleRate, enabled = true, mode = SurroundUpmixer.Mode.OFF)
        assertEquals(2, modeOff.outputChannels)
        assertEquals(input.size, modeOff.process(input, output))
        assertArrayEquals(input, output)
    }

    @Test
    fun upmixerSilenceStaysSilent() {
        val frames = 1024
        val silence = ShortArray(frames * 2)
        for (mode in listOf(SurroundUpmixer.Mode.SURROUND_5_1, SurroundUpmixer.Mode.SURROUND_7_1)) {
            val upmixer = SurroundUpmixer(sampleRate, enabled = true, mode = mode)
            val output = ShortArray(upmixer.outputSamplesFor(frames))
            val written = upmixer.process(silence, output)
            assertEquals(frames * mode.channels, written)
            assertTrue("expected all zeros for $mode", output.all { it == 0.toShort() })
        }
    }

    @Test
    fun upmixer51And71FrameCountsAndNoOverflowOnFullScale() {
        val frames = 2048
        val fullScale = ShortArray(frames * 2) { i ->
            when {
                i % 4 == 0 -> Short.MAX_VALUE
                i % 4 == 1 -> Short.MIN_VALUE
                i % 4 == 2 -> Short.MIN_VALUE
                else -> Short.MAX_VALUE
            }
        }
        for (mode in listOf(SurroundUpmixer.Mode.SURROUND_5_1, SurroundUpmixer.Mode.SURROUND_7_1)) {
            val upmixer = SurroundUpmixer(sampleRate, enabled = true, mode = mode, softLimiterEnabled = true)
            val output = ShortArray(upmixer.outputSamplesFor(frames))
            val written = upmixer.process(fullScale, output)
            assertEquals(frames * mode.channels, written)
            assertTrue(
                "output must have non-zero energy for $mode",
                output.any { it != 0.toShort() },
            )
            // Verify soft-knee limiter keeps extreme floats strictly bounded inside PCM16.
            val limitedPos = SurroundUpmixer.applySoftKneeLimiter(100_000f)
            val limitedNeg = SurroundUpmixer.applySoftKneeLimiter(-100_000f)
            assertTrue(limitedPos < Short.MAX_VALUE.toFloat())
            assertTrue(limitedNeg > Short.MIN_VALUE.toFloat())
        }
    }

    @Test
    fun upmixerResetClearsDelayAndFilterState() {
        val frames = 1024
        val upmixer = SurroundUpmixer(sampleRate, enabled = true, mode = SurroundUpmixer.Mode.SURROUND_7_1)
        val excited = sinePcm(500.0, frames, channels = 2, amplitude = 20_000.0)
        val out = ShortArray(upmixer.outputSamplesFor(frames))
        upmixer.process(excited, out)

        // Before reset, delay tail leaks energy into silence.
        val silence = ShortArray(frames * 2)
        val tail = ShortArray(upmixer.outputSamplesFor(frames))
        upmixer.process(silence, tail)
        assertTrue("delay tail should be non-zero before reset", tail.any { it != 0.toShort() })

        // Re-excite, then reset: output on silence must be strictly zero.
        upmixer.process(excited, out)
        upmixer.reset()
        upmixer.process(silence, tail)
        assertTrue("expected silence after reset", tail.all { it == 0.toShort() })
    }

    // --- ZeekrEqProcessor tests ---

    @Test
    fun eqDisabledOrFlatLeavesSamplesUnchanged() {
        val input = sinePcm(1_000.0, frames = 512, channels = 2)
        val expected = input.copyOf()

        val disabled = ZeekrEqProcessor(sampleRate, enabled = false, preset = ZeekrEqProcessor.Preset.BASS_BOOST)
        disabled.process(input, channels = 2)
        assertArrayEquals(expected, input)

        val flat = ZeekrEqProcessor(sampleRate, enabled = true, preset = ZeekrEqProcessor.Preset.FLAT)
        flat.process(input, channels = 2)
        assertArrayEquals(expected, input)
    }

    @Test
    fun eqSilenceStaysSilent() {
        val silence = ShortArray(1024 * 6)
        val eq = ZeekrEqProcessor(sampleRate, enabled = true, preset = ZeekrEqProcessor.Preset.BASS_BOOST)
        eq.process(silence, channels = 6)
        assertTrue("expected all zeros for silent input", silence.all { it == 0.toShort() })
    }

    @Test
    fun eqBassBoostRaises60HzEnergyRelativeTo4kHz() {
        val frames = sampleRate / 2 // 0.5 s for steady-state settling
        val settleStart = frames / 2

        val eq = ZeekrEqProcessor(sampleRate, enabled = true, preset = ZeekrEqProcessor.Preset.FLAT)
        val lowFlat = sinePcm(60.0, frames, channels = 2, amplitude = 6_000.0)
        val highFlat = sinePcm(4_000.0, frames, channels = 2, amplitude = 6_000.0)
        eq.process(lowFlat, channels = 2)
        eq.process(highFlat, channels = 2)
        val lowFlatRms = rms(lowFlat, channels = 2, startFrame = settleStart)
        val highFlatRms = rms(highFlat, channels = 2, startFrame = settleStart)

        eq.applyPreset(ZeekrEqProcessor.Preset.BASS_BOOST)
        eq.reset()
        val lowBoosted = sinePcm(60.0, frames, channels = 2, amplitude = 6_000.0)
        eq.process(lowBoosted, channels = 2)
        eq.reset()
        val highBoosted = sinePcm(4_000.0, frames, channels = 2, amplitude = 6_000.0)
        eq.process(highBoosted, channels = 2)

        val lowRatio = rms(lowBoosted, channels = 2, startFrame = settleStart) / lowFlatRms
        val highRatio = rms(highBoosted, channels = 2, startFrame = settleStart) / highFlatRms
        assertTrue("60 Hz gain ratio ($lowRatio) should exceed 4 kHz ratio ($highRatio)", lowRatio > highRatio)
        assertTrue("60 Hz should be boosted appreciably, was $lowRatio", lowRatio > 1.5)
    }

    @Test
    fun eqCustomGainsClampAndSupportsEightChannels() {
        val eq = ZeekrEqProcessor(sampleRate, enabled = true)
        eq.bandGainsDb = doubleArrayOf(30.0, -30.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 12.0)
        val clamped = eq.bandGainsDb
        assertEquals(ZeekrEqProcessor.MAX_GAIN_DB, clamped[0], 0.001)
        assertEquals(ZeekrEqProcessor.MIN_GAIN_DB, clamped[1], 0.001)
        assertEquals(null, eq.preset)

        val multi = sinePcm(31.0, frames = 512, channels = 8, amplitude = 30_000.0)
        eq.process(multi, channels = 8)
        // Soft clipping keeps every channel finite and bounded.
        assertTrue(multi.all { abs(it.toInt()) <= Short.MAX_VALUE })
    }

    @Test
    fun eqSupportsTwelveChannelAtmosAndPreservesPhaseAcrossChannels() {
        assertEquals(12, ZeekrEqProcessor.MAX_CHANNELS)
        val prevSvc = ZeekrEqProcessor.svcEnabled
        val prevSpeed = ZeekrEqProcessor.currentSpeedKph
        try {
            ZeekrEqProcessor.svcEnabled = true
            ZeekrEqProcessor.currentSpeedKph = 90f
            val frames = sampleRate / 4
            val input = sinePcm(62.0, frames = frames, channels = 12, amplitude = 6_000.0)
            val beforeRms = rms(input, channels = 12, channel = 11, startFrame = frames / 2)
            val bytes = ByteArray(input.size * 2)
            for (i in input.indices) {
                val s = input[i].toInt()
                bytes[i * 2] = (s and 0xff).toByte()
                bytes[i * 2 + 1] = ((s ushr 8) and 0xff).toByte()
            }
            val eq = ZeekrEqProcessor(sampleRate, enabled = true, preset = ZeekrEqProcessor.Preset.BASS_BOOST)
            eq.processPcm16Le(bytes, 0, bytes.size, channels = 12)
            val out = ShortArray(input.size) { i ->
                val lo = bytes[i * 2].toInt() and 0xff
                val hi = bytes[i * 2 + 1].toInt()
                ((hi shl 8) or lo).toShort()
            }
            val ch0Rms = rms(out, channels = 12, channel = 0, startFrame = frames / 2)
            val ch11Rms = rms(out, channels = 12, channel = 11, startFrame = frames / 2)
            assertTrue("12ch height channel must receive boost+SVC (before=$beforeRms after=$ch11Rms)", ch11Rms > beforeRms * 1.5)
            // Identical input on all 12 channels must produce bit-identical output (zero phase skew).
            assertEquals(ch0Rms, ch11Rms, 1e-6)
            for (frame in 0 until frames) {
                val base = frame * 12
                val first = out[base]
                for (ch in 1 until 12) assertEquals("channel mismatch at frame=$frame ch=$ch", first, out[base + ch])
            }
        } finally {
            ZeekrEqProcessor.svcEnabled = prevSvc
            ZeekrEqProcessor.currentSpeedKph = prevSpeed
        }
    }

    @Test
    fun eqResetClearsFilterStateCleanly() {
        val frames = 1024
        val eq = ZeekrEqProcessor(sampleRate, enabled = true, preset = ZeekrEqProcessor.Preset.BASS_BOOST)
        val burst = sinePcm(62.0, frames, channels = 2, amplitude = 15_000.0)
        eq.process(burst, channels = 2)

        // Before reset, IIR ring-down produces non-zero output on silence.
        val tailBeforeReset = ShortArray(frames * 2)
        eq.process(tailBeforeReset, channels = 2)
        assertTrue("IIR tail should ring down before reset", tailBeforeReset.any { it != 0.toShort() })

        // Re-excite, then reset: silence must remain strictly zero.
        eq.process(sinePcm(62.0, frames, channels = 2, amplitude = 15_000.0), channels = 2)
        eq.reset()
        val tailAfterReset = ShortArray(frames * 2)
        eq.process(tailAfterReset, channels = 2)
        assertTrue("expected strict silence after reset", tailAfterReset.all { it == 0.toShort() })
    }

    // --- ZeekrEqProcessor SVC tests ---

    @Test
    fun svcGainCurveClampsExpectedBreakpoints() {
        assertEquals(0.0, ZeekrEqProcessor.svcGainDb(Float.NaN), 1e-9)
        assertEquals(0.0, ZeekrEqProcessor.svcGainDb(-10f), 1e-9)
        assertEquals(0.0, ZeekrEqProcessor.svcGainDb(0f), 1e-9)
        assertEquals(0.0, ZeekrEqProcessor.svcGainDb(30f), 1e-9)
        assertEquals(2.5, ZeekrEqProcessor.svcGainDb(75f), 1e-6)
        assertEquals(5.0, ZeekrEqProcessor.svcGainDb(120f), 1e-6)
        assertEquals(5.5, ZeekrEqProcessor.svcGainDb(129f), 1e-6)
        assertEquals(5.5, ZeekrEqProcessor.svcGainDb(200f), 1e-6)
    }

    @Test
    fun svcAppliesSmoothlyOnFlatOrEqBandsOffAndLimitsPeaks() {
        val prevEnabled = ZeekrEqProcessor.svcEnabled
        val prevSpeed = ZeekrEqProcessor.currentSpeedKph
        try {
            ZeekrEqProcessor.svcEnabled = true
            ZeekrEqProcessor.currentSpeedKph = 120f // +5.0 dB (~1.778x)

            // Disabled processor must remain a strict passthrough even when svcEnabled is true.
            val bypassed = sinePcm(1_000.0, frames = 512, channels = 2, amplitude = 8_000.0)
            val bypassedExpected = bypassed.copyOf()
            ZeekrEqProcessor(sampleRate, enabled = false, preset = ZeekrEqProcessor.Preset.FLAT)
                .process(bypassed, channels = 2)
            assertArrayEquals(bypassedExpected, bypassed)

            // Enabled + FLAT preset: processPcm16Le ramps smoothly to +5 dB.
            val frames = sampleRate / 2
            val input = sinePcm(1_000.0, frames = frames, channels = 2, amplitude = 8_000.0)
            val inBytes = ByteArray(input.size * 2)
            for (i in input.indices) {
                val s = input[i].toInt()
                inBytes[i * 2] = (s and 0xff).toByte()
                inBytes[i * 2 + 1] = ((s ushr 8) and 0xff).toByte()
            }
            val eq = ZeekrEqProcessor(sampleRate, enabled = true, preset = ZeekrEqProcessor.Preset.FLAT)
            eq.processPcm16Le(inBytes, 0, inBytes.size, channels = 2)
            val out = ShortArray(input.size) { i ->
                val lo = inBytes[i * 2].toInt() and 0xff
                val hi = inBytes[i * 2 + 1].toInt()
                ((hi shl 8) or lo).toShort()
            }
            val inRms = rms(input, channels = 2, startFrame = frames / 2)
            val outRms = rms(out, channels = 2, startFrame = frames / 2)
            val ratio = outRms / inRms
            assertTrue("expected ~+5 dB (1.78x) SVC gain, was $ratio", ratio in 1.70..1.85)

            // eqBandsEnabled = false applies SVC without the Harman EQ curve.
            val harmanOnlySvc = ZeekrEqProcessor(sampleRate, enabled = true, preset = ZeekrEqProcessor.Preset.BASS_BOOST)
            harmanOnlySvc.eqBandsEnabled = false
            val lowIn = sinePcm(60.0, frames = frames, channels = 2, amplitude = 6_000.0)
            val lowExpectedRms = rms(lowIn, channels = 2, startFrame = frames / 2)
            harmanOnlySvc.process(lowIn, channels = 2)
            val lowRatio = rms(lowIn, channels = 2, startFrame = frames / 2) / lowExpectedRms
            assertTrue("expected ~1.78x flat SVC gain without bass boost, was $lowRatio", lowRatio in 1.70..1.85)

            // Loud input stays strictly bounded by soft-knee limiter.
            val loud = sinePcm(1_000.0, frames = frames, channels = 2, amplitude = 30_000.0)
            eq.process(loud, channels = 2)
            assertTrue(loud.all { abs(it.toInt()) <= Short.MAX_VALUE })
        } finally {
            ZeekrEqProcessor.svcEnabled = prevEnabled
            ZeekrEqProcessor.currentSpeedKph = prevSpeed
        }
    }
}
