package com.shilapi.xcertplay

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.Keep
import java.lang.ref.WeakReference

/**
 * In-app floating blind-spot camera preview (Zeekr edition).
 *
 * Uses an in-window overlay inside `android.R.id.content` (no `SYSTEM_ALERT_WINDOW` required).
 * Reads turn-signal state from both [ZeekrPilotSignalClient] and [ZeekrExtendedVehicleReader]
 * (`CarSensor` / `light_zeekr`) only when enabled and attached, and always tears down Camera2
 * devices, vehicle readers, and background threads cleanly on detach, toggle off, or camera error.
 */
@Keep
object ZeekrBlindSpot {
    private const val PREFS_NAME = "zeekr_ext_blind_spot"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_LEFT_CAM = "left_camera_id"
    private const val KEY_RIGHT_CAM = "right_camera_id"
    private const val KEY_MIRROR = "mirror_h"
    private const val KEY_CROP = "crop_factor"
    private const val KEY_POSITION = "position"

    private const val NO_PERMISSION_MSG = "无相机权限（无 ADB 侧载车机可能无法弹出授权）"
    private const val SENSOR_POLL_INTERVAL_MS = 250L
    private val CROP_OPTIONS = floatArrayOf(1.0f, 1.25f, 1.45f)

    data class CameraOption(val id: String, val label: String)

    private val mainHandler = Handler(Looper.getMainLooper())
    private val cameraLock = Any()

    private var activityRef: WeakReference<Activity>? = null
    private var overlayRef: WeakReference<FrameLayout>? = null
    private var textureRef: WeakReference<TextureView>? = null
    private var statusViewRef: WeakReference<TextView>? = null
    private var titleViewRef: WeakReference<TextView>? = null
    private var pilotClient: ZeekrPilotSignalClient? = null
    private var sensorReader: ZeekrExtendedVehicleReader? = null
    private var sensorThread: HandlerThread? = null
    private var sensorHandler: Handler? = null
    private var sensorPollRunnable: Runnable? = null
    @Volatile private var sensorPollInFlight: Boolean = false
    @Volatile private var sensorGen: Long = 0L
    @Volatile private var pilotTurnSignal: Int = 0
    @Volatile private var sensorTurnSignal: Int = 0
    private var lastAppliedSignal: Int = 0

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var sessionGen: Long = 0L
    private var activeSide: Int = 0 // 0=hidden, 1=left, 2=right

