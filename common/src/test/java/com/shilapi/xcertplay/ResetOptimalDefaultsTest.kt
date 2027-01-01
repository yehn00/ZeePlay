package com.shilapi.xcertplay

import android.content.Context
import com.shilapi.xcertplay.host.BuildConfig
import com.shilapi.xcertplay.media.MediaAudioBuffer
import com.shilapi.xcertplay.media.SurroundUpmixer
import com.shilapi.xcertplay.media.ZeekrEqProcessor
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], manifest = Config.NONE)
class ResetOptimalDefaultsTest {
    @Test
    fun resetRestoresOptimalZeekrDefaultsWhilePreservingPairingAndHotspot() {
        val context: Context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("xcertplay_airplay", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()

        // Seed preserved connection / pairing credentials.
        AirPlayPersistence.saveWirelessEnabled(context, true)
        AirPlayPersistence.saveWirelessHotspotMode(context, WirelessHotspotMode.MANUAL)
        AirPlayPersistence.saveManualHotspotSsid(context, "ZeekrCast5G")
        AirPlayPersistence.saveManualHotspotPassphrase(context, "12345678")
        prefs.edit()
            .putString("identity_private", "aabb")
            .putString("pairing.iphone1", "ccdd")
            .putString("lockdown.dev1.host_id", "host-1")
            .commit()

        // Dirty every tuning knob away from optimal defaults.
        AirPlayPersistence.saveSmoothVideo(context, true)
        AirPlayPersistence.saveFps(context, 30)
        AirPlayPersistence.saveHevcEnabled(context, false)
        AirPlayPersistence.saveMediaBufferMillis(context, wireless = true, millis = MediaAudioBuffer.MOST_STABLE_MILLIS)
        AirPlayPersistence.saveBtSuspendDuringCarplay(context, true)
        AirPlayPersistence.saveClusterMapEnabled(context, false)
        AirPlayPersistence.saveCarPlayUltra(context, false)
        AirPlayPersistence.saveZeekrEqEnabled(context, false)
        AirPlayPersistence.saveZeekrEqPreset(context, 3)
        AirPlayPersistence.saveZeekrEqSvcEnabled(context, false)
        AirPlayPersistence.saveSurroundUpmixMode(context, SurroundUpmixer.Mode.SURROUND_7_1.ordinal)
        ZeekrHudSettings.setMode(context, ZeekrHudSettings.MODE_MAP)
        SplitScreenSettings.setEnabled(context, false)

        AirPlayPersistence.resetToOptimalDefaults(context)

        // Preserved credentials must remain untouched.
        assertTrue(AirPlayPersistence.loadWirelessEnabled(context))
        assertEquals(WirelessHotspotMode.MANUAL, AirPlayPersistence.loadWirelessHotspotMode(context))
        assertEquals("ZeekrCast5G", AirPlayPersistence.loadManualHotspotSsid(context))
        assertEquals("12345678", AirPlayPersistence.loadManualHotspotPassphrase(context))
        assertEquals("aabb", prefs.getString("identity_private", null))
        assertEquals("ccdd", prefs.getString("pairing.iphone1", null))
        assertEquals("host-1", prefs.getString("lockdown.dev1.host_id", null))

        // Optimal defaults must be restored.
        assertEquals(BuildConfig.IS_ZEEKR, AirPlayPersistence.loadDirectVideoOutput(context))
        assertEquals(!BuildConfig.IS_ZEEKR, AirPlayPersistence.loadSmoothVideo(context))
        assertEquals(MediaAudioBuffer.DEFAULT_MILLIS, AirPlayPersistence.loadMediaBufferMillis(context, wireless = true))
        assertFalse(AirPlayPersistence.loadBtSuspendDuringCarplay(context))
        assertTrue(SplitScreenSettings.enabled(context))
        assertEquals(ZeekrHudSettings.MODE_COMPACT, ZeekrHudSettings.mode(context))
        assertEquals(SurroundUpmixer.Mode.OFF, SurroundUpmixer.defaultMode)
        if (BuildConfig.IS_ZEEKR) {
            assertEquals(60, AirPlayPersistence.loadFps(context))
            assertTrue(AirPlayPersistence.loadHevcEnabled(context))
            assertTrue(AirPlayPersistence.loadClusterMapEnabled(context))
            assertTrue(AirPlayPersistence.loadCarPlayUltra(context))
            assertTrue(AirPlayPersistence.loadZeekrEqEnabled(context))
            assertEquals(0, AirPlayPersistence.loadZeekrEqPreset(context))
            assertTrue(AirPlayPersistence.loadZeekrEqSvcEnabled(context))
            assertTrue(ZeekrEqProcessor.defaultEnabled)
            assertEquals(ZeekrEqProcessor.Preset.entries[0], ZeekrEqProcessor.defaultPreset)
            assertTrue(ZeekrEqProcessor.svcEnabled)
        }
    }
}
