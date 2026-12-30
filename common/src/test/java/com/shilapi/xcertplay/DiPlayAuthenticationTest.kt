package com.shilapi.xcertplay

import android.content.Context
import android.content.ContextWrapper
import android.content.res.AssetManager
import android.os.Looper
import com.shilapi.xcertplay.airplay.*
import com.shilapi.xcertplay.mfi.LocalMfiAuthenticationClient
import com.shilapi.xcertplay.orchestration.*
import com.shilapi.xcertplay.transport.Iap2IdentificationConfig
import com.shilapi.xcertplay.transport.UsbDeviceId
import java.io.ByteArrayInputStream
import java.io.File
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Date
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import org.bouncycastle.asn1.ASN1Encodable
import org.bouncycastle.asn1.ASN1Integer
import org.bouncycastle.asn1.DERBitString
import org.bouncycastle.asn1.DERSequence
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.AlgorithmIdentifier
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import org.bouncycastle.asn1.x509.Time
import org.bouncycastle.asn1.x509.V3TBSCertificateGenerator
import org.bouncycastle.asn1.x9.X9ObjectIdentifiers
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implements
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], shadows = [DiPlayAuthenticationTest.NavigationOutputs::class])
@LooperMode(LooperMode.Mode.PAUSED)
class DiPlayAuthenticationTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val directory get() = File(context.noBackupFilesDir, "offline-mfi")

    @Before fun setUp() {
        // The JVM test host has no vehicle SOME/IP gateway.
        shadowOf(context).declareActionUnbindable("com.ts.car.someip.SomeIpServerService")
        DiPlayBootstrap::class.java.getDeclaredField("ready").apply { isAccessible = true }
            .setBoolean(null, false)
    }

    @Test fun freshInstallStillDefaultsToLocalAuthentication() {
        assertEquals(MfiTarget.LOCAL, AirPlayPersistence.loadMfiTarget(context))
        assertThrows(Exception::class.java) { DiPlayBootstrap.ensure(context, MfiTarget.LOCAL) }
    }

    @Test fun savedUsbChoiceSurvivesBootstrapWithoutLocalAssets() {
        AirPlayPersistence.saveMfiTarget(context, MfiTarget.USB_CH341)
        DiPlayBootstrap.ensure(context, AirPlayPersistence.loadMfiTarget(context))
        assertEquals(MfiTarget.USB_CH341, AirPlayPersistence.loadMfiTarget(context))
        assertFalse(directory.exists())
        assertFalse(File(context.noBackupFilesDir, "offline-mfi-staging").exists())
    }

    @Test fun usbBootstrapDoesNotReadAnExistingBrokenLocalIdentity() {
        assertTrue(directory.mkdirs())
        File(directory, "identity.pk8").writeText("invalid local identity")
        DiPlayBootstrap.ensure(context, MfiTarget.USB_CH341)
        assertEquals("invalid local identity", File(directory, "identity.pk8").readText())
        assertFalse(File(directory, "certificate.p7b").exists())
        assertThrows(Exception::class.java) { DiPlayBootstrap.ensure(context, MfiTarget.LOCAL) }
    }

    @Test fun switchingFromUsbToLocalStillRequiresLocalIdentity() {
        DiPlayBootstrap.ensure(context, MfiTarget.USB_CH341)
        assertThrows(Exception::class.java) { DiPlayBootstrap.ensure(context, MfiTarget.LOCAL) }
    }

    @Test fun usbControllerWaitsForHardwareWithoutLocalAssets() {
        val statuses = startAuthentication(MfiTarget.USB_CH341)
        assertTrue(statuses.contains(CarPlayStatus.WaitingForMfi))
        assertFalse(statuses.any { it is CarPlayStatus.Failed })
        assertFalse(directory.exists())
    }

    @Test fun existingLocalDirectoryCannotOverrideUsbControllerSelection() {
        assertTrue(directory.mkdirs())
        File(directory, "identity.pk8").writeText("invalid local identity")
        val statuses = startAuthentication(MfiTarget.USB_CH341)
        assertTrue(statuses.contains(CarPlayStatus.WaitingForMfi))
        assertFalse(statuses.any { it is CarPlayStatus.Failed })
    }

    @Test fun missingLocalIdentityFailsWithoutFallingBackToUsb() {
        val statuses = startAuthentication(MfiTarget.LOCAL)
        assertTrue(statuses.any { it is CarPlayStatus.Failed })
        assertFalse(statuses.contains(CarPlayStatus.WaitingForMfi))
    }

    @Test fun ensureInstallsOnFreshDirectoryAndRecoversFromCorruptData() {
        val (keyBytes, certBytes) = syntheticP256Identity()
        val assets = mock(AssetManager::class.java)
        `when`(assets.open("offline-mfi/identity.pk8")).thenAnswer { ByteArrayInputStream(keyBytes) }
        `when`(assets.open("offline-mfi/certificate.p7b")).thenAnswer { ByteArrayInputStream(certBytes) }
        val customNoBackup = File(context.cacheDir, "bootstrap-test-${System.nanoTime()}").apply { deleteRecursively() }
        val wrapped = object : ContextWrapper(context) {
            override fun getAssets(): AssetManager = assets
            override fun getNoBackupFilesDir(): File = customNoBackup
        }
        val target = File(customNoBackup, LocalMfiAuthenticationClient.DIRECTORY)
        try {
            // Fresh install when noBackupFilesDir does not exist yet.
            DiPlayBootstrap.ensure(wrapped, MfiTarget.LOCAL)
            assertArrayEquals(keyBytes, File(target, "identity.pk8").readBytes())
            assertArrayEquals(certBytes, File(target, "certificate.p7b").readBytes())
            LocalMfiAuthenticationClient.load(target)

            // Reset ready flag and corrupt target; ensure() must replace and recover cleanly.
            DiPlayBootstrap::class.java.getDeclaredField("ready").apply { isAccessible = true }
                .setBoolean(null, false)
            File(target, "identity.pk8").writeText("corrupt-key")
            File(target, "certificate.p7b").writeText("corrupt-cert")

            DiPlayBootstrap.ensure(wrapped, MfiTarget.LOCAL)
            assertArrayEquals(keyBytes, File(target, "identity.pk8").readBytes())
            assertArrayEquals(certBytes, File(target, "certificate.p7b").readBytes())
            LocalMfiAuthenticationClient.load(target)
        } finally {
            customNoBackup.deleteRecursively()
        }
    }

    private fun syntheticP256Identity(): Pair<ByteArray, ByteArray> {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"))
        val pair = generator.generateKeyPair()
        val algorithm = AlgorithmIdentifier(X9ObjectIdentifiers.ecdsa_with_SHA256)
        val name = X500Name("CN=DiPlay synthetic test only")
        val tbs = V3TBSCertificateGenerator().apply {
            setSerialNumber(ASN1Integer(BigInteger.ONE))
            setSignature(algorithm)
            setIssuer(name)
            setSubject(name)
            setStartDate(Time(Date(0)))
            setEndDate(Time(Date(4102444800000L)))
            setSubjectPublicKeyInfo(SubjectPublicKeyInfo.getInstance(pair.public.encoded))
        }.generateTBSCertificate()
        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(pair.private)
        signer.update(tbs.encoded)
        val certificate = DERSequence(arrayOf<ASN1Encodable>(
            tbs, algorithm, DERBitString(signer.sign()),
        )).encoded
        return pair.private.encoded to certificate
    }

    // Authentication tests do not have a real SOME/IP service. Avoid starting a periodic OEM
    // output worker that can bind again after Robolectric replaces the application context.
    @Implements(com.shilapi.xcertplay.hud.BydNavigationOutputs::class, isInAndroidSdk = false)
    class NavigationOutputs {
        @Implementation fun start(context: Context) = Unit
    }

    private fun startAuthentication(target: MfiTarget): List<CarPlayStatus> {
        val statuses = mutableListOf<CarPlayStatus>()
        val controller = CarPlayController(context,
            CarPlayRuntimeConfig(mfiTarget = target,
                ch341Devices = if (target == MfiTarget.USB_CH341) listOf(UsbDeviceId(0x1a86, 0x5512)) else emptyList(),
                identification = Iap2IdentificationConfig("test", "test", "test", "test", "1", "1", 3)),
            AirPlayConfig("test", "02:00:00:00:00:02", "02:00:00:00:00:01", "1", AirPlayDisplayConfig(1920, 990)),
            AirPlayIdentity.generate(), PairingStore(), object : AirPlaySessionListener {}, object : AirPlayMediaHandler {},
            { statuses.add(it) },
        )
        try {
            controller.javaClass.getDeclaredMethod("startMfi").apply { isAccessible = true }.invoke(controller)
            val executor = controller.javaClass.getDeclaredField("executor").apply { isAccessible = true }
                .get(controller) as ExecutorService
            executor.submit {}.get(5, TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()
            return statuses.toList()
        } finally {
            controller.close()
            assertTrue(controller.awaitClosed(2_000))
        }
    }
}
