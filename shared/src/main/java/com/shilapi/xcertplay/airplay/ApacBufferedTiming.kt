package com.shilapi.xcertplay.airplay

import java.math.BigInteger
import kotlin.math.abs

/** APAP record timestamps use media time; RTSP also carries the phone's separate RTP anchor. */
internal class ApacBufferedTiming {
    private var rtpTime = 0L
    private var mediaTime = 0L
    private var scale = 48_000
    private var epochOffset = UNIX_OFFSET

    fun update(fields: Map<String, Any?>, nowNtp: BigInteger): Long? {
        val phoneSeconds = (fields["networkTimeSecs"] as? Number)?.toLong()
        if (phoneSeconds != null) {
            val seconds = nowNtp.shiftRight(32).toLong()
            epochOffset = when {
                withinClockTolerance(phoneSeconds, seconds) -> 0L
                withinClockTolerance(phoneSeconds, seconds - UNIX_OFFSET) -> UNIX_OFFSET
                else -> epochOffset
            }
        }
        val value = (fields["mediaTimeValue"] as? Number)?.toLong() ?: return null
        val mediaScale = (fields["mediaTimeScale"] as? Number)?.toLong()
            ?.takeIf { it in 1..Int.MAX_VALUE.toLong() }?.toInt() ?: return null
        val timestamp = EnhancedBufferedAudio.mediaTimeToRtp(value, mediaScale)
        rtpTime = (fields["rtpTime"] as? Number)?.toLong() ?: timestamp
        mediaTime = value
        scale = mediaScale
        return timestamp
    }

    fun anchor(nowNtp: BigInteger): Map<String, Any?> {
        val clock = nowNtp.add(BufferedAudioStream.millisToNtp(150))
        return mapOf(
            "rtpTime" to rtpTime,
            "mediaTimeValue" to mediaTime,
            "mediaTimeScale" to scale,
            "networkTimeSecs" to (clock.shiftRight(32).toLong() - epochOffset).toInt().toLong(),
            "networkTimeFrac" to (clock.toLong() shl 32),
            "networkTimeTimelineID" to 0L,
            "networkTimeFlags" to 0L,
            "status" to 0L,
        )
    }

    fun flushTimestamp(fields: Map<String, Any?>, nowNtp: BigInteger): Long? =
        update(mapOf("rtpTime" to fields["flushUntilTS"], "mediaTimeValue" to fields["flushUntilMediaTimeValue"],
            "mediaTimeScale" to fields["flushUntilMediaTimeScale"]), nowNtp)
            ?: (fields["flushUntilTS"] as? Number)?.toLong()

    private fun withinClockTolerance(first: Long, second: Long) =
        abs((first - second).toInt().toLong()) <= 600L

    private companion object { const val UNIX_OFFSET = 2_208_988_800L }
}
