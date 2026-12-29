package com.shilapi.xcertplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ZeekrLanCinemaTest {
    @Test fun acceptsValidHttpAndHttpsUrlsIncludingLanIps() {
        val http = LanCinemaUrlValidator.validate("http://192.168.1.25:8080/movie.mp4")
        assertTrue(http.valid)
        assertEquals("http://192.168.1.25:8080/movie.mp4", http.normalizedUrl)

        val https = LanCinemaUrlValidator.validate("  https://cdn.example.com/stream/master.m3u8?token=abc  ")
        assertTrue(https.valid)
        assertEquals("https://cdn.example.com/stream/master.m3u8?token=abc", https.normalizedUrl)
        assertNull(https.reason)
    }

    @Test fun rejectsBlankMalformedOverlongAndControlChars() {
        assertFalse(LanCinemaUrlValidator.validate(null).valid)
        assertFalse(LanCinemaUrlValidator.validate("   ").valid)
        assertFalse(LanCinemaUrlValidator.validate("not a url").valid)
        assertFalse(LanCinemaUrlValidator.validate("https://example.com/a\r\nb.mp4").valid)

        val longUrl = "https://example.com/" + "a".repeat(LanCinemaUrlValidator.MAX_URL_LENGTH)
        assertFalse(LanCinemaUrlValidator.validate(longUrl).valid)
    }

    @Test fun rejectsUnsafeSchemesAndLoopbackAddresses() {
        val rejected = listOf(
            "file:///sdcard/movie.mp4",
            "content://media/external/video/1",
            "javascript:alert(1)",
            "data:text/html,hi",
            "rtsp://192.168.1.10/live",
            "http://localhost:8080/a.mp4",
            "http://sub.localhost/a.mp4",
            "http://127.0.0.1/a.mp4",
            "http://127.0.0.2:9000/a.mp4",
            "http://0.0.0.0/a.mp4",
            "http://[::1]/a.mp4",
            "http://[::]/a.mp4",
        )
        for (url in rejected) {
            val res = LanCinemaUrlValidator.validate(url)
            assertFalse("Expected rejection for $url", res.valid)
        }
    }

    @Test fun excludesTunnelCellularVirtualInterfacesAndBenchmarkRanges() {
        val excluded = listOf("tun0", "TUN1", "tap0", "rmnet0", "rmnet_data0", "ccmni0", "veth12", "docker0", "lo", "p2p-wlan0-0", "br0", "bridge0", "virbr0", "wwan0", "ipsec0", "")
        for (name in excluded) {
            assertTrue("Expected interface '$name' to be excluded", LanEndpointSelector.isExcludedInterfaceName(name))
        }
        assertFalse(LanEndpointSelector.isExcludedInterfaceName("ap0"))
        assertFalse(LanEndpointSelector.isExcludedInterfaceName("swlan0"))
        assertFalse(LanEndpointSelector.isExcludedInterfaceName("wlan0"))
        assertFalse(LanEndpointSelector.isExcludedInterfaceName("eth0"))

        assertTrue(LanEndpointSelector.isInternalBenchmarkIpv4("198.18.0.1"))
        assertTrue(LanEndpointSelector.isInternalBenchmarkIpv4("198.19.255.254"))
        assertTrue(LanEndpointSelector.isInternalBenchmarkIpv4("127.0.0.1"))
        assertTrue(LanEndpointSelector.isInternalBenchmarkIpv4("169.254.12.34"))
        assertFalse(LanEndpointSelector.isInternalBenchmarkIpv4("192.168.43.1"))
        assertFalse(LanEndpointSelector.isInternalBenchmarkIpv4("10.0.0.2"))
        assertFalse(LanEndpointSelector.isInternalBenchmarkIpv4("172.20.10.1"))
    }

    @Test fun ranksHotspotAboveWifiAboveEthernetAndPrefers192168() {
        val selected = LanEndpointSelector.selectAll(
            listOf(
                "rmnet0" to "10.10.10.10",
                "tun0" to "10.8.0.2",
                "ccmni0" to "10.20.30.40",
                "wlan0" to "198.18.0.1",
                "eth0" to "192.168.1.50",
                "wlan0" to "10.0.0.12",
                "wlan1" to "192.168.2.15",
                "swlan0" to "172.20.10.1",
                "ap0" to "192.168.43.1",
                "usb0" to "192.168.42.129",
            ),
        )
        assertEquals(
            listOf(
                LanEndpointSelector.Endpoint("ap0", "192.168.43.1", 110),
                LanEndpointSelector.Endpoint("swlan0", "172.20.10.1", 105),
                LanEndpointSelector.Endpoint("wlan1", "192.168.2.15", 105),
                LanEndpointSelector.Endpoint("wlan0", "10.0.0.12", 100),
                LanEndpointSelector.Endpoint("eth0", "192.168.1.50", 65),
            ),
            selected,
        )
    }
}
