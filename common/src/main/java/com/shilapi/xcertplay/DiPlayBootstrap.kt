package com.shilapi.xcertplay

import android.content.Context
import android.util.Log
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.mfi.LocalMfiAuthenticationClient
import com.shilapi.xcertplay.orchestration.MfiTarget
import java.io.File
import java.security.MessageDigest

/** Installs the private beta's experimental identity. It has no remote fallback. */
internal object DiPlayBootstrap {
    private const val TAG = "DiPlaySetup"
    private val FILES = listOf("identity.pk8", "certificate.p7b")
    @Volatile private var ready = false

    @Synchronized fun ensure(context: Context, mfiTarget: MfiTarget) {
        if (mfiTarget != MfiTarget.LOCAL) return
        if (ready) return
        val target = File(context.noBackupFilesDir, LocalMfiAuthenticationClient.DIRECTORY)
        val bundled = bundledIdentity(context)
        val existingUsable = runCatching { LocalMfiAuthenticationClient.load(target) }.isSuccess
        // A stale directory left by an older or partially written build may parse while
        // carrying a different identity; compare with this APK's assets and rebuild.
        val existingMatches = bundled == null || FILES.all { name ->
            val file = File(target, name)
            file.isFile && runCatching { file.readBytes().contentEquals(bundled.getValue(name)) }.getOrDefault(false)
        }
        if (existingUsable && existingMatches) {
            LocalMfiAuthenticationClient.load(target)
            AirPlayPersistence.saveDebugLogsEnabled(context, false)
            ready = true
            return
        }
        if (bundled == null) {
            throw IllegalStateException("Bundled local authentication assets are missing")
        }
        if (target.exists()) {
            Log.w(TAG, "Replacing local authentication directory (usable=$existingUsable matches=$existingMatches)")
        }
        install(context, target, bundled)
        LocalMfiAuthenticationClient.load(target)
        AirPlayPersistence.saveDebugLogsEnabled(context, false)
        ready = true
    }

    private fun install(context: Context, target: File, bundled: Map<String, ByteArray>) {
        context.noBackupFilesDir.mkdirs()
        val staging = File(context.noBackupFilesDir, "offline-mfi-staging")
        staging.deleteRecursively()
        val staged = runCatching {
            check(staging.mkdirs()) { "Could not prepare local authentication" }
            runCatching {
                staging.setReadable(false, false); staging.setReadable(true, true)
                staging.setExecutable(false, false); staging.setExecutable(true, true)
            }
            for (name in FILES) {
                val file = File(staging, name)
                file.writeBytes(bundled.getValue(name))
                runCatching {
                    file.setReadable(false, false); file.setReadable(true, true)
                    file.setWritable(false, false); file.setWritable(true, true)
                }
            }
            LocalMfiAuthenticationClient.load(staging)
            if (target.exists() && !target.deleteRecursively()) {
                Log.w(TAG, "Could not replace local authentication directory before rename")
            }
            staging.renameTo(target)
        }.getOrElse { error ->
            Log.w(TAG, "Staging local authentication failed; falling back to direct write", error)
            false
        }
        try {
            if (!staged) {
                check(target.isDirectory || target.mkdirs()) { "Could not install local authentication" }
                runCatching {
                    target.setReadable(false, false); target.setReadable(true, true)
                    target.setExecutable(false, false); target.setExecutable(true, true)
                }
                for (name in FILES) {
                    val file = File(target, name)
                    file.writeBytes(bundled.getValue(name))
                    runCatching {
                        file.setReadable(false, false); file.setReadable(true, true)
                        file.setWritable(false, false); file.setWritable(true, true)
                    }
                }
                LocalMfiAuthenticationClient.load(target)
            }
        } finally {
            if (staging.exists()) staging.deleteRecursively()
        }
    }

    private fun bundledIdentity(context: Context): Map<String, ByteArray>? = runCatching {
        FILES.associateWith { name ->
            context.assets.open("offline-mfi/$name").use { it.readBytes() }
        }.also { files ->
            check(files.values.all { it.isNotEmpty() }) { "Local identity asset is empty" }
        }
    }.getOrNull()

    fun deviceId(identity: AirPlayIdentity): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(identity.publicKey).take(6).toByteArray()
        bytes[0] = ((bytes[0].toInt() and 0xfc) or 0x02).toByte()
        return bytes.joinToString(":") { "%02X".format(it.toInt() and 0xff) }
    }
}

internal enum class DefaultConnectionMode(val key: String) {
    LAST_USED("last_used"), WIRELESS("wireless"), USB("usb");

    fun wireless(lastUsedWireless: Boolean): Boolean = when (this) {
        LAST_USED -> lastUsedWireless
        WIRELESS -> true
        USB -> false
    }

    companion object {
        fun fromKey(key: String?): DefaultConnectionMode = entries.firstOrNull { it.key == key } ?: LAST_USED
    }
}

internal object DiPlayPreferences {
    private fun prefs(context: Context) = context.getSharedPreferences("diplay", Context.MODE_PRIVATE)
    fun phoneAddress(context: Context): String? = prefs(context).getString("phone_address", null)
    fun phoneName(context: Context): String = prefs(context).getString("phone_name", null) ?: "Your iPhone"
    fun savePhone(context: Context, address: String, name: String) {
        prefs(context).edit().putString("phone_address", address).putString("phone_name", name).apply()
    }
    fun defaultConnectionMode(context: Context) =
        DefaultConnectionMode.fromKey(prefs(context).getString("default_connection_mode", null))
    fun saveDefaultConnectionMode(context: Context, mode: DefaultConnectionMode) {
        prefs(context).edit().putString("default_connection_mode", mode.key).apply()
    }
    fun autoConnectWireless(context: Context) =
        defaultConnectionMode(context).wireless(AirPlayPersistence.loadWirelessEnabled(context))
    fun autoConnect(context: Context) = prefs(context).getBoolean("auto_connect", false)
    fun saveAutoConnect(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean("auto_connect", value).apply()
    }
    fun connectOnPhoneBluetooth(context: Context) = prefs(context).getBoolean("connect_on_phone_bluetooth", false)
    fun saveConnectOnPhoneBluetooth(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean("connect_on_phone_bluetooth", value).apply()
    }
}
