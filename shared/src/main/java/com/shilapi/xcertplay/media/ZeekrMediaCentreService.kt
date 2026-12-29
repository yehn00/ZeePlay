/*
 * ZeePlay — Zeekr media-centre foreground service. GPLv3 (see LICENSE).
 *
 * Owns the media-centre binding for as long as CarPlay is running. The bridge
 * itself is deliberately dumb; keeping a foreground service alive is what stops
 * the binding from being dropped when the head unit reclaims background apps,
 * which is exactly when the dock widget and the steering-wheel media keys go
 * dead.
 *
 * Started by the application when a session begins; stopping it releases the
 * binding through the same lifecycle.
 */
package com.shilapi.xcertplay.media

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Log

class ZeekrMediaCentreService : Service() {

    private var bridge: ZeekrMediaCentreBridge? = null
    private var handler: android.os.Handler? = null

    /** Last published track, so an unchanged track is not re-sent every tick. */
    private var lastTrack: ZeekrNowPlaying? = null

    private val heartbeat = object : Runnable {
        override fun run() {
            val active = bridge ?: return
            // Reconnect on a dropped binder, otherwise keep the dock source alive.
            if (!active.available) {
                active.connect()
            } else if (active.registered) {
                val source = ZeekrMediaSource.instance
                val track = source?.snapshot()
                // Publish on a state change or on the slower refresh tick; the
                // dock needs the source alive even when the track is static, but
                // re-sending identical metadata every 5 s is just binder chatter.
                val changed = track != lastTrack
                if (changed || beats++ % REFRESH_EVERY_TICKS == 0L) {
                    active.publishPlaybackState(track)
                    lastTrack = track
                }
            }
            handler?.postDelayed(this, HEARTBEAT_MILLIS)
        }
    }

    private var beats = 0L

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForeground(NOTIFICATION_ID, notification())
        handler = android.os.Handler(mainLooper)
        bridge = ZeekrMediaCentreBridge(this) { line ->
            Log.i(TAG, line)
            if (DEBUG_ROUTE) android.util.Log.i(TAG, "route=$line")
        }.also { bridge ->
            // The bridge's callback binder forwards transport commands here.
            bridge.source = ZeekrMediaSource.instance
                ?: ZeekrMediaSource(controllerProvider = { com.shilapi.xcertplay.orchestration.CarPlayHostBridge.controller() })
            bridge.connect()
        }
        handler?.postDelayed(heartbeat, HEARTBEAT_MILLIS)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        handler?.removeCallbacksAndMessages(null)
        handler = null
        bridge?.close()
        bridge = null
        super.onDestroy()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "CarPlay 媒体中心",
            NotificationManager.IMPORTANCE_MIN,
        ).apply {
            description = "保持与车机媒体中心的连接"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun notification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("CarPlay 媒体中心")
            .setContentText("已连接车机媒体服务")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val TAG = "Zeekr-MediaCentre"
        private const val CHANNEL_ID = "zeekr_media_centre"
        private const val NOTIFICATION_ID = 0x7EE3
        private const val ACTION_STOP = "com.shilapi.xcertplay.media.STOP"
        private const val HEARTBEAT_MILLIS = 5_000L

        /** Full state refresh every 3 beats (~15 s) even when nothing changed. */
        private const val REFRESH_EVERY_TICKS = 3L
        private const val DEBUG_ROUTE = false

        /** Start the bridge; safe to call while already running. */
        fun start(context: Context) {
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(Intent(context, ZeekrMediaCentreService::class.java))
                } else {
                    context.startService(Intent(context, ZeekrMediaCentreService::class.java))
                }
            }.onFailure { Log.w(TAG, "could not start media centre service: ${it.javaClass.simpleName}") }
        }

        /** Stop the bridge and release the binding. */
        fun stop(context: Context) {
            runCatching {
                context.stopService(Intent(context, ZeekrMediaCentreService::class.java))
            }
        }
    }
}