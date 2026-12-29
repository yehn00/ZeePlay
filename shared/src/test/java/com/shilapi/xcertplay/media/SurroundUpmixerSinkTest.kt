package com.shilapi.xcertplay.media

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat as AndroidAudioFormat
import android.media.AudioTrack
import com.shilapi.xcertplay.airplay.AudioCodecKind
import com.shilapi.xcertplay.airplay.AudioFormat
import com.shilapi.xcertplay.airplay.AudioStreamId
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

/** Verifies SurroundUpmixer and ZeekrEqProcessor SVC wiring inside AudioRenderer. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, shadows = [SurroundUpmixerSinkTest.UpmixTrack::class])
class SurroundUpmixerSinkTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val reports = CopyOnWriteArrayList<String>()
    private val type = Class.forName("com.shilapi.xcertplay.media.AudioRenderer")
    private val prevMode = SurroundUpmixer.defaultMode
    private val prevEqEnabled = ZeekrEqProcessor.defaultEnabled
    private val prevEqPreset = ZeekrEqProcessor.defaultPreset
    private val prevSvcEnabled = ZeekrEqProcessor.svcEnabled
    private val prevSpeed = ZeekrEqProcessor.currentSpeedKph

    @Before fun setUp() {
        UpmixTrack.reset()
        SurroundUpmixer.defaultMode = SurroundUpmixer.Mode.OFF
        ZeekrEqProcessor.defaultEnabled = false
        ZeekrEqProcessor.defaultPreset = ZeekrEqProcessor.Preset.ZEEKR_HARMAN
        ZeekrEqProcessor.svcEnabled = false
        ZeekrEqProcessor.currentSpeedKph = 0f
    }

    @After fun tearDown() {
        SurroundUpmixer.defaultMode = prevMode
        ZeekrEqProcessor.defaultEnabled = prevEqEnabled
        ZeekrEqProcessor.defaultPreset = prevEqPreset
        ZeekrEqProcessor.svcEnabled = prevSvcEnabled
        ZeekrEqProcessor.currentSpeedKph = prevSpeed
        UpmixTrack.reset()
    }

    private fun newSink() = AndroidMediaSink(context = context, onAudioDiagnostic = reports::add)

    private fun newRenderer(sink: AndroidMediaSink, audioType: String = "media", spatialMask: Int? = null): Any =
        AndroidMediaSink::class.java
            .getDeclaredMethod("audioRenderer", AudioStreamId::class.java, AudioFormat::class.java)
            .apply { isAccessible = true }
            .invoke(
                sink,
                AudioStreamId(if (spatialMask == null) 100 else 103, audioType),
                AudioFormat(
                    AudioCodecKind.LPCM, 48_000, spatialMask?.countOneBits() ?: 2,
                    if (spatialMask == null) 100 else 96, audioType, spatialChannelMask = spatialMask,
                ),
            )!!

    private fun field(name: String) = type.getDeclaredField(name).apply { isAccessible = true }
    private fun createTrack(renderer: Any) {
        type.getDeclaredMethod("createTrack").apply { isAccessible = true }.invoke(renderer)
    }
    private fun writePcm(renderer: Any, data: ByteArray) {
        type.getDeclaredMethod("writePcm", ByteArray::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(renderer, data, 0, data.size)
    }
    private fun release(renderer: Any) {
        type.getDeclaredMethod("release").apply { isAccessible = true }.invoke(renderer)
    }

    private fun stereoSineBytes(frames: Int, freqHz: Double = 1000.0, amp: Double = 10_000.0): ByteArray {
        val bytes = ByteArray(frames * 4)
        for (f in 0 until frames) {
            val s = (amp * sin(2.0 * PI * freqHz * f / 48_000.0)).toInt().toShort().toInt()
            val o = f * 4
            bytes[o] = (s and 0xff).toByte()
            bytes[o + 1] = ((s ushr 8) and 0xff).toByte()
            bytes[o + 2] = (s and 0xff).toByte()
            bytes[o + 3] = ((s ushr 8) and 0xff).toByte()
        }
        return bytes
    }

    private fun pcm16LeRms(bytes: ByteArray): Double {
        val samples = bytes.size / 2
        var sum = 0.0
        for (i in 0 until samples) {
            val lo = bytes[i * 2].toInt() and 0xff
            val hi = bytes[i * 2 + 1].toInt()
            val s = ((hi shl 8) or lo).toShort().toDouble()
            sum += s * s
        }
        return sqrt(sum / samples)
    }

    @Test fun mode51Creates51TrackWrites6chAndLocksModeMidStream() {
        SurroundUpmixer.defaultMode = SurroundUpmixer.Mode.SURROUND_5_1
        val sink = newSink()
        val renderer = newRenderer(sink, "media")
        try {
            createTrack(renderer)
            assertEquals(listOf(AndroidAudioFormat.CHANNEL_OUT_5POINT1), UpmixTrack.createdMasks)
            assertEquals(2, field("pcmChannels").get(renderer))
            assertEquals(SurroundUpmixer.Mode.SURROUND_5_1, field("activeUpmixMode").get(renderer))
            assertTrue(UpmixTrack.createdBuffers.single() > 48_000 * 4 / 2) // larger than stereo buffer

            // Mid-stream toggle must not affect the locked AudioTrack.
            SurroundUpmixer.defaultMode = SurroundUpmixer.Mode.OFF
            val input = stereoSineBytes(512)
            writePcm(renderer, input)
            assertEquals(512 * 12, UpmixTrack.writtenBytes)
            assertEquals(512L, field("totalWrittenFrames").get(renderer))
        } finally {
            release(renderer)
            sink.close()
        }
    }

    @Test fun mode71Creates71TrackAndWrites8ch() {
        SurroundUpmixer.defaultMode = SurroundUpmixer.Mode.SURROUND_7_1
        val sink = newSink()
        val renderer = newRenderer(sink, "media")
        try {
            createTrack(renderer)
            assertEquals(listOf(AndroidAudioFormat.CHANNEL_OUT_7POINT1_SURROUND), UpmixTrack.createdMasks)
            assertEquals(2, field("pcmChannels").get(renderer))
            writePcm(renderer, stereoSineBytes(256))
            assertEquals(256 * 16, UpmixTrack.writtenBytes)
        } finally {
            release(renderer)
            sink.close()
        }
    }

    @Test fun navigationAndSpatialStreamsStayUnupmixed() {
        SurroundUpmixer.defaultMode = SurroundUpmixer.Mode.SURROUND_5_1
        val sink = newSink()
        val nav = newRenderer(sink, "default")
        val spatial = newRenderer(sink, "media", AndroidAudioFormat.CHANNEL_OUT_5POINT1)
        try {
            createTrack(nav)
            createTrack(spatial)
            assertEquals(SurroundUpmixer.Mode.OFF, field("activeUpmixMode").get(nav))
            assertEquals(SurroundUpmixer.Mode.OFF, field("activeUpmixMode").get(spatial))
            assertEquals(
                listOf(AndroidAudioFormat.CHANNEL_OUT_STEREO, AndroidAudioFormat.CHANNEL_OUT_5POINT1),
                UpmixTrack.createdMasks,
            )
        } finally {
            release(nav)
            release(spatial)
            sink.close()
        }
    }

    @Test fun multichannelRejectionFallsBackCleanlyToStereo() {
        for (rejectMode in listOf(RejectMode.THROW, RejectMode.UNINITIALIZED)) {
            UpmixTrack.reset()
            UpmixTrack.rejectMultichannel = rejectMode
            SurroundUpmixer.defaultMode = SurroundUpmixer.Mode.SURROUND_5_1
            val sink = newSink()
            val renderer = newRenderer(sink, "media")
            try {
                createTrack(renderer)
                assertEquals(SurroundUpmixer.Mode.OFF, field("activeUpmixMode").get(renderer))
                assertNull(field("upmixer").get(renderer))
                assertEquals(true, field("upmixFallbackToStereo").get(renderer))
                assertEquals(
                    listOf(AndroidAudioFormat.CHANNEL_OUT_5POINT1, AndroidAudioFormat.CHANNEL_OUT_STEREO),
                    UpmixTrack.createdMasks,
                )
                writePcm(renderer, stereoSineBytes(256))
                assertEquals(256 * 4, UpmixTrack.writtenBytes)
            } finally {
                release(renderer)
                sink.close()
            }
        }
    }

    @Test fun svcWorksInSinkEvenWhenEqIsOff() {
        ZeekrEqProcessor.defaultEnabled = false
        ZeekrEqProcessor.svcEnabled = true
        ZeekrEqProcessor.currentSpeedKph = 120f
        val sink = newSink()
        val renderer = newRenderer(sink, "media")
        try {
            createTrack(renderer)
            val input = stereoSineBytes(24_000, freqHz = 1000.0, amp = 8_000.0)
            val inRms = pcm16LeRms(input)
            writePcm(renderer, input)
            val outRms = pcm16LeRms(UpmixTrack.lastWrittenSlice())
            assertTrue("expected SVC gain boost with EQ off, ratio=${outRms / inRms}", outRms / inRms > 1.3)
            assertTrue("output must stay bounded", abs(outRms) < 32_767.0)
        } finally {
            release(renderer)
            sink.close()
        }
    }

    @Test fun apac714TrackLogsChannelMaskHexAndFoldReason() {
        val mask714 = 0xB58FC
        val sink = newSink()
        val renderer = newRenderer(sink, "media", mask714)
        try {
            createTrack(renderer)
            assertTrue(
                "expected spatial track open diagnostic with 0xb58fc, got $reports",
                reports.any { it.contains("spatial track opened") && it.contains("0xb58fc") && it.contains("channels=12") },
            )
        } finally {
            release(renderer)
            sink.close()
        }
        reports.clear()
        UpmixTrack.rejectMultichannel = RejectMode.UNINITIALIZED
        val foldSink = newSink()
        val foldRenderer = newRenderer(foldSink, "media", mask714)
        try {
            type.getDeclaredMethod("preparePcmTrack").apply { isAccessible = true }.invoke(foldRenderer)
            assertTrue(
                "expected APAC fold diagnostic with reason, got $reports",
                reports.any { it == "APAC: 12-channel output rejected; folding to stereo" } &&
                    reports.any { it.contains("APAC: fold detail mask=0xb58fc reason=") },
            )
        } finally {
            release(foldRenderer)
            foldSink.close()
        }
    }

    enum class RejectMode { NONE, THROW, UNINITIALIZED }

    @Implements(AudioTrack::class)
    class UpmixTrack {
        private var state = AudioTrack.STATE_INITIALIZED
        private var bufferFrames = 0
        private var mask = AndroidAudioFormat.CHANNEL_OUT_STEREO

        @Implementation fun __constructor__(
            attributes: AudioAttributes, format: AndroidAudioFormat, bufferSizeInBytes: Int, mode: Int, sessionId: Int,
        ) = init(format, bufferSizeInBytes)

        @Implementation fun __constructor__(
            attributes: AudioAttributes, format: AndroidAudioFormat, bufferSizeInBytes: Int, mode: Int, sessionId: Int,
            offload: Boolean,
        ) = init(format, bufferSizeInBytes)

        private fun init(format: AndroidAudioFormat, bufferSizeInBytes: Int) {
            mask = format.channelMask
            createdMasks += mask
            createdBuffers += bufferSizeInBytes
            val channels = mask.countOneBits().coerceAtLeast(1)
            bufferFrames = bufferSizeInBytes / (channels * 2)
            if (channels > 2) {
                when (rejectMultichannel) {
                    RejectMode.THROW -> throw UnsupportedOperationException("multichannel unsupported")
                    RejectMode.UNINITIALIZED -> state = AudioTrack.STATE_UNINITIALIZED
                    RejectMode.NONE -> Unit
                }
            }
        }

        @Implementation fun getState(): Int = state
        @Implementation fun getSampleRate(): Int = 48_000
        @Implementation fun getBufferSizeInFrames(): Int = bufferFrames
        @Implementation fun getPlaybackHeadPosition(): Int = 0
        @Implementation fun getUnderrunCount(): Int = 0
        @Implementation fun getPlayState(): Int = AudioTrack.PLAYSTATE_PLAYING
        @Implementation fun play() = Unit
        @Implementation fun pause() = Unit
        @Implementation fun flush() = Unit
        @Implementation fun release() = Unit

        @Implementation fun write(data: ByteArray, offset: Int, size: Int, writeMode: Int): Int {
            writtenBytes += size
            lastChunk = data.copyOfRange(offset, offset + size)
            return size
        }

        companion object {
            val createdMasks = CopyOnWriteArrayList<Int>()
            val createdBuffers = CopyOnWriteArrayList<Int>()
            @Volatile var writtenBytes = 0
            @Volatile var rejectMultichannel = RejectMode.NONE
            @Volatile private var lastChunk = ByteArray(0)

            fun lastWrittenSlice(): ByteArray = lastChunk
            fun reset() {
                createdMasks.clear()
                createdBuffers.clear()
                writtenBytes = 0
                rejectMultichannel = RejectMode.NONE
                lastChunk = ByteArray(0)
            }

            @Implementation @JvmStatic fun getMinBufferSize(sampleRate: Int, channelConfig: Int, audioFormat: Int): Int {
                val ch = channelConfig.countOneBits().coerceAtLeast(1)
                return 1024 * ch * 2
            }
        }
    }
}
