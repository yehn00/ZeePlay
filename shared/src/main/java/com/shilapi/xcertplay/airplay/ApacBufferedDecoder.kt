package com.shilapi.xcertplay.airplay

import android.media.AudioFormat as AndroidAudioFormat
import com.shilapi.xcertplay.media.NativeApacBridge
import java.io.Closeable
import java.io.IOException
import kotlin.math.roundToInt

internal object ApacBufferedFormats {
    val offered = listOf(68, 65, 23)
    fun channels(index: Int): Int? = when (index) {
        65 -> 6
        68 -> 12
        else -> null
    }
}

/** A type-103 decoder owns its cookie cache and one native decoder at a time. */
internal class ApacBufferedDecoder : Closeable {
    data class Frame(val pcm: ByteArray, val samples: Int, val format: AudioFormat)

    /** Why the last [decode] produced no frame; lets the caller tell a transient
     *  wait for the cookie from a decoder that will never produce audio. */
    enum class Miss { MISSING_COOKIE, ZERO_FRAME, CLOSED }

    @Volatile var lastMiss: Miss? = null
        private set

    private val cookies = LinkedHashMap<Long, ByteArray>()
    private var cookieId: Long? = null
    private var activeCookie: ByteArray? = null
    private var handle = 0L
    private var channels = 0
    private var order = IntArray(0)
    private var mask = 0
    private var output = FloatArray(0)
    private var closed = false

    @Synchronized fun cookie(id: Long, value: ByteArray?): Boolean {
        if (closed) return false
        if (value != null) {
            if (value.size !in 14..4096) return false
            if (id !in cookies && cookies.size >= 16) cookies.remove(cookies.keys.first())
            cookies[id] = value.clone()
        }
        cookieId = id
        return true
    }

    @Synchronized fun decode(index: Int, packet: ByteArray): Frame? {
        if (closed) { lastMiss = Miss.CLOSED; return null }
        val cookie = cookies[cookieId] ?: run { // SETMAGICCOOKIE or inline CSD can arrive separately.
            lastMiss = Miss.MISSING_COOKIE
            return null
        }
        if (activeCookie?.contentEquals(cookie) != true) open(index, cookie)
        if (channels != ApacBufferedFormats.channels(index)) throw IOException("APAC index changed without matching cookie")
        val samples = NativeApacBridge.nativeDecode(handle, packet, output)
        if (samples == 0) { lastMiss = Miss.ZERO_FRAME; return null }
        if (samples !in 1..(output.size / channels)) throw IOException("Invalid APAC decoder frame count $samples")
        val count = samples * channels
        val pcm = ByteArray(count * 2)
        for (frame in 0 until samples) {
            val base = frame * channels
            for (out in order.indices) {
                val sample = output[base + order[out]].takeIf(Float::isFinite) ?: 0f
                val value = (sample.coerceIn(-1f, 1f) * 32768f).roundToInt().coerceIn(-32768, 32767)
                val offset = (base + out) * 2
                pcm[offset] = (value shr 8).toByte() // The sink's LPCM RTP payload is big endian.
                pcm[offset + 1] = value.toByte()
            }
        }
        lastMiss = null
        return Frame(pcm, samples, AudioFormat(AudioCodecKind.LPCM, 48_000, channels, 96,
            spatialChannelMask = mask))
    }

    private fun open(index: Int, cookie: ByteArray) {
        releaseHandle()
        if (cookie.size < 14) throw IOException("Invalid APAC configuration cookie")
        val info = IntArray(6)
        handle = NativeApacBridge.nativeCreate(cookie, info)
        if (handle == 0L) throw IOException("APAC cookie rejected: stage=${info[3]} status=${info[4]}")
        try {
            channels = info[1]
            if (info[0] != 48_000 || channels != ApacBufferedFormats.channels(index) || info[2] !in 1..8192) {
                throw IOException("Unsupported APAC decoder geometry")
            }
            val layoutTag = NativeApacBridge.nativeChannelLayoutTag(handle)
            val layout = channelLayouts[layoutTag] ?: throw IOException("Unknown APAC channel layout $layoutTag")
            if (layout.size != channels) throw IOException("APAC channel layout does not match decoder")
            order = layout.indices.sortedBy { layout[it] }.toIntArray()
            mask = layout.reduce(Int::or)
            output = FloatArray(info[2] * channels)
            activeCookie = cookie
        } catch (error: Exception) {
            releaseHandle()
            throw error
        }
    }

    @Synchronized fun reset() {
        if (handle != 0L) NativeApacBridge.nativeReset(handle)
    }

    @Synchronized override fun close() {
        closed = true
        releaseHandle()
        cookies.clear()
    }

    private fun releaseHandle() {
        if (handle != 0L) NativeApacBridge.nativeDestroy(handle)
        handle = 0L
        activeCookie = null
    }

    internal companion object {
        val front = listOf(AndroidAudioFormat.CHANNEL_OUT_FRONT_LEFT, AndroidAudioFormat.CHANNEL_OUT_FRONT_RIGHT,
            AndroidAudioFormat.CHANNEL_OUT_FRONT_CENTER, AndroidAudioFormat.CHANNEL_OUT_LOW_FREQUENCY)
        val back = listOf(AndroidAudioFormat.CHANNEL_OUT_BACK_LEFT, AndroidAudioFormat.CHANNEL_OUT_BACK_RIGHT)
        val side = listOf(AndroidAudioFormat.CHANNEL_OUT_SIDE_LEFT, AndroidAudioFormat.CHANNEL_OUT_SIDE_RIGHT)
        val height = listOf(AndroidAudioFormat.CHANNEL_OUT_TOP_FRONT_LEFT, AndroidAudioFormat.CHANNEL_OUT_TOP_FRONT_RIGHT,
            AndroidAudioFormat.CHANNEL_OUT_TOP_BACK_LEFT, AndroidAudioFormat.CHANNEL_OUT_TOP_BACK_RIGHT)
        val channelLayouts = mapOf(
            7929862 to front + back,
            7995398 to front.take(2) + back + front.drop(2),
            8060934 to listOf(front[0], front[2], front[1]) + back + front[3],
            8126470 to listOf(front[2], front[0], front[1]) + back + front[3],
            // CoreAudio kAudioChannelLayoutTag_Atmos_7_1_4 ((192 << 16) | 12): L,R,C,LFE,Ls,Rs,Rls,Rrs,Ltf,Rtf,Ltr,Rtr.
            12582924 to front + side + back + height,
            13238284 to front.take(2) + side + back + front.drop(2) + height,
        )
    }
}
