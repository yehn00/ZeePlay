/*
 * ZeePlay — Zeekr media-centre bridge. GPLv3 (see LICENSE).
 *
 * The factory media centre owns the head unit's now-playing surface: the dock
 * widget, the steering-wheel media keys and the audio source arbitration. A
 * CarPlay session that never registers into it looks silent to the rest of the
 * car even while audio is playing.
 *
 * The vendor AIDL stubs are not published, so the protocol is reproduced from
 * the shipped 8295 build:
 *
 *   bind:  Intent("ecarx.xsf.ZEEKR_MEDIA_CENTER_SERVICE").setPackage("com.zeekr.mediacenter")
 *
 *   every call: Parcel transact code 3 on com.zeekr.sdk.base.internal.IZeekrSupportService
 *     writeInterfaceToken(token)
 *     writeInt(1)                     调用标志
 *     writeString("mediacenter")      模块
 *     writeString("ZeekrMediaCenterAPI")
 *     writeString(method)
 *     writeByteArray(payload)
 *     writeByteArray(null)            保留字段
 *     writeStrongBinder(callback)
 *
 * Registration must happen in this order or the media centre ignores the app:
 *   mediaCenterRegisterMusicNew      <packageName>
 *   mediaCenterUpdateSourceTypeList  <0x08 0x06>              (mediaContentTypeList, sourceType)
 *   mediaCenterMediaPartRegister     {"mediaContentTypeList":[6],"packageName":"...","sourceType":6}
 *   mediaCenterRegisterExtMediaClient <packageName>
 *
 * Payload framing: '\n' + LEB128 byte length + UTF-8 bytes.
 *
 * This class is deliberately fail-open: any failure is a log line and a false
 * return. It never throws into the CarPlay session.
 */
package com.shilapi.xcertplay.media

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Parcel
import android.util.Log
import java.io.ByteArrayOutputStream

