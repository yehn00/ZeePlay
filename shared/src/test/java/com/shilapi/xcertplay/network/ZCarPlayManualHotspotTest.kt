package com.shilapi.xcertplay.network

import com.shilapi.xcertplay.orchestration.ManualHotspotBand
import java.net.Inet4Address
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Test

class ZCarPlayManualHotspotTest {
    private fun v4(value: String): Inet4Address = InetAddress.getByName(value) as Inet4Address

    @Test
    fun zcarplayInterfaceScoreRanksApAboveP2pAndWlan() {
        assertEquals(130, ZCarPlayManualHotspot.score("ap0", v4("192.168.1.5")))
        assertEquals(120, ZCarPlayManualHotspot.score("softap1", v4("10.0.0.5")))
        assertEquals(100, ZCarPlayManualHotspot.score("p2p0", v4("10.0.0.5")))
        assertEquals(90, ZCarPlayManualHotspot.score("wlan0", v4("172.16.0.5")))
        assertEquals(20, ZCarPlayManualHotspot.score("eth0", v4("10.0.0.5")))
    }

    @Test
    fun zcarplayLiveChannelConversion() {
        assertEquals(1, ZCarPlayManualHotspot.channelFromFrequency(2412))
        assertEquals(6, ZCarPlayManualHotspot.channelFromFrequency(2437))
        assertEquals(14, ZCarPlayManualHotspot.channelFromFrequency(2484))
        assertEquals(36, ZCarPlayManualHotspot.channelFromFrequency(5180))
        assertEquals(1, ZCarPlayManualHotspot.channelFromFrequency(5955))
        assertEquals(0, ZCarPlayManualHotspot.channelFromFrequency(0))
    }

    @Test
    fun zcarplayBandLabelPrefersTheLiveFrequency() {
        assertEquals("2.4 GHz", ZCarPlayManualHotspot.bandLabel(2437, ManualHotspotBand.GHZ_5))
        assertEquals("5 GHz", ZCarPlayManualHotspot.bandLabel(5180, ManualHotspotBand.GHZ_2_4))
        assertEquals("6 GHz", ZCarPlayManualHotspot.bandLabel(5955, ManualHotspotBand.AUTO))
        assertEquals("5 GHz", ZCarPlayManualHotspot.bandLabel(null, ManualHotspotBand.GHZ_5))
        assertEquals("Auto", ZCarPlayManualHotspot.bandLabel(null, ManualHotspotBand.AUTO))
    }
}
