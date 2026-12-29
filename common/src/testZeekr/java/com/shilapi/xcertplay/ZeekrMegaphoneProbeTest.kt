package com.shilapi.xcertplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ZeekrMegaphoneProbeTest {
    @Test fun cabinAndStandardOutputsReportNoExteriorChannel() {
        val report = ZeekrMegaphoneProbe.classifyDevices(
            listOf(
                AudioDeviceInfoSnapshot(1, 2, "Zeekr DHU Speaker", ""),
                AudioDeviceInfoSnapshot(2, 8, "BT A2DP", "AA:BB:CC:DD:EE:FF"),
                AudioDeviceInfoSnapshot(3, 21, "CAR_MEDIA_BUS", "bus0_media_out"),
            ),
        )
        assertTrue(report.exteriorCandidates.isEmpty())
        assertEquals(ZeekrMegaphoneProbe.NO_CHANNEL_VERDICT, report.verdict)
        assertEquals(AudioChannelKind.CABIN_SPEAKER, report.devices[0].kind)
        assertEquals(AudioChannelKind.STANDARD_OUTPUT, report.devices[1].kind)
        assertEquals(AudioChannelKind.BUS_OR_UNKNOWN, report.devices[2].kind)
    }

    @Test fun exteriorKeywordsAreFlaggedWithoutEnablingOutput() {
        val report = ZeekrMegaphoneProbe.classifyDevices(
            listOf(
                AudioDeviceInfoSnapshot(1, 2, "Cabin Speaker", ""),
                AudioDeviceInfoSnapshot(4, 21, "AVAS Unit", "bus_ext_pedestrian"),
                AudioDeviceInfoSnapshot(5, 0, "车外喊话器", ""),
            ),
        )
        assertEquals(2, report.exteriorCandidates.size)
        assertEquals(AudioChannelKind.EXTERIOR_CANDIDATE, report.devices[1].kind)
        assertEquals(AudioChannelKind.EXTERIOR_CANDIDATE, report.devices[2].kind)
        assertTrue(report.verdict.contains("只读禁用"))
        assertTrue(report.verdict.contains("2"))
    }

    @Test fun emptyDeviceListReturnsSafeDefaultVerdict() {
        val report = ZeekrMegaphoneProbe.classifyDevices(emptyList())
        assertTrue(report.devices.isEmpty())
        assertTrue(report.exteriorCandidates.isEmpty())
        assertEquals(ZeekrMegaphoneProbe.NO_CHANNEL_VERDICT, report.verdict)
    }
}
