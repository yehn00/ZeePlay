package com.shilapi.xcertplay

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.ActivityOptions
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Presentation
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.graphics.drawable.ColorDrawable
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Display
import android.view.Surface
import android.view.TextureView
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import com.shilapi.xcertplay.host.BuildConfig
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.hud.zeekr.ZeekrDisplayRouter
import kotlin.math.abs

/** Keeps the selected mirror running while the user moves between ZeePlay and CarPlay. */
class StreamingMirrorService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val displayManager by lazy { getSystemService(DisplayManager::class.java) }
    private val cameraManager by lazy { getSystemService(CameraManager::class.java) }
    private var selection: StreamingMirrorSettings.Selection? = null
    private var presentation: Presentation? = null
    private var activityHost: StreamingMirrorActivity? = null
    private var root: FrameLayout? = null
    private var output: Display? = null
    private var preview: MirrorPreview? = null
    private var launchToken = 0L
    private var awaitingActivity = false
    private var cameraAvailable = true
    private var retryDelay = 1_500L
    private var observing = false
    private var ending = false
    private val retry = Runnable { startPreview() }
    private val reopen = Runnable {
        if (!ending && output == null && hasPermission(this) && StreamingMirrorSettings.enabled(this)) openOutput()
    }
    private val displayWatcher = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) = displayChanged(id)
        override fun onDisplayRemoved(id: Int) = displayChanged(id)
        override fun onDisplayChanged(id: Int) = displayChanged(id)
    }
    private val cameraWatcher = object : CameraManager.AvailabilityCallback() {
        override fun onCameraAvailable(id: String) {
            if (selection?.camera != id) return
            cameraAvailable = true
            if (preview == null && root != null && !retryScheduled) {
                scheduleRetry(350)
            }
        }

        override fun onCameraUnavailable(id: String) {
            if (selection?.camera == id) cameraAvailable = false
        }
    }
    private var retryScheduled = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != ACTION_START) {
            StreamingMirrorSettings.setEnabled(this, false)
            end()
            return START_NOT_STICKY
        }
        if (ending) return START_NOT_STICKY
        if (!observing) try {
            startForeground(NOTIFICATION_ID, notification())
            observing = true
            displayManager.registerDisplayListener(displayWatcher, main)
            cameraManager.registerAvailabilityCallback(cameraWatcher, main)
            current = this
        } catch (error: RuntimeException) {
            Log.w(TAG, "Camera foreground service rejected", error)
            end(R.string.rearview_unavailable)
            return START_NOT_STICKY
        }
        val next = StreamingMirrorSettings.selection(this)
        if (!BuildConfig.IS_ZEEKR || next == null || !hasPermission(this) || !StreamingMirrorSettings.enabled(this)) {
            end()
            return START_NOT_STICKY
        }
        if (selection != next) {
            val displayChanged = selection?.display != next.display
            if (displayChanged || awaitingActivity) releaseOutput() else closePreview()
            selection = next
            cameraAvailable = runCatching { next.camera in cameraManager.cameraIdList }.getOrDefault(false)
            retryDelay = 1_500
            if (root != null) startPreview() else openOutput()
        } else if (output == null) {
            openOutput()
        } else {
            preview?.updateTransform()
        }
        return START_NOT_STICKY
    }

    private fun displayChanged(id: Int) {
        if (ending || selection?.display != id) return
        val available = displayManager.getDisplay(id)
        if (available?.isValid != true || available.state != Display.STATE_ON) {
            releaseOutput()
        } else if (output == null) {
            openOutput()
        } else {
            preview?.updateTransform()
        }
    }

    private fun openOutput() {
        val id = selection?.display ?: return
        val display = displays(this).firstOrNull { it.displayId == id && it.state == Display.STATE_ON } ?: return
        output = display
        val presentationDisplay = display.flags and Display.FLAG_PRESENTATION != 0
        if (presentationDisplay && showPresentation(display)) return
        val token = ++nextLaunchToken
        launchToken = token
        if (launchActivity(display, token)) {
            awaitingActivity = true
            main.postDelayed({
                if (token == launchToken && awaitingActivity) {
                    awaitingActivity = false
                    launchToken = 0 // A late Activity must never cover the Presentation or the main display.
                    if (presentationDisplay || !showPresentation(display)) outputRejected()
                }
            }, 1_200)
        } else if (presentationDisplay || !showPresentation(display)) {
            outputRejected()
        }
    }

    private fun launchActivity(display: Display, token: Long): Boolean {
        if (Build.VERSION.SDK_INT < 26 || !packageManager.hasSystemFeature(PackageManager.FEATURE_ACTIVITIES_ON_SECONDARY_DISPLAYS)) return false
        val intent = Intent(this, StreamingMirrorActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
            .putExtra(EXTRA_TOKEN, token)
        return runCatching {
            if (Build.VERSION.SDK_INT >= 29 &&
                !getSystemService(ActivityManager::class.java).isActivityStartAllowedOnDisplay(this, display.displayId, intent)) {
                return false
            }
            startActivity(intent, ActivityOptions.makeBasic().setLaunchDisplayId(display.displayId).toBundle())
        }.onFailure { Log.i(TAG, "Secondary Activity rejected; trying Presentation", it) }.isSuccess
    }

    internal fun attach(activity: StreamingMirrorActivity, content: FrameLayout, token: Long, displayId: Int): Boolean {
        if (ending || token != launchToken || output?.displayId != displayId || displayId == Display.DEFAULT_DISPLAY) return false
        awaitingActivity = false
        activityHost = activity
        root = content
        startPreview()
        return true
    }

    internal fun detach(activity: StreamingMirrorActivity, destroyed: Boolean) {
        if (activityHost !== activity) return
        closePreview()
        root = null
        if (destroyed) {
            activityHost = null
            output = null
            launchToken = 0
            scheduleReopen()
        }
    }

    private fun scheduleReopen() {
        main.removeCallbacks(reopen)
        main.postDelayed(reopen, 350)
    }

    private fun showPresentation(display: Display): Boolean {
        return try {
            val panel = Presentation(this, display)
            presentation = panel
            panel.setOnDismissListener {
                if (presentation === panel) {
                    releaseOutput()
                    scheduleReopen()
                }
            }
            val content = FrameLayout(panel.context)
            panel.setContentView(content)
            panel.window?.apply {
                setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
            }
            panel.show()
            panel.window?.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
            root = content
            startPreview()
            true
        } catch (error: RuntimeException) {
            Log.w(TAG, "Presentation rejected", error)
            closePreview()
            root = null
            closePresentation()
            false
        }
    }

    private fun outputRejected() {
        releaseOutput()
        Toast.makeText(this, R.string.rearview_unavailable, Toast.LENGTH_LONG).show()
    }

    private fun startPreview() {
        retryScheduled = false
        if (ending || output == null || !cameraAvailable || preview != null) return
        val content = root ?: return
        val camera = selection?.camera ?: return
        val texture = TextureView(content.context).apply { isOpaque = false }
        val next = MirrorPreview(texture, camera, Handler(main.looper), ::previewInterrupted) {
            retryDelay = 1_500
        }
        preview = next
        texture.surfaceTextureListener = next
        content.addView(texture, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
    }

    private fun previewInterrupted() {
        closePreview()
        if (ending || root == null || !cameraAvailable) return
        scheduleRetry(retryDelay)
        retryDelay = (retryDelay * 2).coerceAtMost(8_000)
    }

    private fun scheduleRetry(delay: Long) {
        main.removeCallbacks(retry)
        retryScheduled = true
        main.postDelayed(retry, delay)
    }

    private fun closePreview() {
        main.removeCallbacks(retry)
        retryScheduled = false
        val old = preview
        preview = null
        old?.close()
        root?.removeAllViews()
    }

    private fun releaseOutput() {
        main.removeCallbacks(reopen)
        launchToken = 0
        awaitingActivity = false
        closePreview()
        root = null
        output = null
        val activity = activityHost
        activityHost = null
        activity?.finish()
        closePresentation()
    }

    private fun closePresentation() {
        val panel = presentation
        presentation = null
        panel?.setOnDismissListener(null)
        panel?.dismiss()
    }

    private fun end(reason: Int? = null) {
        if (ending) return
        ending = true
        release()
        if (reason != null) Toast.makeText(this, reason, Toast.LENGTH_LONG).show()
        stopSelf()
    }

    private fun release() {
        main.removeCallbacksAndMessages(null)
        releaseOutput()
        if (observing) {
            observing = false
            runCatching { displayManager.unregisterDisplayListener(displayWatcher) }
            runCatching { cameraManager.unregisterAvailabilityCallback(cameraWatcher) }
        }
        if (current === this) current = null
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    override fun onDestroy() {
        ending = true
        release()
        super.onDestroy()
    }

    private fun notification(): Notification {
        val stop = PendingIntent.getService(this, NOTIFICATION_ID, Intent(this, javaClass),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, getString(R.string.settings_zeekr_rearview), NotificationManager.IMPORTANCE_LOW),
            )
            Notification.Builder(this, CHANNEL)
        } else Notification.Builder(this)
        return builder.setSmallIcon(R.drawable.ic_dp_car)
            .setContentTitle(getString(R.string.settings_zeekr_rearview))
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.rearview_stop), stop).build())
            .build()
    }

    companion object {
        private const val TAG = "ZeePlay-Rearview"
        private const val ACTION_START = "com.shilapi.xcertplay.rearview.START"
        internal const val EXTRA_TOKEN = "mirrorLaunchToken"
        private const val CHANNEL = "rearview"
        private const val NOTIFICATION_ID = 8296
        private var nextLaunchToken = 0L
        internal var current: StreamingMirrorService? = null
            private set

        internal fun hasPermission(context: Context): Boolean =
            context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

        internal fun cameraLabels(context: Context): List<Pair<String, String>> = runCatching {
            val manager = context.getSystemService(CameraManager::class.java)
            manager.cameraIdList.mapNotNull { id ->
                runCatching {
                    val info = manager.getCameraCharacteristics(id)
                    val sizes = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                        ?.getOutputSizes(SurfaceTexture::class.java)
                    if (sizes.isNullOrEmpty()) return@mapNotNull null
                    val label = when (info.get(CameraCharacteristics.LENS_FACING)) {
                        // ZkPlay's Zeekr profile reports the opposite names for the built-in cameras.
                        CameraCharacteristics.LENS_FACING_BACK -> R.string.rearview_camera_front
                        CameraCharacteristics.LENS_FACING_FRONT -> R.string.rearview_camera_back
                        CameraCharacteristics.LENS_FACING_EXTERNAL -> R.string.rearview_camera_external
                        else -> R.string.rearview_camera
                    }
                    id to "#$id ${context.getString(label)}"
                }.getOrNull()
            }
        }.getOrDefault(emptyList())

        internal fun displays(context: Context): List<Display> {
            val hudId = ZeekrDisplayRouter.hudDisplay(context)?.displayId
            return context.getSystemService(DisplayManager::class.java).displays
                .filter { it.isValid && it.displayId != Display.DEFAULT_DISPLAY && it.displayId != hudId }
                .sortedBy(Display::getDisplayId)
        }

        internal fun restore(context: Context) {
            if (!BuildConfig.IS_ZEEKR || !StreamingMirrorSettings.enabled(context) ||
                StreamingMirrorSettings.selection(context) == null || !hasPermission(context)) return
            val intent = Intent(context, StreamingMirrorService::class.java).setAction(ACTION_START)
            runCatching {
                if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent)
            }.onFailure { Log.w(TAG, "Could not start camera service", it) }
        }

        internal fun stop(context: Context) { context.stopService(Intent(context, StreamingMirrorService::class.java)) }
    }
}

