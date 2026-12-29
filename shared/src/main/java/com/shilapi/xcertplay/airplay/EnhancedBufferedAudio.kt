package com.shilapi.xcertplay.airplay

import java.io.DataInputStream
import java.io.IOException
import java.math.BigInteger
import java.nio.ByteBuffer
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import com.shilapi.xcertplay.airplay.buffered.NativeApapBridge

/** ZkPlay's type-103 enhanced framing. The legacy AAC transport remains available. */
internal class EnhancedBufferedAudio(
    private val key: ByteArray,
    private val offered: List<Int>,
    initialIndex: Int,
    private val apac: ApacBufferedDecoder? = null,
    private val onApacFailure: (String) -> Unit = {},
    private val nowNanos: () -> Long = System::nanoTime,
) : Closeable {
    private var selectedIndex = initialIndex

    // APAC failure latch: dropped records must not add up to a silently mute
    // buffered stream, but buffered audio arrives in bursts (seconds of audio
    // in milliseconds), so frame counts alone would latch on a burst that
    // then heals. Both windows are therefore wall-clock (monotonic): only
    // consecutive authentication / zero-frame failures sustained for over
    // [FAILURE_LATCH_NANOS], or a cookie still missing after
    // [MISSING_COOKIE_LATCH_NANOS] of dropped frames, escalate to
    // onApacFailure (the host then latches spatial audio off and reconnects
    // on AAC). A produced frame, an installed cookie, a flush, or a gap
    // longer than the window (pause / track change) restarts the window.
    // Definitive APAC failures (bad cookie, geometry, layout) report at
    // once. Reported once per stream.
    private val failureWindow = SustainedFailureWindow(FAILURE_LATCH_NANOS, MIN_CONSECUTIVE_FAILURES)
    private val missingCookieWindow =
        SustainedFailureWindow(MISSING_COOKIE_LATCH_NANOS, MIN_MISSING_COOKIE_FRAMES)
    private val failureReported = AtomicBoolean(false)

    private fun reportFailure(reason: String) {
        if (failureReported.compareAndSet(false, true)) onApacFailure(reason)
    }

    private fun clearLatchWindows() {
        failureWindow.clear()
        missingCookieWindow.clear()
    }

    /** Drop one bad record; latch only once failures have persisted past the window. */
    private fun drop(reason: String): BufferedAudioStream.Frame? {
        if (failureWindow.record(nowNanos())) {
            val message = "$reason (${failureWindow.count} consecutive APAC failures over " +
                "${failureWindow.elapsedMillis} ms)"
            reportFailure(message)
            throw IOException(message)
        }
        return null
    }

    /** Drop one frame for want of a cookie; latch only once the wait is past the window. */
    private fun dropMissingCookie(): BufferedAudioStream.Frame? {
        if (missingCookieWindow.record(nowNanos())) {
            val message = "APAC cookie never arrived (${missingCookieWindow.count} frames " +
                "dropped over ${missingCookieWindow.elapsedMillis} ms)"
            reportFailure(message)
            throw IOException(message)
        }
        return null
    }

    fun read(input: DataInputStream): BufferedAudioStream.Frame? {
        val length = input.readInt()
        if (length !in RECORD_LENGTHS) throw IOException("Invalid APAP record size")
        val body = ByteArray(length - 4).also(input::readFully)
        val audio = if (apac != null) {
            val result = IntArray(2)
            val payload = NativeApapBridge.nativeAuthenticate(key, body, result)
                ?: return drop("APAC record authentication failed")
            if (result[1] != payload.size) return drop("APAC record authentication size mismatch")
            when (result[0]) {
                0 -> payload
                1 -> try {
                    readMetadata(payload)
                } catch (error: ApacMetadataException) {
                    // Inline-cookie rejection only: a bad cookie never heals in-stream.
                    // Generic APAP metadata corruption is not an APAC failure and
                    // must not latch spatial audio off.
                    reportFailure(error.message.orEmpty())
                    throw error
                }
                else -> return drop("Unknown APAP record type ${result[0]}")
            }
        } else {
            val sealedEnd = body.size - 8
            val nonce = ByteArray(12).also { body.copyInto(it, 4, sealedEnd) }
            val sealed = body.copyOfRange(15, sealedEnd)
            val metadata = open(nonce, sealed, body.copyOfRange(0, 12))
            val payload = metadata ?: open(nonce, sealed, body.copyOfRange(4, 16)) ?: return null
            if (metadata != null) readMetadata(payload) else payload
        }
        if (selectedIndex !in offered) throw IOException("Unadvertised APAP audio format")
        if (audio.isEmpty()) return null
        val spatial = if (apac != null && ApacBufferedFormats.channels(selectedIndex) != null) {
            val decoded = try {
                apac.decode(selectedIndex, audio)
            } catch (error: IOException) {
                // Cookie rejection / unsupported geometry / layout mismatch: definitive.
                reportFailure(error.message.orEmpty())
                throw error
            }
            if (decoded == null) return when (apac.lastMiss) {
                ApacBufferedDecoder.Miss.ZERO_FRAME -> {
                    missingCookieWindow.clear()
                    drop("APAC decoder produced no frame")
                }
                // The cookie may still be in flight on the control channel; only a
                // wait sustained past the window means the cookie id is dangling or
                // the cookie is never coming and the stream would stay mute.
                ApacBufferedDecoder.Miss.MISSING_COOKIE -> dropMissingCookie()
                // Closed (teardown) or unspecified: not a failure of this session.
                ApacBufferedDecoder.Miss.CLOSED, null -> null
            }
            decoded
        } else null
        val format = spatial?.format ?: DolbyBufferedFormats.format(selectedIndex) ?: return null
        val samples = spatial?.samples ?: if (format.codec.isDolby) eac3Samples(audio) ?: return null else 1024
        val rtpPayload = spatial?.pcm ?: audio
        val header = ByteBuffer.wrap(body)
        val timestamp = mediaTimeToRtp(header.long, header.int)
        val sequence = ((header.get().toInt() and 255) shl 16) or
            ((header.get().toInt() and 255) shl 8) or (header.get().toInt() and 255)
        val rtp = ByteBuffer.allocate(12 + rtpPayload.size)
            .put(0x80.toByte()).put(96.toByte()).putShort(sequence.toShort())
            .putInt(timestamp.toInt()).putInt(0).put(rtpPayload).array()
        clearLatchWindows()
        return BufferedAudioStream.Frame(sequence, timestamp, rtp, samples, format)
    }

    private fun open(nonce: ByteArray, sealed: ByteArray, additionalData: ByteArray): ByteArray? =
        runCatching { AirPlayCrypto.chachaOpen(key, nonce, sealed, additionalData) }.getOrNull()

    private fun readMetadata(payload: ByteArray): ByteArray {
        var offset = 0
        fun number(): Long {
            var value = 0L
            for (part in 0..8) {
                if (offset == payload.size) throw IOException("Truncated APAP metadata")
                val byte = payload[offset++].toInt() and 255
                value = value or ((byte and 127).toLong() shl (7 * part))
                if (byte and 128 == 0) return value
            }
            throw IOException("Oversized APAP metadata integer")
        }
        var index: Int? = null
        var cookieId: Long? = null
        var cookie: ByteArray? = null
        fun fieldInt(length: Long): Long {
            if (length !in 1..8) throw IOException("Invalid APAP integer width")
            return (0 until length.toInt()).fold(0L) { value, i ->
                (value shl 8) or (payload[offset + i].toLong() and 255)
            }
        }
        repeat(64) {
            val tag = number()
            if (tag == 0L) {
                index?.let {
                    if (it !in offered) throw IOException("Unadvertised APAP audio format")
                    selectedIndex = it
                }
                if (cookie != null && cookieId == null) throw ApacMetadataException("Inline APAC cookie has no identifier")
                val id = cookieId
                val bytes = cookie
                if (bytes != null && id != null) {
                    // A cookie actually installed heals both windows.
                    if (apac?.cookie(id, bytes) == true) clearLatchWindows()
                } else {
                    id?.let { apac?.cookie(it, bytes) }
                }
                return payload.copyOfRange(offset, payload.size)
            }
            val length = number()
            if (length > payload.size - offset) throw IOException("Truncated APAP field")
            if (tag == 2L) {
                if (index != null) throw IOException("Duplicate APAP format index")
                index = fieldInt(length).takeIf { it in 0..127 }?.toInt()
                    ?: throw IOException("Invalid APAP format index")
            } else if (apac != null && tag == 17L) {
                if (cookieId != null) throw ApacMetadataException("Duplicate APAC cookie identifier")
                cookieId = fieldInt(length)
            } else if (apac != null && tag == 18L) {
                if (cookie != null || length !in 14..4096) throw ApacMetadataException("Invalid inline APAC cookie")
                cookie = payload.copyOfRange(offset, offset + length.toInt())
            }
            offset += length.toInt()
        }
        throw IOException("Too many APAP metadata fields")
    }

    fun setMagicCookie(id: Long, cookie: ByteArray): Boolean {
        val decoder = apac ?: return false
        // Same bounds the inline-cookie path and decoder open() enforce; a cookie
        // outside them is definitively bad, so latch instead of dropping every
        // following frame for want of a usable cookie.
        if (cookie.size !in 14..4096) {
            // Only a stream actually selected onto APAC is broken by this; on
            // AAC/Dolby it must not latch spatial audio off for later.
            if (ApacBufferedFormats.channels(selectedIndex) != null) {
                reportFailure("Invalid APAC magic cookie size ${cookie.size}")
            }
            return false
        }
        return decoder.cookie(id, cookie).also { if (it) clearLatchWindows() }
    }

    fun reset() {
        // Track change / flush: decoder priming starts over, so does the count.
        clearLatchWindows()
        apac?.reset()
    }
    override fun close() { apac?.close() }

    /** Metadata failure that is specifically about the APAC cookie. */
    private class ApacMetadataException(message: String) : IOException(message)

    companion object {
        val RECORD_LENGTHS = 43..1_048_580

        // Sustained-failure windows, not frame ceilings: a prebuffer burst
        // can carry hundreds of bad/missing-cookie frames in milliseconds
        // and still heal, so it must not latch. The minimum counts keep two
        // isolated drops either side of a pause from spanning a window.
        private const val FAILURE_LATCH_NANOS = 3_000_000_000L
        private const val MIN_CONSECUTIVE_FAILURES = 8
        private const val MISSING_COOKIE_LATCH_NANOS = 5_000_000_000L
        private const val MIN_MISSING_COOKIE_FRAMES = 32

        fun mediaTimeToRtp(value: Long, scale: Int): Long {
            if (scale <= 0) throw IOException("Invalid APAP media timescale")
            val (quotient, remainder) = BigInteger.valueOf(value).multiply(BigInteger.valueOf(48_000))
                .divideAndRemainder(BigInteger.valueOf(scale.toLong()))
            val floor = if (remainder.signum() < 0) quotient - BigInteger.ONE else quotient
            return floor.toLong() and 0xffff_ffffL
        }

        private val blocks = intArrayOf(1, 2, 3, 6)

        /** Reject non-E-AC-3 data before feeding the platform decoder. */
        private fun eac3Samples(audio: ByteArray): Int? {
            if (audio.size < 6 || audio[0] != 0x0b.toByte() || audio[1] != 0x77.toByte()) return null
            val header = audio[4].toInt() and 255
            val bitstream = (audio[5].toInt() and 255) shr 3
            val frameBytes = (((audio[2].toInt() and 7) shl 8) + (audio[3].toInt() and 255) + 1) * 2
            if (header shr 6 != 0 || bitstream !in 11..16 || frameBytes !in 6..audio.size) return null
            return blocks[(header shr 4) and 3] * 256
        }
    }
}

