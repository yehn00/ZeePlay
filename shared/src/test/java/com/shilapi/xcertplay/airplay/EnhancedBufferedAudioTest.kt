package com.shilapi.xcertplay.airplay

import java.io.DataInputStream
import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EnhancedBufferedAudioTest {
    private val receiver = EnhancedBufferedAudio(ByteArray(32) { it.toByte() }, listOf(50, 23), 23)

    @Test
    fun authenticatesDolbyAndSwitchesBackToAacWithinTheStream() {
        val dolby = receiver.read(input(DOLBY))!!
        assertEquals(0x123456, dolby.sequence)
        assertEquals(72_000L, dolby.timestamp)
        assertEquals(1536, dolby.samples)
        assertEquals(AudioCodecKind.EAC3, dolby.format?.codec)
        assertEquals(6, dolby.format?.channels)

        val aac = receiver.read(input(AAC))!!
        assertEquals(1024, aac.samples)
        assertEquals(AudioCodecKind.AAC_LC, aac.format?.codec)
        assertArrayEquals(hex("aabbccdd"), aac.rtp.copyOfRange(12, aac.rtp.size))
    }

    @Test
    fun tamperedRecordCannotSwitchFormat() {
        val tampered = hex(DOLBY).apply { this[20] = (this[20].toInt() xor 1).toByte() }
        assertNull(receiver.read(DataInputStream(tampered.inputStream())))
        assertEquals(AudioCodecKind.AAC_LC, receiver.read(input(AAC))!!.format?.codec)
    }

    @Test(expected = IOException::class)
    fun rejectsAnAuthenticatedButUnadvertisedFormat() {
        receiver.read(input(UNOFFERED))
    }

    @Test
    fun mediaTimeConvertsToTheWrappedSampleClock() {
        assertEquals(72_000L, EnhancedBufferedAudio.mediaTimeToRtp(3, 2))
        assertEquals(0xffff_ffffL, EnhancedBufferedAudio.mediaTimeToRtp(-1, 96_000))
    }

    @Test
    fun burstOfFailuresDoesNotLatchButSustainedFailuresDo() {
        val window = SustainedFailureWindow(3_000_000_000L, 8)
        // A prebuffer burst: hundreds of failures inside milliseconds.
        repeat(512) { assertFalse(window.record(it * 1_000_000L)) }
        // Still failing past the window: latch.
        assertTrue(window.record(3_100_000_000L))
    }

    @Test
    fun missingCookieWindowNeedsSustainedWaitAndGapRestartsIt() {
        val window = SustainedFailureWindow(5_000_000_000L, 32)
        repeat(512) { assertFalse(window.record(it * 1_000_000L)) }
        // A pause longer than the window restarts it instead of latching.
        assertFalse(window.record(20_000_000_000L))
        repeat(31) { assertFalse(window.record(20_000_000_000L + it * 100_000_000L)) }
        assertTrue(window.record(25_100_000_000L))
    }

    @Test
    fun invalidMagicCookieLatchesOnlyWhenApacIsSelected() {
        val failures = mutableListOf<String>()
        val onAac = EnhancedBufferedAudio(ByteArray(32), listOf(68, 65, 23), 23,
            ApacBufferedDecoder(), failures::add)
        assertFalse(onAac.setMagicCookie(1, ByteArray(4)))
        assertTrue(failures.isEmpty())

        val onApac = EnhancedBufferedAudio(ByteArray(32), listOf(68, 65, 23), 68,
            ApacBufferedDecoder(), failures::add)
        assertFalse(onApac.setMagicCookie(1, ByteArray(4)))
        assertEquals(1, failures.size)
        // A valid cookie installs without reporting.
        assertTrue(onApac.setMagicCookie(1, ByteArray(14)))
        assertEquals(1, failures.size)
    }

    private fun input(record: String) = DataInputStream(hex(record).inputStream())

    private fun hex(value: String): ByteArray = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private companion object {
        // Independently sealed with CryptoKit; the Dolby payload is a synthetic syncframe header.
        const val DOLBY = "00000037000000000000000300000002123456ede797f8aefba89f243fe8d6c428e42118dce0cd57115e74674e9f0e0102030405060708"
        const val AAC = "00000033000000000000000300000002123456ede7b2f80f376441b0e167f8437c05a4f3ffaaa4ae4079b40102030405060708"
        const val UNOFFERED = "00000037000000000000000300000002123456ede790f8aefba89f243fe8d6f197834d1ee09163ba49f13cb66dd0ac0102030405060708"
    }
}