class ZeekrMediaCentreBridge(
    private val context: Context,
    private val onDiagnostic: (String) -> Unit = {},
) {

    private companion object {
        const val TAG = "Zeekr-MediaCentre"
        const val ACTION = "ecarx.xsf.ZEEKR_MEDIA_CENTER_SERVICE"
        const val PACKAGE = "com.zeekr.mediacenter"
        const val TOKEN = "com.zeekr.sdk.base.internal.IZeekrSupportService"
        const val API = "ZeekrMediaCenterAPI"
        const val MODULE = "mediacenter"
        const val TRANSACT_CODE = 3
        const val MEDIA_CONTENT_TYPE_MUSIC = 6

        /** Token-settle window between the music registration and the source calls. */
        const val TOKEN_SETTLE_MILLIS = 200L

        const val CALLBACK_TOKEN = "com.zeekr.sdk.mediacenter.IMediaCenterCallback"

        /**
         * Transport callbacks. The vendor AIDL is not published, so these are the
         * codes the dock's media keys map onto in the shipped client; an unknown
         * code is answered empty and the source keeps publishing.
         */
        const val CMD_PLAY = 1
        const val CMD_PAUSE = 2
        const val CMD_NEXT = 3
        const val CMD_PREVIOUS = 4
    }

    @Volatile var available: Boolean = false
        private set

    /** True once the four registration calls have been answered without exception. */
    @Volatile var registered: Boolean = false
        private set

    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    /** Set by the service socket so a transport command reaches the iPhone. */
    @Volatile
    var source: ZeekrMediaSource? = null

    private var binder: IBinder? = null

    /** Binder socket the vendor media centre calls back on (transport commands). */
    private inner class SourceBinder : android.os.Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            // The callback interface is not published; every inbound payload is
            // read defensively and an unknown code is answered empty instead of
            // throwing, so a vendor protocol change cannot kill the process.
            return try {
                when (code) {
                    CMD_PLAY, CMD_PAUSE -> {
                        data.enforceInterface(CALLBACK_TOKEN)
                        val handled = source?.playPause() ?: false
                        reply?.writeNoException()
                        reply?.writeInt(if (handled) 0 else -1)
                        true
                    }
                    CMD_NEXT -> {
                        data.enforceInterface(CALLBACK_TOKEN)
                        reply?.writeNoException()
                        reply?.writeInt(if (source?.next() == true) 0 else -1)
                        true
                    }
                    CMD_PREVIOUS -> {
                        data.enforceInterface(CALLBACK_TOKEN)
                        reply?.writeNoException()
                        reply?.writeInt(if (source?.previous() == true) 0 else -1)
                        true
                    }
                    else -> super.onTransact(code, data, reply, flags)
                }
            } catch (error: Throwable) {
                Log.w(TAG, "callback code=$code failed: ${error.javaClass.simpleName}")
                runCatching {
                    reply?.writeException(error as? Exception ?: IllegalStateException(error))
                }
                true
            }
        }
    }

    private val sourceBinder by lazy { SourceBinder() }
    private var connection: ServiceConnection? = null
    private var bound = false
    private val deathRecipient = IBinder.DeathRecipient {
        available = false
        registered = false
        binder = null
        onDiagnostic("media centre binder died")
    }

    /** Binds to the vendor service. Returns false when the package is absent. */
    fun connect(): Boolean {
        if (bound) return available
        val resolvable = runCatching {
            context.packageManager.getPackageInfo(PACKAGE, 0)
        }.isSuccess
        if (!resolvable) {
            onDiagnostic("media centre: $PACKAGE is not installed")
            return false
        }
        val callback = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                if (service == null) {
                    onDiagnostic("media centre: null binder from ${name?.packageName}")
                    return
                }
                binder = service
                runCatching { service.linkToDeath(deathRecipient, 0) }
                available = service.isBinderAlive
                onDiagnostic("media centre connected: ${name?.packageName} alive=$available")
                if (available) register()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                available = false
                registered = false
                binder = null
                onDiagnostic("media centre disconnected: ${name?.packageName}")
            }

            override fun onBindingDied(name: ComponentName?) {
                available = false
                registered = false
                binder = null
                onDiagnostic("media centre binding died: ${name?.packageName}")
            }
        }
        connection = callback
        val intent = Intent(ACTION).setPackage(PACKAGE)
        bound = runCatching { context.bindService(intent, callback, Context.BIND_AUTO_CREATE) }
            .onFailure { Log.w(TAG, "bindService failed", it) }
            .getOrDefault(false)
        if (!bound) {
            onDiagnostic("media centre bind returned false")
            connection = null
        }
        return bound
    }

    /**
     * The registration sequence. Runs once per successful bind; a reconnect
     * replays it because the media centre forgets clients across a service
     * restart.
     */
    private fun register() {
        if (registered) return
        val service = binder ?: return
        val packageName = context.packageName

        // Step 1 — the music client registration. The vendor answers this one
        // with an async token on the callback chain, so the remaining calls wait
        // for the token window instead of racing it.
        val first = call(service, "mediaCenterRegisterMusicNew", framed(packageName))
        if (!first) {
            onDiagnostic("media centre mediaCenterRegisterMusicNew failed; retrying later")
            return
        }
        // 200 ms is the interval the shipped client waits between the token
        // handshake and the source-type calls. Waiting here is free; skipping it
        // races the media centre's own bookkeeping.
        handler.postDelayed({ completeRegistration(service, packageName) }, TOKEN_SETTLE_MILLIS)
    }

    /** Step 2 — source list, media part and the external client, then foreground. */
    private fun completeRegistration(service: IBinder, packageName: String) {
        if (registered || !available || binder !== service) return
        val steps = listOf(
            "mediaCenterUpdateSourceTypeList" to
                byteArrayOf(0x08, MEDIA_CONTENT_TYPE_MUSIC.toByte()),
            "mediaCenterMediaPartRegister" to framed(
                """{"mediaContentTypeList":[$MEDIA_CONTENT_TYPE_MUSIC],"packageName":"$packageName","sourceType":$MEDIA_CONTENT_TYPE_MUSIC}""",
            ),
            "mediaCenterRegisterExtMediaClient" to framed(packageName),
        )
        var ok = true
        for ((method, payload) in steps) {
            val delivered = call(service, method, payload)
            ok = ok && delivered
            if (!delivered) onDiagnostic("media centre $method failed")
        }
        registered = ok
        if (ok) {
            // The registration alone makes the app known; without the foreground
            // flag the media centre still treats it as a background source and the
            // dock shows nothing.
            setForeground(true)
        }
        onDiagnostic("media centre registration complete=$ok package=$packageName")
    }

    /**
     * Pushes the current playback state and, when a track is known, its metadata.
     *
     * The state call itself carries an empty payload — the vendor asks for the
     * detail over the callback chain it installed at registration. The metadata
     * calls below are enough for the dock to show a title; they are skipped while
     * no track is known so the dock keeps "CarPlay" instead of an empty card.
     */
    fun publishPlaybackState(track: ZeekrNowPlaying? = null) {
        val service = binder ?: return
        if (!available || !registered) return
        call(service, "mediaCenterUpdateMusicPlayBackState", ByteArray(0))
        if (track == null || track.isEmpty) return
        call(service, "mediaCenterUpdateCurrentSourceType", trackedPayload(track))
        // Progress is only meaningful with a duration; a live stream would
        // otherwise pin the bar at zero.
        if (track.durationMillis != null && track.durationMillis > 0L) {
            call(service, "mediaCenterUpdateCurrentProgress", progressPayload(track))
        }
    }

    /** Source-type payload: the fixed tag plus the play/pause byte. */
    private fun trackedPayload(track: ZeekrNowPlaying): ByteArray =
        byteArrayOf(
            0x0A,
            if (track.playing) 0x01 else 0x00,
        )

    /** Progress payload: the source tag, then position and duration as 32-bit. */
    private fun progressPayload(track: ZeekrNowPlaying): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write(0x0A)
        out.write(if (track.playing) 0x01 else 0x00)
        writeIntLeb(out, (track.positionMillis ?: 0L).coerceAtLeast(0L))
        writeIntLeb(out, track.durationMillis ?: 0L)
        return out.toByteArray()
    }

    private fun writeIntLeb(out: java.io.ByteArrayOutputStream, value: Long) {
        var remaining = value and 0x7FFFFFFFFFFFFFFFL
        while (remaining > 0x7FL) {
            out.write(((remaining and 0x7FL) or 0x80L).toInt())
            remaining = remaining ushr 7
        }
        out.write(remaining.toInt())
    }

    /** Declares CarPlay as the foreground media source. Payload is a fixed 2-byte tag. */
    fun setForeground(foreground: Boolean) {
        val service = binder ?: return
        if (!available) return
        call(service, "mediaCenterSetIsForeground", byteArrayOf(0x10, if (foreground) 0x01 else 0x00))
    }

    fun close() {
        handler.removeCallbacksAndMessages(null)
        val active = connection
        binder?.let { runCatching { it.unlinkToDeath(deathRecipient, 0) } }
        binder = null
        available = false
        registered = false
        if (active != null && bound) {
            runCatching { context.unbindService(active) }
                .onFailure { Log.w(TAG, "unbindService failed", it) }
        }
        connection = null
        bound = false
    }

    /**
     * One call on the vendor support service.
     *
     * Returns true when the remote answered without throwing. The vendor replies
     * with a composite status object whose success flag is not the first int, so
     * "no remote exception" is the only signal this layer can trust; the service
     * logs the rest.
     */
    private fun call(service: IBinder, method: String, data: ByteArray): Boolean {
        val out = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            out.writeInterfaceToken(TOKEN)
            out.writeInt(1)
            out.writeString(MODULE)
            out.writeString(API)
            out.writeString(method)
            out.writeByteArray(data)
            out.writeByteArray(null)
            // The vendor installs a per-call callback; hand it the source binder so
            // transport commands from the dock arrive somewhere that can act.
            out.writeStrongBinder(sourceBinder)
            service.transact(TRANSACT_CODE, out, reply, 0)
            reply.readException()
            if (reply.dataAvail() > 0 && reply.readInt() != 0) {
                Log.w(TAG, "$method reported a failure result")
                false
            } else {
                true
            }
        } catch (error: Throwable) {
            Log.w(TAG, "$method failed: ${error.javaClass.simpleName}: ${error.message}")
            false
        } finally {
            out.recycle()
            reply.recycle()
        }
    }

    /** '\n' + LEB128 length + UTF-8 payload, matching the vendor's framing. */
    internal fun framed(text: String): ByteArray {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val out = ByteArrayOutputStream()
        out.write('\n'.code)
        var length = bytes.size.toLong()
        while (length > 0x7fL) {
            out.write(((length and 0x7fL) or 0x80L).toInt())
            length = length ushr 7
        }
        out.write(length.toInt())
        out.write(bytes)
        return out.toByteArray()
    }
}