object DolbyBufferedFormats {
    val decoderInputs = listOf(
        51 to (AudioCodecKind.EAC3_JOC to 8),
        50 to (AudioCodecKind.EAC3 to 6),
        49 to (AudioCodecKind.EAC3 to 2),
        91 to (AudioCodecKind.EAC3 to 6),
    )
    internal const val AAC_INDEX = 23

    internal fun format(index: Int): AudioFormat? {
        val (codec, channels) = if (index == AAC_INDEX) AudioCodecKind.AAC_LC to 2
        else decoderInputs.firstOrNull { it.first == index }?.second ?: return null
        return AudioFormat(codec, 48_000, channels, BufferedAudioStream.STREAM_TYPE)
    }
}

/**
 * A failure latch window measured in time, not frames: [record] reports true
 * only once at least [minCount] events have arrived spanning more than
 * [latchNanos], so a burst of buffered frames cannot latch on its own. A gap
 * longer than the window (pause, track change) or [clear] restarts it.
 */
internal class SustainedFailureWindow(
    private val latchNanos: Long,
    private val minCount: Int,
) {
    var count = 0
        private set
    var elapsedMillis = 0L
        private set
    private var sinceNs: Long? = null
    private var lastNs = 0L

    fun record(nowNs: Long): Boolean {
        val since = sinceNs
        if (since == null || nowNs - lastNs > latchNanos) {
            sinceNs = nowNs
            count = 0
        }
        count++
        lastNs = nowNs
        elapsedMillis = (nowNs - sinceNs!!) / 1_000_000
        return count >= minCount && nowNs - sinceNs!! > latchNanos
    }

    fun clear() {
        count = 0
        elapsedMillis = 0
        sinceNs = null
    }
}