    fun isEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, value).apply()
        if (!value) {
            mainHandler.post {
                hideOverlayAndCloseCamera()
                stopSignalSources()
            }
        } else {
            activityRef?.get()?.let { act ->
                if (!act.isFinishing && !act.isDestroyed) {
                    mainHandler.post { startSignalSources(act) }
                }
            }
        }
    }

    fun attach(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return
        mainHandler.post {
            if (activity.isFinishing || activity.isDestroyed) return@post
            activityRef = WeakReference(activity)
            if (isEnabled(activity)) {
                startSignalSources(activity)
            } else {
                hideOverlayAndCloseCamera()
                stopSignalSources()
            }
        }
    }

    fun detach(activity: Activity) {
        mainHandler.post {
            val current = activityRef?.get()
            if (current == null || current === activity) {
                hideOverlayAndCloseCamera()
                stopSignalSources()
                activityRef = null
            }
        }
    }

    fun listCameraIds(context: Context): List<CameraOption> = runCatching {
        val manager = context.applicationContext.getSystemService(CameraManager::class.java) ?: return emptyList()
        manager.cameraIdList.map { id ->
            val facing = runCatching {
                when (manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)) {
                    CameraCharacteristics.LENS_FACING_BACK -> "后置"
                    CameraCharacteristics.LENS_FACING_FRONT -> "前置"
                    CameraCharacteristics.LENS_FACING_EXTERNAL -> "外置"
                    else -> "未知"
                }
            }.getOrDefault("未知")
            CameraOption(id, "ID $id ($facing)")
        }
    }.getOrDefault(emptyList())

    fun showDialog(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return
        activityRef = WeakReference(activity)

        val d = activity.resources.displayMetrics.density
        val dp: (Int) -> Int = { (it * d).toInt() }
        val dpf: (Float) -> Float = { it * d }

        val dialog = Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar_Fullscreen)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val root = FrameLayout(activity).apply {
            setBackgroundColor(Color.parseColor("#8A050608"))
            setOnClickListener { dialog.dismiss() }
        }
        val screenW = activity.resources.displayMetrics.widthPixels
        val panelW = minOf(dp(600), (screenW - dp(32)).coerceAtLeast(dp(320)))
        val panel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(20), dp(24), dp(20))
            background = rect(dpf(24f), Color.parseColor("#EB17181B"), Color.parseColor("#1FFFFFFF"), dp(1))
            elevation = dpf(18f)
            isClickable = true
        }

        val cameras = listCameraIds(activity)
        val hasPerm = hasCameraPermission(activity)

        val enableBtn = TextView(activity)
        val mirrorBtn = TextView(activity)
        val leftPosBtn = TextView(activity)
        val rightPosBtn = TextView(activity)
        val leftCamBtn = TextView(activity)
        val rightCamBtn = TextView(activity)
        val cropBtns = LinkedHashMap<Float, TextView>()

        fun refreshControls() {
            val enabled = isEnabled(activity)
            stylePill(enableBtn, if (enabled) "自动触发：已开启" else "自动触发：已关闭", enabled, dp, dpf)

            val mirror = isMirror(activity)
            stylePill(mirrorBtn, if (mirror) "水平镜像：开启" else "水平镜像：关闭", mirror, dp, dpf)

            val pos = position(activity)
            stylePill(leftPosBtn, "靠左", pos == "left", dp, dpf)
            stylePill(rightPosBtn, "靠右", pos == "right", dp, dpf)

            val leftId = resolvedCameraId(activity, side = 1, cameras)
            val rightId = resolvedCameraId(activity, side = 2, cameras)
            stylePill(leftCamBtn, "左镜头：${leftId ?: "未发现"}", false, dp, dpf)
            stylePill(rightCamBtn, "右镜头：${rightId ?: "未发现"}", false, dp, dpf)

            val curCrop = cropFactor(activity)
            cropBtns.forEach { (factor, tv) ->
                stylePill(tv, "${factor}x", curCrop == factor, dp, dpf)
            }
        }

        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(activity).apply {
                text = "盲区悬浮预览"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                setTypeface(Typeface.DEFAULT, Typeface.BOLD)
                setTextColor(Color.parseColor("#F5F5F7"))
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(TextView(activity).apply {
                text = "关闭"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTypeface(Typeface.DEFAULT, Typeface.BOLD)
                setTextColor(Color.parseColor("#D9FFFFFF"))
                setPadding(dp(14), dp(6), dp(14), dp(6))
                background = rect(dpf(16f), Color.parseColor("#14FFFFFF"), Color.parseColor("#1FFFFFFF"), dp(1))
                setOnClickListener { dialog.dismiss() }
            })
        }
        panel.addView(header, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        panel.addView(View(activity).apply { setBackgroundColor(Color.parseColor("#12FFFFFF")) },
            LinearLayout.LayoutParams(-1, dp(1).coerceAtLeast(1)).apply { bottomMargin = dp(12) })

        if (!hasPerm) {
            panel.addView(TextView(activity).apply {
                text = NO_PERMISSION_MSG
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(Color.parseColor("#FF7B72"))
                setPadding(dp(14), dp(10), dp(14), dp(10))
                background = rect(dpf(12f), Color.parseColor("#14FF7B72"), Color.parseColor("#2EFF7B72"), dp(1))
            }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        }

        enableBtn.setOnClickListener {
            val next = !isEnabled(activity)
            setEnabled(activity, next)
            refreshControls()
        }
        mirrorBtn.setOnClickListener {
            prefs(activity).edit().putBoolean(KEY_MIRROR, !isMirror(activity)).apply()
            applyTextureTransform(activity)
            refreshControls()
        }

        val toggleRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(enableBtn, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(10) })
            addView(mirrorBtn, LinearLayout.LayoutParams(0, -2, 1f))
        }
        panel.addView(toggleRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })

        // Camera ID pickers
        fun cycleCamera(side: Int) {
            if (cameras.isEmpty()) return
            val key = if (side == 1) KEY_LEFT_CAM else KEY_RIGHT_CAM
            val current = resolvedCameraId(activity, side, cameras)
            val idx = cameras.indexOfFirst { it.id == current }
            val next = cameras[(idx + 1) % cameras.size].id
            prefs(activity).edit().putString(key, next).apply()
            refreshControls()
            if (activeSide == side) showOverlay(activity, side)
        }
        leftCamBtn.setOnClickListener { cycleCamera(1) }
        rightCamBtn.setOnClickListener { cycleCamera(2) }
        val camRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(leftCamBtn, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(10) })
            addView(rightCamBtn, LinearLayout.LayoutParams(0, -2, 1f))
        }
        panel.addView(camRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })

        // Position + Crop
        leftPosBtn.setOnClickListener {
            prefs(activity).edit().putString(KEY_POSITION, "left").apply()
            repositionOverlay(activity)
            refreshControls()
        }
        rightPosBtn.setOnClickListener {
            prefs(activity).edit().putString(KEY_POSITION, "right").apply()
            repositionOverlay(activity)
            refreshControls()
        }
        val optRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(leftPosBtn, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
            addView(rightPosBtn, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(12) })
            CROP_OPTIONS.forEachIndexed { idx, factor ->
                val tv = TextView(activity).apply {
                    setOnClickListener {
                        prefs(activity).edit().putFloat(KEY_CROP, factor).apply()
                        applyTextureTransform(activity)
                        refreshControls()
                    }
                }
                cropBtns[factor] = tv
                addView(tv, LinearLayout.LayoutParams(0, -2, 0.8f).apply {
                    if (idx < CROP_OPTIONS.lastIndex) marginEnd = dp(6)
                })
            }
        }
        panel.addView(optRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(14) })

        // Manual preview buttons
        val previewRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(actionButton(activity, "预览左路", dp, dpf) {
                dialog.dismiss()
                showOverlay(activity, side = 1)
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
            addView(actionButton(activity, "预览右路", dp, dpf) {
                dialog.dismiss()
                showOverlay(activity, side = 2)
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
            addView(actionButton(activity, "停止预览", dp, dpf) {
                hideOverlayAndCloseCamera()
            }, LinearLayout.LayoutParams(0, -2, 1f))
        }
        panel.addView(previewRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })

        panel.addView(TextView(activity).apply {
            text = "仅在应用内叠加显示，无需悬浮窗权限；转向灯信号来自 PilotService / CarSensor"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(Color.parseColor("#59FFFFFF"))
        }, LinearLayout.LayoutParams(-1, -2))

        refreshControls()
        root.addView(panel, FrameLayout.LayoutParams(panelW, -2).apply { gravity = Gravity.CENTER })
        dialog.setContentView(root, ViewGroup.LayoutParams(-1, -1))
        dialog.show()
    }

    private fun startSignalSources(activity: Activity) {
        startPilotClient(activity)
        startSensorPolling(activity)
    }

    private fun stopSignalSources() {
        stopPilotClient()
        stopSensorPolling()
        pilotTurnSignal = 0
        sensorTurnSignal = 0
        lastAppliedSignal = 0
    }

    private fun applyCombinedTurnSignal() {
        val act = activityRef?.get() ?: return
        if (!isEnabled(act) || act.isFinishing || act.isDestroyed) {
            lastAppliedSignal = 0
            hideOverlayAndCloseCamera()
            return
        }
        val effective = when {
            pilotTurnSignal != 0 -> pilotTurnSignal
            sensorTurnSignal != 0 -> sensorTurnSignal
            else -> 0
        }
        if (effective == lastAppliedSignal) return
        lastAppliedSignal = effective
        when (effective) {
            1 -> showOverlay(act, side = 1)
            2 -> showOverlay(act, side = 2)
            else -> hideOverlayAndCloseCamera()
        }
    }

    private fun startPilotClient(activity: Activity) {
        if (pilotClient != null) return
        val client = ZeekrPilotSignalClient(activity.applicationContext)
        client.onTurnSignal = { signal ->
            mainHandler.post {
                pilotTurnSignal = signal
                applyCombinedTurnSignal()
            }
        }
        pilotClient = client
        client.start()
    }

    private fun stopPilotClient() {
        val client = pilotClient ?: return
        pilotClient = null
        client.onTurnSignal = null
        pilotTurnSignal = 0
        runCatching { client.stop() }
    }

    private fun startSensorPolling(activity: Activity) {
        if (sensorReader != null) return
        val appCtx = activity.applicationContext
        val gen = ++sensorGen
        val reader = ZeekrExtendedVehicleReader(appCtx)
        val thread = HandlerThread("zeekr-blind-spot-sensor").apply { start() }
        val bgHandler = Handler(thread.looper)
        sensorReader = reader
        sensorThread = thread
        sensorHandler = bgHandler
        sensorPollInFlight = false
        bgHandler.post {
            if (sensorGen == gen) runCatching { reader.start() }
        }
        val runnable = object : Runnable {
            override fun run() {
                if (sensorGen != gen) return
                val act = activityRef?.get()
                if (act == null || !isEnabled(act) || act.isFinishing || act.isDestroyed) {
                    stopSensorPolling()
                    return
                }
                if (!sensorPollInFlight) {
                    sensorPollInFlight = true
                    bgHandler.post {
                        try {
                            if (sensorGen != gen) return@post
                            val next = runCatching { reader.poll()?.turnSignal }.getOrNull() ?: 0
                            mainHandler.post {
                                if (sensorGen != gen) return@post
                                sensorTurnSignal = next
                                applyCombinedTurnSignal()
                            }
                        } finally {
                            if (sensorGen == gen) sensorPollInFlight = false
                        }
                    }
                }
                mainHandler.postDelayed(this, SENSOR_POLL_INTERVAL_MS)
            }
        }
        sensorPollRunnable = runnable
        mainHandler.postDelayed(runnable, SENSOR_POLL_INTERVAL_MS)
    }

    private fun stopSensorPolling() {
        sensorGen++
        sensorPollRunnable?.let { mainHandler.removeCallbacks(it) }
        sensorPollRunnable = null
        sensorPollInFlight = false
        sensorTurnSignal = 0
        val reader = sensorReader
        val bgHandler = sensorHandler
        val thread = sensorThread
        sensorReader = null
        sensorHandler = null
        sensorThread = null
        if (reader != null && bgHandler != null && thread != null) {
            bgHandler.post {
                runCatching { reader.stop() }
                runCatching { thread.quitSafely() }
            }
        } else {
            reader?.let { r -> runCatching { r.stop() } }
            runCatching { thread?.quitSafely() }
        }
    }

    private fun showOverlay(activity: Activity, side: Int) {
        if (activity.isFinishing || activity.isDestroyed) return
        val contentRoot = activity.findViewById<ViewGroup>(android.R.id.content) ?: return
        val d = activity.resources.displayMetrics.density
        val dp: (Int) -> Int = { (it * d).toInt() }
        val dpf: (Float) -> Float = { it * d }

        activeSide = side
        val overlay = overlayRef?.get()?.takeIf { it.parent === contentRoot } ?: run {
            val frame = FrameLayout(activity).apply {
                clipToOutline = true
                background = rect(dpf(16f), Color.parseColor("#EB17181B"), Color.parseColor("#33FFFFFF"), dp(1))
                elevation = dpf(16f)
                setOnClickListener { hideOverlayAndCloseCamera() }
            }
            val texture = TextureView(activity)
            val statusTv = TextView(activity).apply {
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(Color.parseColor("#D9FFFFFF"))
                setPadding(dp(16), dp(12), dp(16), dp(12))
            }
            val badge = TextView(activity).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTypeface(Typeface.DEFAULT, Typeface.BOLD)
                setTextColor(Color.parseColor("#EDEDEF"))
                setPadding(dp(10), dp(4), dp(10), dp(4))
                background = rect(dpf(10f), Color.parseColor("#9E141518"), Color.TRANSPARENT, 0)
            }
            frame.addView(texture, FrameLayout.LayoutParams(-1, -1))
            frame.addView(statusTv, FrameLayout.LayoutParams(-1, -1))
            frame.addView(badge, FrameLayout.LayoutParams(-2, -2).apply {
                gravity = Gravity.TOP or Gravity.START
                leftMargin = dp(10)
                topMargin = dp(10)
            })
            contentRoot.addView(frame, overlayParams(activity))
            overlayRef = WeakReference(frame)
            textureRef = WeakReference(texture)
            statusViewRef = WeakReference(statusTv)
            titleViewRef = WeakReference(badge)
            frame
        }
        overlay.layoutParams = overlayParams(activity)
        titleViewRef?.get()?.text = if (side == 1) "左盲区 · 轻触关闭" else "右盲区 · 轻触关闭"
        applyTextureTransform(activity)

        val statusTv = statusViewRef?.get()
        if (!hasCameraPermission(activity)) {
            closeCameraOnly()
            textureRef?.get()?.visibility = View.GONE
            statusTv?.visibility = View.VISIBLE
            statusTv?.text = NO_PERMISSION_MSG
            return
        }

        val cameras = listCameraIds(activity)
        val camId = resolvedCameraId(activity, side, cameras)
        if (camId == null) {
            closeCameraOnly()
            textureRef?.get()?.visibility = View.GONE
            statusTv?.visibility = View.VISIBLE
            statusTv?.text = "未检测到可用相机"
            return
        }

        val texture = textureRef?.get() ?: return
        texture.visibility = View.VISIBLE
        statusTv?.visibility = View.GONE

        texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                openCameraForSurface(activity.applicationContext, camId, surface)
            }
            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = Unit
            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                closeCameraOnly()
                return true
            }
            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
        }
        val existingSurface = texture.surfaceTexture
        if (texture.isAvailable && existingSurface != null) {
            openCameraForSurface(activity.applicationContext, camId, existingSurface)
        }
    }

    @SuppressLint("MissingPermission")
    private fun openCameraForSurface(appContext: Context, cameraId: String, surfaceTexture: SurfaceTexture) {
        if (!hasCameraPermission(appContext)) {
            showCameraStatus(NO_PERMISSION_MSG)
            return
        }
        val gen: Long
        val handler: Handler
        synchronized(cameraLock) {
            closeCameraLocked()
            gen = ++sessionGen
            val thread = HandlerThread("zeekr-blind-spot-cam").apply { start() }
            cameraThread = thread
            handler = Handler(thread.looper)
            cameraHandler = handler
        }
        runCatching {
            val manager = appContext.getSystemService(CameraManager::class.java)
                ?: error("CameraManager unavailable")
            manager.openCamera(
                cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(device: CameraDevice) {
                        val valid = synchronized(cameraLock) {
                            if (gen != sessionGen) {
                                false
                            } else {
                                cameraDevice = device
                                true
                            }
                        }
                        if (!valid) {
                            runCatching { device.close() }
                            return
                        }
                        startPreview(device, surfaceTexture, gen, handler)
                    }

                    override fun onDisconnected(device: CameraDevice) {
                        runCatching { device.close() }
                        synchronized(cameraLock) {
                            if (gen == sessionGen) closeCameraLocked()
                        }
                        showCameraStatus("相机连接已断开")
                    }

                    override fun onError(device: CameraDevice, error: Int) {
                        runCatching { device.close() }
                        synchronized(cameraLock) {
                            if (gen == sessionGen) closeCameraLocked()
                        }
                        showCameraStatus("无法打开相机 (code=$error)")
                    }
                },
                handler,
            )
        }.onFailure { err ->
            synchronized(cameraLock) {
                if (gen == sessionGen) closeCameraLocked()
            }
            val msg = when (err) {
                is SecurityException -> NO_PERMISSION_MSG
                is CameraAccessException -> "相机被占用或不可访问 (${err.reason})"
                else -> "无法启动相机：${err.javaClass.simpleName}"
            }
            showCameraStatus(msg)
        }
    }

    @Suppress("DEPRECATION")
    private fun startPreview(device: CameraDevice, surfaceTexture: SurfaceTexture, gen: Long, handler: Handler) {
        runCatching {
            surfaceTexture.setDefaultBufferSize(640, 360)
            val surface = Surface(surfaceTexture)
            val kept = synchronized(cameraLock) {
                if (gen != sessionGen) false else {
                    previewSurface = surface
                    true
                }
            }
            if (!kept) {
                runCatching { surface.release() }
                return
            }
            val request = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(surface)
            }
            device.createCaptureSession(
                listOf(surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        val valid = synchronized(cameraLock) {
                            if (gen != sessionGen) false else {
                                captureSession = session
                                true
                            }
                        }
                        if (!valid) {
                            runCatching { session.close() }
                            return
                        }
                        runCatching {
                            session.setRepeatingRequest(request.build(), null, handler)
                        }.onFailure {
                            showCameraStatus("预览流启动失败")
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        showCameraStatus("相机预览配置失败")
                    }
                },
                handler,
            )
        }.onFailure {
            showCameraStatus("预览初始化失败：${it.javaClass.simpleName}")
        }
    }

    private fun showCameraStatus(message: String) {
        mainHandler.post {
            textureRef?.get()?.visibility = View.GONE
            statusViewRef?.get()?.apply {
                visibility = View.VISIBLE
                text = message
            }
        }
    }

    private fun hideOverlayAndCloseCamera() {
        activeSide = 0
        closeCameraOnly()
        val overlay = overlayRef?.get()
        overlayRef = null
        textureRef = null
        statusViewRef = null
        titleViewRef = null
        if (overlay != null) {
            (overlay.parent as? ViewGroup)?.removeView(overlay)
        }
    }

    private fun closeCameraOnly() {
        synchronized(cameraLock) {
            sessionGen++
            closeCameraLocked()
        }
    }

    private fun closeCameraLocked() {
        val session = captureSession
        val device = cameraDevice
        val surface = previewSurface
        val thread = cameraThread
        captureSession = null
        cameraDevice = null
        previewSurface = null
        cameraHandler = null
        cameraThread = null
        runCatching { session?.close() }
        runCatching { device?.close() }
        runCatching { surface?.release() }
        runCatching { thread?.quitSafely() }
    }

    private fun overlayParams(activity: Activity): FrameLayout.LayoutParams {
        val d = activity.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * d).toInt()
        val gravity = if (position(activity) == "right") {
            Gravity.BOTTOM or Gravity.END
        } else {
            Gravity.BOTTOM or Gravity.START
        }
        return FrameLayout.LayoutParams(dp(296), dp(176), gravity).apply {
            leftMargin = dp(20)
            rightMargin = dp(20)
            bottomMargin = dp(24)
        }
    }

    private fun repositionOverlay(activity: Activity) {
        overlayRef?.get()?.layoutParams = overlayParams(activity)
    }

    private fun applyTextureTransform(activity: Activity) {
        val texture = textureRef?.get() ?: return
        val crop = cropFactor(activity)
        val mirror = isMirror(activity)
        texture.scaleX = if (mirror) -crop else crop
        texture.scaleY = crop
    }

    private fun hasCameraPermission(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun resolvedCameraId(context: Context, side: Int, cameras: List<CameraOption>): String? {
        if (cameras.isEmpty()) return null
        val saved = prefs(context).getString(if (side == 1) KEY_LEFT_CAM else KEY_RIGHT_CAM, "").orEmpty()
        if (saved.isNotEmpty() && cameras.any { it.id == saved }) return saved
        return if (side == 1) cameras.first().id else cameras.getOrNull(1)?.id ?: cameras.first().id
    }

    private fun isMirror(context: Context): Boolean = prefs(context).getBoolean(KEY_MIRROR, true)
    private fun cropFactor(context: Context): Float = prefs(context).getFloat(KEY_CROP, 1.0f)
    private fun position(context: Context): String = prefs(context).getString(KEY_POSITION, "left").orEmpty().ifEmpty { "left" }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun rect(radius: Float, fill: Int, stroke: Int, strokePx: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(fill)
            if (strokePx > 0 && stroke != Color.TRANSPARENT) setStroke(strokePx.coerceAtLeast(1), stroke)
        }

    private fun stylePill(tv: TextView, text: String, active: Boolean, dp: (Int) -> Int, dpf: (Float) -> Float) {
        tv.text = text
        tv.gravity = Gravity.CENTER
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        tv.setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        tv.setPadding(dp(12), dp(8), dp(12), dp(8))
        tv.setTextColor(if (active) Color.parseColor("#141518") else Color.parseColor("#D9FFFFFF"))
        tv.background = rect(
            dpf(14f),
            if (active) Color.parseColor("#EDEDEF") else Color.parseColor("#12FFFFFF"),
            if (active) Color.TRANSPARENT else Color.parseColor("#14FFFFFF"),
            if (active) 0 else dp(1),
        )
    }

    private fun actionButton(
        context: Context,
        text: String,
        dp: (Int) -> Int,
        dpf: (Float) -> Float,
        onClick: () -> Unit,
    ): TextView = TextView(context).apply {
        this.text = text
        gravity = Gravity.CENTER
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        setTextColor(Color.parseColor("#EDEDEF"))
        setPadding(dp(14), dp(10), dp(14), dp(10))
        background = rect(dpf(16f), Color.parseColor("#1AFFFFFF"), Color.parseColor("#24FFFFFF"), dp(1))
        setOnClickListener { onClick() }
    }
}
