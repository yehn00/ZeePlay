package com.shilapi.xcertplay

import android.content.Intent
import android.hardware.display.DisplayManager
import android.os.Looper
import android.view.Display
import com.shilapi.xcertplay.airplay.CarPlayNavigationState
import com.shilapi.xcertplay.hud.ClusterTurnGuidance
import com.shilapi.xcertplay.hud.zeekr.ZeekrDisplayRouter
import com.shilapi.xcertplay.hud.zeekr.ZeekrHabHudOutput
import com.shilapi.xcertplay.media.AndroidMediaSink
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowDisplayManager
import org.robolectric.util.ReflectionHelpers
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class ZeekrHudHostTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val manager get() = context.getSystemService(DisplayManager::class.java)!!
    private val addedDisplays = ArrayList<Int>()
    private var host: ZeekrHudHost? = null

    @Before
    fun setUp() {
        DiagnosticLogBuffer.resetForTest(1_000L)
        HudDiagnosticsStore.resetForTest()
        CarPlayNavigationState.reset()
        WheelKeyLog.reset()
    }

    @After
    fun tearDown() {
        host?.stop()
        host = null
        shadowOf(Looper.getMainLooper()).idle()
        for (id in addedDisplays) {
            runCatching { ShadowDisplayManager.removeDisplay(id) }
        }
        addedDisplays.clear()
        CarPlayNavigationState.reset()
        HudDiagnosticsStore.resetForTest()
    }

    private fun addTestDisplay(spec: String, name: String, flags: Int): Int {
        val id = ShadowDisplayManager.addDisplay(spec, 5)
        addedDisplays += id
        shadowOf(manager.getDisplay(id)).apply {
            setName(name)
            setFlags(flags)
        }
        return id
    }

    @Test
    fun startRunsArHudAndLogsDiagnosticsEvenWhenDisplayNullAndHabUnsupported() {
        val activity = Robolectric.buildActivity(DiPlayActivity::class.java).get()
        val h = ZeekrHudHost(activity, mock(AndroidMediaSink::class.java)).also { host = it }
        ReflectionHelpers.setField(h, "habSupported", false)

        h.start()
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(HudDiagnosticsStore.snapshot().host.running)
        assertFalse(HudDiagnosticsStore.snapshot().host.presentationActive)
        assertNotNull(ReflectionHelpers.getField<Any?>(h, "ticker"))
        val (boot, _, _) = DiagnosticLogBuffer.snapshots()
        assertTrue(boot.any { it.tag == "DISP" })
        assertTrue(boot.any { it.tag == "HAB" })
    }

    @Test
    fun habTripsAfterThreeConsecutiveOpenFailuresAndResetsOnStop() {
        val activity = Robolectric.buildActivity(DiPlayActivity::class.java).get()
        val h = ZeekrHudHost(activity, mock(AndroidMediaSink::class.java)).also { host = it }
        ReflectionHelpers.setField(h, "habSupported", true)
        ZeekrInteractionSettings.setHudEnabled(activity, true)
        ZeekrHudSettings.setMode(activity, ZeekrHudSettings.MODE_COMPACT)
        CarPlayNavigationState.setTurnGuidance(ClusterTurnGuidance(1, 0, 100, "Road"))

        Mockito.mockConstruction(ZeekrHabHudOutput::class.java) { output, _ ->
            `when`(output.start()).thenReturn(false)
            `when`(output.available).thenReturn(false)
            `when`(output.lastFailureReason).thenReturn("habOpen=-1")
        }.use { outputs ->
            fun push() = ReflectionHelpers.callInstanceMethod<Unit>(h, "pushHabFrame")
            push()
            assertEquals(1, outputs.constructed().size)
            assertFalse(HudDiagnosticsStore.snapshot().hab.tripped)

            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(4))
            push()
            assertEquals(2, outputs.constructed().size)
            assertFalse(HudDiagnosticsStore.snapshot().hab.tripped)

            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(4))
            push()
            assertEquals(3, outputs.constructed().size)
            assertTrue(HudDiagnosticsStore.snapshot().hab.tripped)

            // Further retries are stopped once tripped!
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10))
            push()
            assertEquals(3, outputs.constructed().size)

            h.stop()
            assertFalse(HudDiagnosticsStore.snapshot().hab.tripped)
        }
    }

    @Test
    fun habTripsAfterThreeFrameRejectionsViaCallback() {
        val activity = Robolectric.buildActivity(DiPlayActivity::class.java).get()
        val h = ZeekrHudHost(activity, mock(AndroidMediaSink::class.java)).also { host = it }
        ReflectionHelpers.setField(h, "habSupported", true)
        h.start()
        shadowOf(Looper.getMainLooper()).idle()

        fun reject(code: Int) = ReflectionHelpers.callInstanceMethod<Unit>(
            h,
            "onHabRejected",
            ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, code),
        )
        reject(-5)
        reject(-5)
        assertFalse(HudDiagnosticsStore.snapshot().hab.tripped)
        reject(-5)
        assertTrue(HudDiagnosticsStore.snapshot().hab.tripped)
        assertEquals(-5, HudDiagnosticsStore.snapshot().hab.lastRejectCode)
    }

    @Test
    fun displayListenerHotPlugsPresentationResetsStateAndIgnoresUnrelatedDisplays() {
        val activity = Robolectric.buildActivity(DiPlayActivity::class.java).get()
        val h = ZeekrHudHost(activity, mock(AndroidMediaSink::class.java)).also { host = it }
        ReflectionHelpers.setField(h, "habSupported", false)

        h.start()
        shadowOf(Looper.getMainLooper()).idle()
        // The host's ticker is a real wall-clock executor that Robolectric does not drive; stop it
        // so a background tick cannot re-apply the layout between the reset and the assertions.
        ReflectionHelpers.getField<java.util.concurrent.ScheduledExecutorService?>(h, "ticker")?.shutdownNow()
        ReflectionHelpers.setField(h, "ticker", null)
        assertFalse(HudDiagnosticsStore.snapshot().host.presentationActive)

        // Hot-plug a 1280x720 HUD display -> Presentation opens and cached layout/guidance reset.
        val hudId = addTestDisplay("w1280dp-h720dp-mdpi", "Zeekr-HUD", Display.FLAG_PRESENTATION)
        ReflectionHelpers.setField(h, "lastLayout", ZeekrHudPresentation.Layout(1, 1, 30, 50, 50))
        ReflectionHelpers.setField(h, "lastGuidance", ClusterTurnGuidance(1, 0, 50, "Rd"))
        ReflectionHelpers.callInstanceMethod<Unit>(h, "onDisplaysUpdated")
        shadowOf(Looper.getMainLooper()).idle()

        val pres1 = ReflectionHelpers.getField<ZeekrHudPresentation?>(h, "presentation")
        assertNotNull(pres1)
        assertTrue(HudDiagnosticsStore.snapshot().host.presentationActive)
        assertNull(ReflectionHelpers.getField<Any?>(h, "lastLayout"))
        assertNull(ReflectionHelpers.getField<Any?>(h, "lastGuidance"))

        // Adding an unrelated rear display does NOT churn the active HUD presentation.
        addTestDisplay("w1920dp-h1080dp-mdpi", "RearDisplay", Display.FLAG_PRESENTATION)
        ReflectionHelpers.callInstanceMethod<Unit>(h, "onDisplaysUpdated")
        shadowOf(Looper.getMainLooper()).idle()
        val pres2 = ReflectionHelpers.getField<ZeekrHudPresentation?>(h, "presentation")
        assertTrue(pres1 === pres2)

        // Removing the HUD display tears down Presentation cleanly.
        ShadowDisplayManager.removeDisplay(hudId)
        ReflectionHelpers.callInstanceMethod<Unit>(h, "onDisplaysUpdated")
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(ReflectionHelpers.getField<ZeekrHudPresentation?>(h, "presentation"))
        assertFalse(HudDiagnosticsStore.snapshot().host.presentationActive)
    }

    @Test
    fun clusterDisplaySelectionRemainsIndependentFromHudClassifier() {
        addTestDisplay("w2560dp-h536dp-mdpi", "Cluster", Display.FLAG_PRESENTATION)
        val picked = ZeekrDisplayRouter.clusterDisplay(context)
        assertNotNull(picked)
        assertNull(ZeekrDisplayRouter.hudDisplay(context))
    }

    @Test
    fun diagnosticsQrDialogOpensAndRendersInDiagnosticsCategory() {
        val screen = Robolectric.buildActivity(
            DiPlayActivity::class.java,
            Intent(context, DiPlayActivity::class.java).putExtra("page", "settings"),
        ).setup().get()
        try {
            ReflectionHelpers.callInstanceMethod<Unit>(
                screen,
                "openSettingsCategory",
                ReflectionHelpers.ClassParameter.from(SettingsCategory::class.java, SettingsCategory.DIAGNOSTICS),
            )
            ReflectionHelpers.callInstanceMethod<Unit>(screen, "showDiagnosticQrDialog")
            val dialog = ShadowAlertDialog.getLatestAlertDialog()
            assertNotNull(dialog)
            assertTrue(dialog.isShowing)
            dialog.dismiss()
        } finally {
            screen.finish()
        }
    }
}
