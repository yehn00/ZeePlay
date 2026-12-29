/*
 * ZeePlay — Zeekr head-unit capability probe. GPLv3 (see LICENSE).
 *
 * The previous edition matched a single product code (geely_fx11 / cs11_a4),
 * which breaks the moment the same firmware ships on a different board. The
 * Zeekr SA8295 units publish the same tethering surface as the older Geely
 * boards, so what actually decides whether a feature works is what the running
 * system grants this process — not the model string.
 *
 * Every check here is a cheap read. Nothing is cached across the process, and
 * nothing is probed on the main thread.
 */
package com.shilapi.xcertplay.network

import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import android.os.Process
import java.io.File
import java.security.MessageDigest

object HeadUnitProfile {

    /** Permissions that indicate this process may drive the factory tethering stack. */
    private val privilegedTetheringPermissions = listOf(
        "android.permission.TETHER_PRIVILEGED",
        "android.permission.CONNECTIVITY_INTERNAL",
    )

    /** Vendor packages that publish the Zeekr media-centre binder. */
    private val mediaCentrePackages = listOf(
        "com.zeekr.mediacenter",
        "com.zeekr.sdk.mediacenter",
    )

    /**
     * True when this process runs as the system uid or was granted a privileged
     * tethering permission. This is the same gate the head unit itself applies
     * before letting a caller touch the factory hotspot.
     */
    fun canManageFactoryTethering(context: Context): Boolean {
        val privileged = privilegedTetheringPermissions.any { permission ->
            context.packageManager.checkPermission(permission, context.packageName) ==
                PackageManager.PERMISSION_GRANTED
        }
        return privileged || Process.myUid() == Process.SYSTEM_UID
    }

    /**
     * True when the app carries the same signing certificate as the platform
     * package. FLAG_SYSTEM only says "preinstalled", which a third-party build
     * never gets even with a platform key, so compare certificates instead.
     */
    fun isPlatformSigned(context: Context): Boolean = runCatching {
        val self = signerDigests(context, context.packageName)
        val platform = signerDigests(context, PLATFORM_PACKAGE)
        platform.isNotEmpty() && platform == self
    }.getOrDefault(false)

    /**
     * Signer digests of one package. GET_SIGNATURES covers API 24-27 and
     * GET_SIGNING_CERTIFICATES covers 28+; the branch keeps both reachable on
     * the minSdk 24 floor.
     */
    @Suppress("DEPRECATION")
    private fun signerDigests(context: Context, packageName: String): Set<String> = runCatching {
        val signatures: Array<Signature> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val info = context.packageManager.getPackageInfo(
                packageName,
                PackageManager.GET_SIGNING_CERTIFICATES,
            )
            val signing = info.signingInfo
            when {
                signing == null -> emptyArray()
                signing.hasMultipleSigners() -> signing.apkContentsSigners
                else -> signing.signingCertificateHistory
            }
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNATURES).signatures
                ?: emptyArray()
        }
        signatures.map { signature ->
            MessageDigest.getInstance("SHA-256").digest(signature.toByteArray())
                .joinToString("") { "%02x".format(it) }
        }.toSet()
    }.getOrDefault(emptySet())

    private const val PLATFORM_PACKAGE = "android"

    /** Identity strings for diagnostics. Never used to gate behaviour on its own. */
    fun identityLine(): String = runCatching {
        "product=${Build.PRODUCT} device=${Build.DEVICE} model=${Build.MODEL} " +
            "board=${Build.BOARD} hardware=${Build.HARDWARE} " +
            "manufacturer=${Build.MANUFACTURER} brand=${Build.BRAND} " +
            "sdk=${Build.VERSION.SDK_INT} release=${Build.VERSION.RELEASE}"
    }.getOrDefault("unavailable")

    /** Whether the vendor media-centre package is installed and visible. */
    fun hasZeekrMediaCentre(context: Context): Boolean = runCatching {
        val packageManager = context.packageManager
        mediaCentrePackages.any { packageName ->
            runCatching {
                packageManager.getPackageInfo(packageName, 0)
            }.isSuccess
        }
    }.getOrDefault(false)

    /** Whether the vendor HAB camera library the HUD channel forwards to is present. */
    fun hasHabCameraBridge(): Boolean = runCatching {
        File("/system/lib64/libHabCamera.so").exists() ||
            File("/vendor/lib64/libHabCamera.so").exists()
    }.getOrDefault(false)

    /**
     * The Zeekr SA8295 board. Matched on board/hardware strings only, never on a
     * product code, and only as a diagnostic hint — every capability above is
     * still decided by what the system grants.
     */
    fun isSa8295(): Boolean {
        val probe = (Build.BOARD + " " + Build.HARDWARE + " " + Build.DEVICE).lowercase()
        return probe.contains("8295") || probe.contains("8gen1") || probe.contains("6185")
    }

    /** One line summarising what this unit will actually let the app do. */
    fun capabilityLine(context: Context): String =
        "tethering=${canManageFactoryTethering(context)} " +
            "platformSigned=${isPlatformSigned(context)} " +
            "mediaCentre=${hasZeekrMediaCentre(context)} " +
            "habBridge=${hasHabCameraBridge()} " +
            "sa8295=${isSa8295()}"
}
