package com.shilapi.xcertplay

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Binder
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import com.shilapi.xcertplay.media.CarPlayNowPlaying
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.eq
import org.mockito.ArgumentMatchers.anyString
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.nullable
import org.mockito.Mockito.`when`
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockConstruction
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], shadows = [FileProviderPathTestShadow::class])
class ZeekrMediaSourceTest {
    @Test fun lrclibSearchReturnsLyricsWhenDirectLookupMisses() {
        assertLyricLookup(cachedText = null, searchOnly = true)
    }

    @Test fun invalidCacheIsReplacedWithOnlineLyrics() {
        assertLyricLookup(cachedText = "incomplete cache", searchOnly = false)
    }

    private fun assertLyricLookup(cachedText: String?, searchOnly: Boolean) {
        val cacheDir = kotlin.io.path.createTempDirectory().toFile()
        val cacheFile = File(cacheDir, "carplay-lyrics/" + ZeekrLyricMatcher.cacheFileName("First", "Artist"))
        if (cachedText != null) {
            cacheFile.parentFile!!.mkdirs()
            cacheFile.writeText(cachedText)
        }
        val connectivity = mock(ConnectivityManager::class.java)
        val network = mock(Network::class.java)
        val capabilities = mock(NetworkCapabilities::class.java)
        `when`(connectivity.activeNetwork).thenReturn(network)
        `when`(connectivity.allNetworks).thenReturn(emptyArray<Network>())
        `when`(connectivity.getNetworkCapabilities(network)).thenReturn(capabilities)
        `when`(capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)).thenReturn(true)
        `when`(capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)).thenReturn(true)
        val lrc = "[00:00.00]Opening line"
        `when`(network.openConnection(any(URL::class.java))).thenAnswer {
            val url = it.getArgument<URL>(0)
            val body = when {
                url.host != "lrclib.net" -> null
                url.path == "/api/search" && searchOnly ->
                    """[{"trackName":"First","artistName":"Artist","duration":200.4,"instrumental":false,"syncedLyrics":"untimed text"},
                       {"trackName":"First","artistName":"Artist","duration":200.4,"instrumental":false,"syncedLyrics":"$lrc"}]"""
                url.path == "/api/get" && !searchOnly ->
                    """{"trackName":"First","artistName":"Artist","albumName":"Album","duration":200.4,"instrumental":false,"syncedLyrics":"$lrc"}"""
                else -> null
            }
            mock(HttpURLConnection::class.java).apply {
                `when`(responseCode).thenReturn(if (body == null) 404 else 200)
                if (body != null) `when`(inputStream).thenReturn(body.byteInputStream())
                `when`(outputStream).thenReturn(java.io.ByteArrayOutputStream())
            }
        }
        val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getCacheDir() = cacheDir
            override fun getSystemService(name: String): Any? =
                if (name == Context.CONNECTIVITY_SERVICE) connectivity else super.getSystemService(name)
        }
        val thread = HandlerThread("lyric-test").apply { start() }
        val worker = Handler(thread.looper)
        val result = LinkedBlockingQueue<String>()
        val song = CarPlayNowPlaying(title = "First", artist = "Artist", album = "Album", durationMillis = 200_000)
        lateinit var provider: ZeekrMediaLyrics
        provider = ZeekrMediaLyrics(context, worker) { result.add(provider.forTrack(song).text) }
        try {
            worker.post { provider.forTrack(song) }
            assertEquals(lrc, result.poll(5, TimeUnit.SECONDS))
            assertEquals(lrc, cacheFile.readText())
            val sidecar = File(cacheFile.parentFile, ZeekrLyricMatcher.sidecarFileName("First", "Artist"))
            assertTrue(sidecar.isFile)
            assertEquals(200_400L, JSONObject(sidecar.readText()).getLong("durationMillis"))
        } finally {
            worker.post { provider.close() }
            thread.quitSafely()
            thread.join(5_000)
            cacheDir.deleteRecursively()
        }
    }

    @Test fun pausedLyricIsRetriedWhenTheCarAcceptsDetailsWithoutAResultInteger() {
        val car = FakeCar().apply { omitDetailsResult = true; rejectLineOnce = true }
        ZeekrInteractionSettings.setLyricsEnabled(car.context, true)
        val song = CarPlayNowPlaying(title = "First", playing = false, elapsedMillis = 0)
        mockConstruction(ZeekrMediaLyrics::class.java) { provider, _ ->
            `when`(provider.forTrack(song)).thenReturn(ZeekrTimedLyrics.parse("[00:00.00]Intro"))
        }.use {
            val source = ZeekrMediaSource(car.context, { true }, Handler(Looper.getMainLooper()))
            try {
                source.start()
                source.update(song, null)
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(800))
                assertEquals(listOf("details:Intro", "details:Intro", "line:Intro"), car.lyricCalls)
            } finally { source.close(); idle() }
        }
    }

    @Test fun routesLyricProgressAgainAfterMediaCenterReregisters() {
        val car = FakeCar().apply { rejectProgressOnce = true }
        ZeekrInteractionSettings.setLyricsEnabled(car.context, true)
        val source = ZeekrMediaSource(car.context, { true }, Handler(Looper.getMainLooper()))
        try {
            source.start()
            source.update(CarPlayNowPlaying(title = "First", elapsedMillis = 1), null)
            idle()
            assertTrue(car.routedProgress.isEmpty())
            car.disconnected()
            idle()
            car.connected()
            idle()
            assertArrayEquals(byteArrayOf(8, 1), car.routedProgress.lastOrNull())
        } finally { source.close(); idle() }
    }

    @Test fun lyricsBeforeTheFirstTimestampShowTheOpeningLine() {
        val timed = ZeekrTimedLyrics.parse("[00:03.00]Verse")
        assertEquals("Verse", timed.lineAt(0))
        assertEquals("Verse", timed.lineAt(3_000))
    }

    @Test fun lyricSearchAcceptsVersionAndFeaturedArtistSuffixes() {
        val matcher = ZeekrLyricMatcher
        assertNotNull(matcher.score("The Song", "Artist", 200_000, "The Song (Remastered)", "Artist", 201_000))
        assertNull(matcher.score("The Song", "Artist", 200_000, "Another Song", "Artist", 200_000))
        assertNotNull(matcher.score("The Song", "Artist", 200_000, "The Song", "Artist feat. Guest", 200_000))
        assertNull(matcher.score("The Song", "Artist", 200_000, "The Song", "Other", 200_000))
        assertNull(matcher.score("!", "Artist", 200_000, "The Song", "Artist", 200_000))
        assertNull(matcher.score("The Song", "Artist", 200_000, "", "Artist", 200_000))
    }

    @Test fun lyricScoringRanksArtistAndTitleStrength() {
        val matcher = ZeekrLyricMatcher
        val exact = matcher.score("Song", "A", 200_000, "Song", "A", 200_000)!!
        val main = matcher.score("Song", "A", 200_000, "Song", "A / B", 200_000)!!
        val token = matcher.score("Song", "A / B", 200_000, "Song", "C / B", 200_000)!!
        val base = matcher.score("Song", "A", 200_000, "Song (Remastered)", "A", 200_000)!!
        assertTrue(exact > main && main > token)
        assertTrue(exact > base)
        // Duration difference is a penalty, not first-come-first-served.
        val closer = matcher.score("Song", "A", 200_000, "Song", "A", 200_500)!!
        val farther = matcher.score("Song", "A", 200_000, "Song", "A", 202_500)!!
        assertTrue(closer > farther)
        // Token artist plus base title is below the minimum score.
        assertNull(matcher.score("Song", "A / B", 200_000, "Song (Remastered)", "C / B", 200_000))
    }

    @Test fun lyricArtistOrderSwapsAndInversionMatch() {
        val matcher = ZeekrLyricMatcher
        // 合唱对调 / feat 对调: same words, other order.
        assertNotNull(matcher.score("Song", "A & B", 200_000, "Song", "B & A", 200_000))
        assertNotNull(matcher.score("Song", "A feat. B", 200_000, "Song", "B feat. A", 200_000))
        // Main artist hit on either side, with every collaboration separator.
        for (candidate in listOf("A x B", "A × B", "A with B", "A vs. B", "A • B", "B / A")) {
            assertNotNull(candidate, matcher.score("Song", "A", 200_000, "Song", candidate, 200_000))
        }
        assertNotNull(matcher.score("Song", "B / A", 200_000, "Song", "A", 200_000))
        assertNotNull(matcher.score("Song", "A / B", 200_000, "Song", "B", 200_000))
        // 英文倒置, strong enough for the 3-8s band.
        assertNotNull(matcher.score("Song", "Smith, John", 200_000, "Song", "John Smith", 205_000))
        assertNotNull(matcher.score("Song", "John Smith", 200_000, "Song", "Smith", 200_000))
        assertNull(matcher.score("Song", "The National", 200_000, "Song", "The xx", 200_000))
    }

    @Test fun lyricVersionWordsRejectOnlyWhenQueryLacksThem() {
        val matcher = ZeekrLyricMatcher
        for (candidate in listOf(
            "Song (Live)", "Song - Live", "Song (Remix)", "Song (DJ版)", "Song（伴奏）",
            "Song (Acoustic)", "Song（翻唱）", "Song (Cover)", "Song（现场）",
            "Song (Sped Up)", "Song (Slowed)", "Song (Reverb)", "Song（纯音乐）", "Song Live",
        )) {
            assertNull(candidate, matcher.score("Song", "A", 200_000, candidate, "A", 200_000))
        }
        // Word boundaries: Alive/Olive are not Live, and a leading Live is title text.
        assertNotNull(matcher.score("Alive", "A", 200_000, "Alive", "A", 200_000))
        assertNotNull(matcher.score("Olive", "A", 200_000, "Olive", "A", 200_000))
        assertNotNull(matcher.score("Live Forever", "A", 200_000, "Live Forever", "A", 200_000))
        // Query carrying the version word may match the same version.
        assertNotNull(matcher.score("Song (Live)", "A", 200_000, "Song (Live)", "A", 200_000))
    }

    @Test fun lyricDurationBandsAndMissingDurations() {
        val matcher = ZeekrLyricMatcher
        // <=3s: token artist is enough. 3-8s: strong artist + exact title + same version words.
        assertNotNull(matcher.score("Song", "A / B", 200_000, "Song", "C / B", 203_000))
        assertNull(matcher.score("Song", "A / B", 200_000, "Song", "C / B", 203_001))
        assertNotNull(matcher.score("Song", "A", 200_000, "Song", "A / B", 208_000))
        assertNull(matcher.score("Song", "A", 200_000, "Song", "A", 208_001))
        assertNull(matcher.score("Song", "A", 200_000, "Song (Remastered)", "A", 205_000))
        assertNull(matcher.score("Song (Live)", "A", 200_000, "Song", "A", 205_000))
        // Candidate duration 0 does not bypass: exact artist + exact title or nothing.
        assertNotNull(matcher.score("Song", "A", 200_000, "Song", "A", 0))
        assertNull(matcher.score("Song", "A", 200_000, "Song", "A / B", 0))
        assertNull(matcher.score("Song", "A", 200_000, "Song (Remastered)", "A", 0))
        // Query duration missing is written down the same way.
        assertNotNull(matcher.score("Song", "A", null, "Song", "A", 200_000))
        assertNull(matcher.score("Song", "A", null, "Song", "A / B", 200_000))
        // Empty artist on either side needs exact title within 3s.
        assertNotNull(matcher.score("Song", "", 200_000, "Song", "A", 203_000))
        assertNull(matcher.score("Song", "", 200_000, "Song", "A", 203_001))
        assertNull(matcher.score("Song", "A", 200_000, "Song", "", 0))
        assertNull(matcher.score("Song", "", null, "Song", "A", 200_000))
    }

    @Test fun lrclibFloatDurationAndInstrumentalValidation() {
        val matcher = ZeekrLyricMatcher
        assertEquals(200_400L, matcher.durationMillisFromSeconds(200.4))
        assertEquals(0L, matcher.durationMillisFromSeconds(Double.NaN))
        assertEquals(0L, matcher.durationMillisFromSeconds(0.0))
        assertNotNull(matcher.lrclibScore("Song", "A", 200_000, "Song", "A", 200.4, instrumental = false))
        assertNull(matcher.lrclibScore("Song", "A", 200_000, "Song", "A", 200.4, instrumental = true))
        assertNull(matcher.lrclibScore("Song", "A", 200_000, "Song (Live)", "A", 200.4, instrumental = false))
        assertNull(matcher.lrclibScore("Song", "A", 200_000, "", "A", 200.4, instrumental = false))
    }

    @Test fun lyricCacheKeyIsVersionedAndNormalized() {
        val matcher = ZeekrLyricMatcher
        assertTrue(matcher.cacheFileName("Song", "A").startsWith("v2-"))
        assertEquals(matcher.cacheFileName("Song ", "ARTIST"), matcher.cacheFileName("song", "artist"))
        assertTrue(matcher.sidecarFileName("Song", "A").endsWith(".meta"))
    }

    @Test fun mediaCardReceivesPlaybackDetailsThenTheNewLyricOnLineChanges() {
        val car = FakeCar()
        ZeekrInteractionSettings.setLyricsEnabled(car.context, true)
        val clock = shadowOf(Looper.getMainLooper())
        val song = CarPlayNowPlaying(title = "First", playing = true, elapsedMillis = 0)
        val paused = song.copy(playing = false, elapsedMillis = 2400)
        val next = song.copy(title = "Second", playing = false)
        val timed = ZeekrTimedLyrics.parse("[00:00.00]Intro\n[00:02.00]Verse")
        mockConstruction(ZeekrMediaLyrics::class.java) { provider, _ ->
            `when`(provider.forTrack(song)).thenReturn(timed)
            `when`(provider.forTrack(paused)).thenReturn(timed)
            `when`(provider.forTrack(next)).thenReturn(ZeekrTimedLyrics.parse("[00:00.00]Verse"))
        }.use {
            val source = ZeekrMediaSource(car.context, { true }, Handler(Looper.getMainLooper()))
            try {
                source.start()
                source.update(song, null)
                idle()
                assertEquals(listOf("details:Intro", "line:Intro"), car.lyricCalls)
                car.lyricCalls.clear()
                clock.idleFor(java.time.Duration.ofMillis(2400))
                assertEquals(listOf("details:Verse", "line:Verse"), car.lyricCalls)
                source.update(paused, null)
                idle()
                car.lyricCalls.clear()
                clock.idleFor(java.time.Duration.ofSeconds(3))
                assertTrue(car.lyricCalls.isEmpty())
                source.update(next, null)
                idle()
                assertEquals(listOf("details:Verse", "line:Verse"), car.lyricCalls)
            } finally { source.close(); idle() }
        }
    }

    @Test fun lyricCardReceivesReferenceProgressWithoutADuplicateUpdate() {
        val car = FakeCar()
        ZeekrInteractionSettings.setLyricsEnabled(car.context, true)
        val source = ZeekrMediaSource(car.context, { true }, Handler(Looper.getMainLooper()))
        val clock = shadowOf(Looper.getMainLooper())
        val first = CarPlayNowPlaying(title = "First", elapsedMillis = 300)
        val second = CarPlayNowPlaying(title = "Second", elapsedMillis = 1)
        try {
            source.start()
            idle()
            source.update(first, null)
            idle()
            assertArrayEquals(byteArrayOf(8, 0xac.toByte(), 2), car.routedProgress.single())
            clock.idleFor(java.time.Duration.ofMillis(100))
            assertEquals(1, car.routedProgress.size)

            source.update(second, null)
            idle()
            assertArrayEquals(byteArrayOf(8, 1), car.routedProgress.last())
        } finally {
            source.close()
            clock.idleFor(java.time.Duration.ofMillis(100))
        }
        assertEquals(2, car.routedProgress.size)
    }

    @Test fun registrationWithOnlyATokenRetriesAndPublishesTheLatestTrack() {
        val car = FakeCar(delayed = true)
        val source = ZeekrMediaSource(car.context, { true }, Handler(Looper.getMainLooper()))
        try {
            source.start()
            source.update(CarPlayNowPlaying(title = "Phone song"), null)
            idle()
            val firstReceiver = car.mediaReceiver!!
            ZeekrMediaProtocol.command(car.tokenReceiver!!, ZeekrMediaProtocol.TOKEN_CALLBACK, 1) {
                it.writeStrongBinder(car.identity)
            }
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(5))
            assertEquals(2, car.registrations)
            assertNull(car.title)
            ZeekrMediaProtocol.command(firstReceiver, ZeekrMediaProtocol.MEDIA_CALLBACK, 2) {
                it.writeStrongBinder(car.media)
            }
            idle()
            assertEquals(0, car.unregistered)
            car.deliver()
            idle()
            assertEquals("Phone song", car.title)
        } finally { source.close(); idle() }
    }

    @org.junit.After fun resetInteractionPreferences() {
        RuntimeEnvironment.getApplication().getSharedPreferences("zeekr_interaction", 0).edit().clear().commit()
    }

    @Test fun disabledMediaIntegrationDoesNotBindTheVehicleService() {
        val car = FakeCar()
        ZeekrInteractionSettings.setMediaEnabled(car.context, false)
        assertNull(createVehicleMediaSource(car.context, Handler(Looper.getMainLooper()), { true }, { true }))
        idle()
        assertEquals(0, car.binds)
    }

    @Test fun automaticSourceSelectionCanBeDisabledWithoutLosingMetadata() {
        val car = FakeCar()
        ZeekrInteractionSettings.setAutoSelect(car.context, false)
        val source = ZeekrMediaSource(car.context, { true }, Handler(Looper.getMainLooper()))
        try {
            source.start()
            source.update(CarPlayNowPlaying(title = "Phone song", playing = true), null)
            idle()
            assertEquals("Phone song", car.title)
            assertEquals(0, car.claims)
        } finally { source.close(); idle() }
    }

    @Test fun disabledVehicleControlsDoNotForwardPlaybackCommands() {
        val car = FakeCar()
        ZeekrInteractionSettings.setControlsEnabled(car.context, false)
        val source = ZeekrMediaSource(car.context, { fail("disabled vehicle controls forwarded a command"); false }, Handler(Looper.getMainLooper()))
        try {
            source.start()
            idle()
            assertFalse(source.select(38, 0))
        } finally { source.close(); idle() }
    }

    @Test fun editionFactoryCannotStartOrSendAfterItsControllerIsReleased() {
        val car = FakeCar()
        val source = requireNotNull(createVehicleMediaSource(car.context, Handler(Looper.getMainLooper()),
            current = { false }, send = { fail("released controller received a media command"); false }))
        source.deactivate()
        idle()
        assertEquals(0, car.binds)
        assertFalse(source.select(38, 0))
        source.close()
        idle()
    }

    @Test fun unavailableCoreUsesDirectSupportServiceAndPublishesThePhoneSource() {
        val car = FakeCar(initFailures = Int.MAX_VALUE, initFailureReason = 305, directPresent = true)
        val sent = mutableListOf<Int>()
        val source = ZeekrMediaSource(car.context, { sent += it; true }, Handler(Looper.getMainLooper()))
        source.start()
        source.update(CarPlayNowPlaying(title = "Phone song", playing = true), null)
        idle()
        assertEquals(1, car.binds)
        assertEquals(0, car.initCalls)
        assertEquals(1, car.registrations)
        assertEquals(car.context.packageName, car.currentPackage)
        assertEquals("Phone song", car.title)
        assertTrue("mediaCenterUpdateSourceTypeList" in car.routedMethods)
        assertTrue("mediaCenterMediaPartRegister" in car.routedMethods)
        assertTrue("mediaCenterRequestPlay" in car.routedMethods)
        assertTrue("mediaCenterUpdateCurrentSourceType" in car.routedMethods)
        assertEquals(listOf(true), car.foregroundCalls)
        assertTrue(source.select(38, 0))
        assertTrue(source.select(6, 0))
        assertFalse(source.select(99, 0))
        assertEquals(listOf(1, 1), sent)
        source.close()
        idle()
        assertEquals(1, car.unregistered)
        assertEquals(listOf(true, false), car.foregroundCalls)
        assertEquals(0, car.removedListeners)
    }

    @Test fun lateDirectConnectionDoesNotReplaceARecoveredCoreRegistration() {
        val car = FakeCar(initFailures = 0, directPresent = true, delayDirectConnection = true)
        val source = ZeekrMediaSource(car.context, { true }, Handler(Looper.getMainLooper()))
        source.start()
        // Direct bind returned null -> falls back to CoreService, then a late direct callback arrives.
        car.directConnection!!.onNullBinding(ZeekrMediaSource.DIRECT_COMPONENT)
        idle()
        source.update(CarPlayNowPlaying(title = "Recovered", playing = true), null)
        idle()
        assertEquals(1, car.registrations)
        car.directConnection!!.onServiceConnected(ZeekrMediaSource.DIRECT_COMPONENT, car.direct)
        idle()
        assertEquals(1, car.registrations)
        assertEquals(0, car.removedListeners)
        assertEquals("Recovered", car.title)
        source.close()
        idle()
        assertEquals(1, car.unregistered)
    }

    @Test fun directSourceSurvivesUnrelatedCoreDisconnectAndKeepsPublishing() {
        val car = FakeCar(initFailures = Int.MAX_VALUE, initFailureReason = 305, directPresent = true)
        val source = ZeekrMediaSource(car.context, { true }, Handler(Looper.getMainLooper()))
        source.start()
        idle()
        car.coreConnection?.onServiceDisconnected(ZeekrMediaSource.COMPONENT)
        idle()
        source.update(CarPlayNowPlaying(title = "Still playing", playing = true), null)
        idle()
        assertEquals("Still playing", car.title)
        assertEquals(car.context.packageName, car.currentPackage)
        assertEquals(1, car.registrations)
        source.close()
        idle()
    }

    @Test fun missingCoreCanUseDirectServiceButPermissionRejectionDoesNotClaimSource() {
        val car = FakeCar(present = false, directPresent = true, status = 403)
        val source = ZeekrMediaSource(car.context, { false }, Handler(Looper.getMainLooper()))
        source.start()
        source.update(CarPlayNowPlaying(playing = true), null)
        idle()
        assertEquals(1, car.binds)
        assertEquals(0, car.initCalls)
        assertEquals(0, car.registrations)
        assertEquals(0, car.claims)
        source.close()
        idle()
    }

    @Test fun deniedPlayRequestDoesNotPublishAFalseSourceSwitch() {
        val car = FakeCar(playAccepted = false)
        val source = ZeekrMediaSource(car.context, { false }, Handler(Looper.getMainLooper()))
        source.start()
        source.update(CarPlayNowPlaying(playing = true), null)
        idle()
        assertEquals(1, car.claims)
        assertEquals("previous.player", car.currentPackage)
        source.close()
        idle()
    }

    @Test fun incompatibleDirectInterfaceDoesNotReceiveMediaTransactions() {
        val car = FakeCar(initFailures = Int.MAX_VALUE, initFailureReason = 305,
            directPresent = true, directDescriptor = "unsupported.firmware")
        val source = ZeekrMediaSource(car.context, { false }, Handler(Looper.getMainLooper()))
        source.start()
        source.update(CarPlayNowPlaying(playing = true), null)
        idle()
        assertEquals(0, car.registrations)
        assertEquals("previous.player", car.currentPackage)
        source.close()
        idle()
    }

    @Test fun persistentStartupFailureStopsRetryingAfterThreeAttempts() {
        val car = FakeCar(initFailures = Int.MAX_VALUE)
        val source = ZeekrMediaSource(car.context, { fail("no command before registration"); false }, Handler(Looper.getMainLooper()))
        source.start()
        idle()
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(20))
        assertEquals(3, car.initCalls)
        assertEquals("previous.player", car.currentPackage)
        assertEquals(0, car.registrations)
        source.close()
        idle()
    }

    @Test fun explicitUnavailableServiceIsReportedWithoutAStartupRetryLoop() {
        val car = FakeCar(initFailures = Int.MAX_VALUE, initFailureReason = 305)
        val source = ZeekrMediaSource(car.context, { false }, Handler(Looper.getMainLooper()))
        source.start()
        idle()
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(20))
        assertEquals(1, car.initCalls)
        assertTrue(WheelKeyLog.report(false).any { it.contains("media service disconnected reason=305") })
        source.close()
        idle()
    }

    @Test fun temporaryMediaServiceInitFailureRecoversCurrentSourceAndControls() {
        val car = FakeCar(initFailures = 1)
        var controls = 0
        val source = ZeekrMediaSource(car.context, { controls++; true }, Handler(Looper.getMainLooper()))
        source.start()
        source.update(CarPlayNowPlaying(title = "Phone song", playing = true), null)
        idle()
        assertEquals("previous.player", car.currentPackage)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(3))
        assertEquals(car.context.packageName, car.currentPackage)
        assertEquals(1, ZeekrMediaProtocol.call(car.client!!, ZeekrMediaProtocol.CLIENT, 3) { it.readInt() })
        assertEquals(1, controls)
        source.close()
        idle()
    }

    @Test fun positionAdvancesBetweenPhoneReportsAndStopsWhilePaused() {
        val car = FakeCar()
        val source = ZeekrMediaSource(car.context, { true }, Handler(Looper.getMainLooper()))
        source.start()
        source.update(CarPlayNowPlaying(title = "Song", elapsedMillis = 1000, durationMillis = 5000, playing = true), null)
        idle()
        val metadata = car.metadataUpdates
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2))
        assertEquals(3000L, car.position)
        assertEquals(metadata, car.metadataUpdates)
        source.update(CarPlayNowPlaying(title = "Song", elapsedMillis = 3000, durationMillis = 5000, playing = false), null)
        idle()
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2))
        assertEquals(3000L, car.position)
        source.close()
        idle()
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun artworkUsesRestrictedProviderFilesAndIsRemovedOnDisconnect() {
        val car = FakeCar()
        val authority = "${car.context.packageName}.zeekr-artwork"
        val info = car.context.packageManager.resolveContentProvider(authority, PackageManager.GET_META_DATA)!!
        ShadowContentResolver.registerProviderInternal(authority, ZeekrArtworkProvider().apply { attachInfo(car.context, info) })
        val source = ZeekrMediaSource(car.context, { true }, Handler(Looper.getMainLooper()))
        source.start()
        source.update(CarPlayNowPlaying(title = "Cover"), Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888))
        idle()
        assertNotNull(WheelKeyLog.report(false).joinToString("\n"), car.artwork)
        val uri = car.artwork!!
        assertEquals("content", uri.scheme)
        assertEquals("${car.context.packageName}.zeekr-artwork", uri.authority)
        val stream = car.context.contentResolver.openInputStream(uri)!!
        stream.use { assertEquals(255, it.read()); assertEquals(216, it.read()) } // JPEG signature
        source.close()
        idle()
        assertThrows(java.io.FileNotFoundException::class.java) { car.context.contentResolver.openInputStream(uri) }
    }

    @Test fun publishesPhoneStateWithoutReclaimingFocusOnProgressOrSwitchAway() {
        val car = FakeCar()
        val sent = mutableListOf<Int>()
        val source = ZeekrMediaSource(car.context, { sent += it; true }, Handler(Looper.getMainLooper()))
        source.start()
        idle()
        assertEquals(listOf(38, 6), car.sources.toList())
        assertEquals(0, car.claims)
        val song = CarPlayNowPlaying(title = "Phone song", artist = "Artist", elapsedMillis = 1200, playing = true)
        source.update(song, null)
        idle()
        assertEquals("Phone song", car.title)
        assertEquals(1, car.state)
        assertEquals(1200L, car.position)
        assertEquals(1, car.claims)
        val metadataUpdates = car.metadataUpdates
        source.update(song.copy(elapsedMillis = 2400), null)
        idle()
        assertEquals(metadataUpdates, car.metadataUpdates)
        assertEquals(2400L, car.position)
        car.focus("another.music")
        idle()
        assertEquals(listOf(2), sent)
        source.update(song.copy(elapsedMillis = 2600), null)
        idle()
        source.update(song.copy(playing = false), null)
        idle()
        source.update(song, null)
        idle()
        assertEquals(1, car.claims)
        assertTrue(source.select(38, 0))
        idle()
        assertEquals(listOf(2, 1), sent)
        assertEquals(2, car.claims)
        source.close()
        idle()
        assertEquals(1, car.unregistered)
        assertEquals(1, car.removedListeners)
        assertFalse(source.select(38, 0))
        assertEquals(0, ZeekrMediaProtocol.call(car.client!!, ZeekrMediaProtocol.CLIENT, 1) { it.readInt() })
    }

    @Test fun transientMetadataRejectionRetriesWithoutBlockingSteeringWheelCommands() {
        val car = FakeCar()
        car.rejectMetadataOnce = true
        val sent = mutableListOf<Int>()
        val source = ZeekrMediaSource(car.context, { sent += it; true }, Handler(Looper.getMainLooper()))
        try {
            source.start()
            source.update(CarPlayNowPlaying(title = "Phone song", playing = true), null)
            idle()
            assertNull(car.title)
            for (key in listOf(2, 3, 4)) {
                assertEquals(1, ZeekrMediaProtocol.call(car.client!!, ZeekrMediaProtocol.CLIENT, key) { it.readInt() })
            }
            assertEquals(listOf(2, 4, 5), sent)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(400))
            assertEquals("Phone song", car.title)
            assertEquals(1, car.metadataUpdates)
        } finally { source.close(); idle() }
    }

    @Test fun mediaCenterRestartRegistersAgainAndOldCallbacksLoseAuthority() {
        val car = FakeCar()
        var sends = 0
        val source = ZeekrMediaSource(car.context, { sends++; true }, Handler(Looper.getMainLooper()))
        source.start()
        idle()
        val oldClient = car.client!!
        car.disconnected()
        idle()
        assertEquals(0, ZeekrMediaProtocol.call(oldClient, ZeekrMediaProtocol.CLIENT, 1) { it.readInt() })
        car.connected()
        idle()
        assertEquals(2, car.registrations)
        assertEquals(0, ZeekrMediaProtocol.call(oldClient, ZeekrMediaProtocol.CLIENT, 1) { it.readInt() })
        assertEquals(1, ZeekrMediaProtocol.call(car.client!!, ZeekrMediaProtocol.CLIENT, 1) { it.readInt() })
        assertEquals(1, sends)
        source.close()
        idle()
    }

    @Test fun disconnectBeforeRegistrationCompletesDiscardsTheLateToken() {
        val car = FakeCar(delayed = true)
        val source = ZeekrMediaSource(car.context, { fail("stale command"); false }, Handler(Looper.getMainLooper()))
        source.start()
        idle()
        source.deactivate()
        source.close()
        idle()
        car.deliver()
        idle()
        assertEquals(1, car.unregistered)
        assertEquals(0, car.claims)
    }

    @Test fun missingServiceAndRejectedRegistrationLeaveOrdinaryPlaybackAlone() {
        val absent = FakeCar(present = false)
        val source = ZeekrMediaSource(absent.context, { fail("no control"); false }, Handler(Looper.getMainLooper()))
        source.start()
        source.update(CarPlayNowPlaying(playing = true), null)
        idle()
        assertEquals(0, absent.binds)
        source.close()
        val rejected = FakeCar(status = 403)
        val denied = ZeekrMediaSource(rejected.context, { fail("no control"); false }, Handler(Looper.getMainLooper()))
        denied.start()
        denied.update(CarPlayNowPlaying(playing = true), null)
        idle()
        assertEquals(0, rejected.claims)
        assertEquals(0, rejected.metadataUpdates)
        denied.close()
        idle()
    }

    private fun idle() { shadowOf(Looper.getMainLooper()).idle() }

    /** Simulates the observed wire contract, including asynchronous registration callbacks. */
    private class FakeCar(val delayed: Boolean = false, present: Boolean = true, val status: Int = 200,
        val initFailures: Int = 0, val initFailureReason: Int = 312,
        val directPresent: Boolean = false, val directDescriptor: String = ZeekrMediaProtocol.SUPPORT,
        val playAccepted: Boolean = true, val delayDirectConnection: Boolean = false) {
        var coreConnection: ServiceConnection? = null
        var directConnection: ServiceConnection? = null
        var initCalls = 0
        var currentPackage = "previous.player"
        val identity = Binder()
        var client: IBinder? = null
        var listener: IBinder? = null
        var tokenReceiver: IBinder? = null
        var mediaReceiver: IBinder? = null
        var registrations = 0
        var binds = 0
        var removedListeners = 0
        var claims = 0
        var unregistered = 0
        var metadataUpdates = 0
        var rejectMetadataOnce = false
        var title: String? = null
        var state = -1
        var position = -1L
        val routedProgress = mutableListOf<ByteArray>()
        val routedMethods = mutableListOf<String>()
        val foregroundCalls = mutableListOf<Boolean>()
        val lyricCalls = mutableListOf<String>()
        var omitDetailsResult = false
        var rejectLineOnce = false
        var rejectProgressOnce = false
        var sources = intArrayOf()
        var partCallback: IBinder? = null
        var startupUpdates = 0
        var startupDeletes = 0
        val part = ZeekrCallbackBinder(ZeekrMediaProtocol.MEDIA_PART) { code, data, reply ->
            assertSame(identity, data.readStrongBinder())
            when (code) {
                3 -> { assertEquals(1, data.readInt()); android.app.PendingIntent.readPendingIntentOrNullFromParcel(data); assertEquals(0, data.readInt()); startupUpdates++ }
                5 -> startupDeletes++
                else -> fail("unexpected media part code $code")
            }
            reply!!.writeNoException(); reply.writeInt(1)
            true
        }
        var artwork: Uri? = null
        val media = ZeekrCallbackBinder(ZeekrMediaProtocol.MEDIA) { code, data, reply ->
            assertSame(identity, data.readStrongBinder())
            when (code) {
                5 -> unregistered++
                6 -> claims++
                7 -> {
                    val info = data.readStrongBinder()!!
                    if (rejectMetadataOnce) {
                        rejectMetadataOnce = false
                        reply!!.writeNoException()
                        reply.writeInt(0)
                        return@ZeekrCallbackBinder true
                    }
                    title = ZeekrMediaProtocol.call(info, ZeekrMediaProtocol.INFO, 2) { it.readString() }
                    state = ZeekrMediaProtocol.call(info, ZeekrMediaProtocol.INFO, 11) { it.readInt() }
                    artwork = ZeekrMediaProtocol.call(info, ZeekrMediaProtocol.INFO, 16) {
                        if (it.readInt() == 0) null else Uri.CREATOR.createFromParcel(it)
                    }
                    metadataUpdates++
                    val line = ZeekrMediaProtocol.call(info, ZeekrMediaProtocol.INFO, 14) { it.readString() }
                    lyricCalls += "details:$line"
                }
                8, 32 -> sources = data.createIntArray()!!
                9 -> { assertEquals(38, data.readInt()); currentPackage = context.packageName }
                11 -> position = data.readLong()
                15 -> {
                    if (rejectLineOnce) {
                        rejectLineOnce = false
                        reply!!.writeException(IllegalStateException("line rejected"))
                        return@ZeekrCallbackBinder true
                    }
                    lyricCalls += "line:${data.readString()}"
                }
                44 -> {
                    reply!!.writeNoException(); reply.writeString(currentPackage)
                    return@ZeekrCallbackBinder true
                }
                else -> fail("unexpected media code $code")
            }
            reply!!.writeNoException()
            if (code == 5 || code == 6 || code == 32 || (code == 7 && !omitDetailsResult)) {
                reply.writeInt(if (code == 6 && !playAccepted) 0 else 1)
            }
            true
        }
        val core = ZeekrCallbackBinder(ZeekrMediaProtocol.CORE) { code, data, reply ->
            when (code) {
                1 -> {
                    assertArrayEquals(arrayOf("mediacenter"), data.createStringArray())
                    initCalls++
                    if (initCalls <= initFailures) disconnected(initFailureReason) else connected()
                }
                2 -> listener = data.readStrongBinder()
                3 -> { assertSame(listener, data.readStrongBinder()); removedListeners++ }
                6 -> {
                    route(data, reply!!)
                    return@ZeekrCallbackBinder true
                }
                else -> fail("unexpected core code $code")
            }
            reply!!.writeNoException()
            true
        }
        val direct = ZeekrCallbackBinder(directDescriptor) { code, data, reply ->
            assertEquals(3, code)
            route(data, reply!!)
            true
        }
        private fun route(data: Parcel, reply: Parcel) {
            assertEquals(1, data.readInt())
            assertEquals("mediacenter", data.readString())
            assertEquals("ZeekrMediaCenterAPI", data.readString())
            val method = data.readString()!!
            val parameter = data.createByteArray()
            assertNull(data.createByteArray())
            val callback = data.readStrongBinder()!!
            if (status == 200) {
                routedMethods += method
                when (method) {
                    "mediaCenterRegisterMusicNew" -> {
                        assertEquals(context.packageName, ZeekrMediaProtocol.readStringMessage(parameter))
                        registrations++
                        client = ZeekrMediaProtocol.call(callback, ZeekrMediaProtocol.REGISTER_CALLBACK, 2) { it.readStrongBinder() }
                        tokenReceiver = ZeekrMediaProtocol.call(callback, ZeekrMediaProtocol.REGISTER_CALLBACK, 1) { it.readStrongBinder() }
                    }
                    "mediaCenterUpdateMediaContentNew" -> {
                        mediaReceiver = callback
                        if (!delayed) deliver()
                    }
                    "mediaCenterRegisterExtMediaClient" -> Unit
                    "mediaCenterUpdateSourceTypeList" -> {
                        assertSame(identity, callback)
                        assertArrayEquals(byteArrayOf(8, 6), parameter)
                    }
                    "mediaCenterMediaPartRegister" -> {
                        assertSame(identity, callback)
                        assertEquals(
                            """{"mediaContentTypeList":[6],"packageName":"${context.packageName}","sourceType":6}""",
                            ZeekrMediaProtocol.readStringMessage(parameter),
                        )
                    }
                    "mediaCenterRequestPlay" -> {
                        assertSame(identity, callback)
                        assertNull(parameter)
                    }
                    "mediaCenterUpdateCurrentSourceType" -> {
                        assertSame(identity, callback)
                        assertArrayEquals(byteArrayOf(8, 6), parameter)
                    }
                    "mediaCenterSetIsForeground" -> {
                        assertSame(identity, callback)
                        val fgTrue = ZeekrMediaProtocol.setIsForegroundMessage(context.packageName, true)
                        val fgFalse = ZeekrMediaProtocol.setIsForegroundMessage(context.packageName, false)
                        when {
                            parameter.contentEquals(fgTrue) -> foregroundCalls += true
                            parameter.contentEquals(fgFalse) -> foregroundCalls += false
                            else -> fail("unexpected setIsForeground payload")
                        }
                    }
                    "mediaCenterUpdateMediaPart" -> {
                        assertArrayEquals(byteArrayOf(10, 0), parameter)
                        partCallback = callback
                        ZeekrMediaProtocol.command(callback, ZeekrMediaProtocol.PART_CALLBACK, 1) {
                            it.writeStrongBinder(part)
                        }
                    }
                    "mediaCenterUpdateCurrentProgress" -> {
                        assertSame(identity, callback)
                        if (rejectProgressOnce) {
                            rejectProgressOnce = false
                            reply.writeNoException(); reply.writeInt(1); reply.writeInt(503)
                            return
                        } else routedProgress += parameter!!
                    }
                    else -> fail("unexpected route $method")
                }
            }
            reply.writeNoException(); reply.writeInt(1); reply.writeInt(status)
        }
        val context: Context
        init {
            val base = RuntimeEnvironment.getApplication() as Context
            val manager = mock(PackageManager::class.java)
            `when`(manager.resolveService(any(Intent::class.java), eq(0))).thenAnswer {
                val intent = it.getArgument<Intent>(0)
                val pkg = intent.component?.packageName ?: intent.`package`
                val available = if (pkg == "com.zeekr.mediacenter") directPresent else present
                if (available) ResolveInfo() else null
            }
            `when`(manager.resolveContentProvider(anyString(), anyInt())).thenAnswer {
                base.packageManager.resolveContentProvider(it.getArgument<String>(0), it.getArgument<Int>(1))
            }
            `when`(manager.getPackagesForUid(anyInt())).thenReturn(arrayOf(base.packageName))
            `when`(manager.getXml(anyString(), anyInt(), nullable(ApplicationInfo::class.java))).thenAnswer {
                base.packageManager.getXml(it.getArgument<String>(0), it.getArgument<Int>(1), it.getArgument<ApplicationInfo?>(2))
            }
            context = object : ContextWrapper(base) {
                override fun getPackageManager(): PackageManager = manager
                override fun bindService(intent: Intent, connection: ServiceConnection, flags: Int): Boolean {
                    binds++
                    val pkg = intent.component?.packageName ?: intent.`package`
                    val comp = intent.component ?: if (pkg == "com.zeekr.mediacenter") ZeekrMediaSource.DIRECT_COMPONENT else ZeekrMediaSource.COMPONENT
                    if (pkg == "com.zeekr.coreservice") coreConnection = connection
                    if (pkg == "com.zeekr.mediacenter") {
                        directConnection = connection
                        if (!delayDirectConnection) connection.onServiceConnected(comp, direct)
                    } else connection.onServiceConnected(comp, core)
                    return true
                }
                override fun unbindService(connection: ServiceConnection) = Unit
            }
        }
        fun connected() = ZeekrMediaProtocol.command(listener!!, ZeekrMediaProtocol.SERVICE_CALLBACK, 1) { it.writeString("mediacenter") }
        fun disconnected(reason: Int = 303) = ZeekrMediaProtocol.command(listener!!, ZeekrMediaProtocol.SERVICE_CALLBACK, 2) {
            it.writeString("mediacenter"); it.writeInt(reason)
        }
        fun deliver() {
            ZeekrMediaProtocol.command(tokenReceiver!!, ZeekrMediaProtocol.TOKEN_CALLBACK, 1) { it.writeStrongBinder(identity) }
            ZeekrMediaProtocol.command(mediaReceiver!!, ZeekrMediaProtocol.MEDIA_CALLBACK, 2) { it.writeStrongBinder(media) }
        }
        fun focus(name: String) = ZeekrMediaProtocol.command(client!!, ZeekrMediaProtocol.CLIENT, 25) { it.writeString(name) }
    }
}