private class MirrorPreview(
    private val view: TextureView,
    private val cameraId: String,
    private val handler: Handler,
    private val interrupted: () -> Unit,
    private val firstFrame: () -> Unit,
) : TextureView.SurfaceTextureListener {
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var surface: Surface? = null
    private var closed = false
    private var receivedFrame = false
    private var frameDeadline = SystemClock.elapsedRealtime() + 5_000
    private var bufferWidth = 0
    private var bufferHeight = 0
    private var fps: android.util.Range<Int>? = null
    private val watchdog = object : Runnable {
        override fun run() {
            if (closed) return
            if (SystemClock.elapsedRealtime() >= frameDeadline) interrupted()
            else handler.postDelayed(this, 250)
        }
    }

    init { handler.postDelayed(watchdog, 250) }

    @SuppressLint("MissingPermission")
    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
        if (closed) return
        val manager = view.context.getSystemService(CameraManager::class.java)
        try {
            val characteristics = manager.getCameraCharacteristics(cameraId)
            val rates = characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES).orEmpty()
            fps = rates.filter { it.upper in 24..30 }
                .maxWithOrNull(compareBy<android.util.Range<Int>> { it.upper }.thenByDescending { it.lower })
                ?: rates.minByOrNull { abs(it.upper - 30) }
            val sizes = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?.getOutputSizes(SurfaceTexture::class.java).orEmpty()
            val size = MirrorFraming.previewSize(sizes.toList(), width, height)
            bufferWidth = size.width
            bufferHeight = size.height
            texture.setDefaultBufferSize(bufferWidth, bufferHeight)
            updateTransform(width, height)
            val target = Surface(texture)
            surface = target
            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    if (closed) {
                        device.close()
                        return
                    }
                    camera = device
                    capture(device, target)
                }
                override fun onDisconnected(device: CameraDevice) = cameraLost(device)
                override fun onError(device: CameraDevice, error: Int) = cameraLost(device)
            }, handler)
        } catch (error: Exception) {
            Log.w("ZeePlay-Rearview", "Camera2 open failed for $cameraId", error)
            interrupted()
        }
    }

    private fun cameraLost(device: CameraDevice) {
        if (device !== camera) device.close()
        if (!closed) interrupted()
    }

    private fun capture(device: CameraDevice, target: Surface) {
        try {
            val request = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(target)
                fps?.let { set(android.hardware.camera2.CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
            }.build()
            device.createCaptureSession(listOf(target), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(configured: CameraCaptureSession) {
                    if (closed) {
                        configured.close()
                        return
                    }
                    session = configured
                    try {
                        configured.setRepeatingRequest(request, null, handler)
                    } catch (error: Exception) {
                        Log.w("ZeePlay-Rearview", "Camera2 repeating preview failed", error)
                        interrupted()
                    }
                }
                override fun onConfigureFailed(configured: CameraCaptureSession) {
                    configured.close()
                    if (!closed) interrupted()
                }
            }, handler)
        } catch (error: Exception) {
            Log.w("ZeePlay-Rearview", "Camera2 preview configuration failed", error)
            interrupted()
        }
    }

    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) =
        updateTransform(width, height)

    fun updateTransform() = updateTransform(view.width, view.height)

    private fun updateTransform(width: Int, height: Int) {
        if (width == 0 || height == 0 || bufferWidth == 0 || bufferHeight == 0) return
        val cameraAspect = bufferWidth.toFloat() / bufferHeight
        val displayAspect = width.toFloat() / height
        val crop = StreamingMirrorSettings.cropPresets[StreamingMirrorSettings.crop(view.context)]
        val (scaleX, scaleY) = MirrorFraming.scale(cameraAspect, displayAspect, crop, StreamingMirrorSettings.flip(view.context))
        view.setTransform(Matrix().apply {
            setScale(scaleX, scaleY, width / 2f, height / 2f)
        })
    }

    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) {
        if (closed) return
        frameDeadline = SystemClock.elapsedRealtime() + 1_000
        if (!receivedFrame) {
            receivedFrame = true
            firstFrame()
        }
    }

    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
        if (!closed) interrupted()
        return true
    }

    fun close() {
        if (closed) return
        closed = true
        handler.removeCallbacks(watchdog)
        view.alpha = 0f
        session?.close()
        camera?.close()
        surface?.release()
    }
}

/** Fit the full image before applying the same crop presets as ZkPlay. */
internal object MirrorFraming {
    fun previewSize(available: List<Size>, width: Int, height: Int): Size {
        val pool = available.filter { it.width <= 1920 && it.height <= 1080 }.ifEmpty {
            available.filter { it.width <= 1920 && it.height <= 1280 }.ifEmpty { available }
        }
        fun pixels(size: Size) = size.width.toLong() * size.height
        val largest = pool.maxOfOrNull(::pixels) ?: return Size(1920, 1080)
        val aspect = if (width > 0 && height > 0) width.toFloat() / height else 16f / 9f
        return pool.filter { pixels(it) >= (largest * 0.85).toLong() }
            .minWith(compareBy<Size> { abs(it.width.toFloat() / it.height - aspect) }.thenByDescending(::pixels))
    }

    fun scale(cameraAspect: Float, displayAspect: Float, crop: Float, flip: Boolean): Pair<Float, Float> {
        val x = minOf(1f, cameraAspect / displayAspect) * crop
        val y = minOf(1f, displayAspect / cameraAspect) * crop
        return (if (flip) -x else x) to y
    }
}
