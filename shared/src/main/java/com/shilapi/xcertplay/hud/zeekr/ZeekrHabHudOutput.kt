/*
 * DiPlay — Zeekr adaptation. GPLv3 (see LICENSE).
 *
 * Renders the 780x244 HUD frame and feeds each HardwareBuffer to the Zeekr HAB
 * channel via the vendor wrapper (com.pc.hablib.HabManager). The vendor
 * (libHabCamera -> QNX) pulls the latest submitted frame on its own buffer
 * cycle. The caller captures the HUD view through drawFrame.
 *
 * The native side reports create/open failures with a negative int; this class
 * keeps the ImageReader and the handler thread owned so a failed open leaves no
 * thread or surface behind.
 */
package com.shilapi.xcertplay.hud.zeekr

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import com.pc.hablib.HabManager
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

class ZeekrHabHudOutput(
    val width: Int = ZeekrHudRegion.WIDTH,
    val height: Int = ZeekrHudRegion.HEIGHT,
    private val onLog: (String) -> Unit = {},
    private val onRejected: (Int) -> Unit = {},
    private val onFrameAccepted: () -> Unit = {},
) : AutoCloseable {
    private val tag = "Zeekr-HUD"
    private val lock = Any()
    private var hab: HabManager? = null
    private var thread: HandlerThread? = null
    @Volatile private var handler: Handler? = null
    private var reader: ImageReader? = null
    @Volatile private var started = false
    @Volatile var lastFailureReason: String? = null
        private set
    private val framePending = AtomicBoolean()
    private val frame by lazy { Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888) }

    /**
     * HardwareBuffer usage, byte-identical to the shipped 8295 client:
     * ImageReader.newInstance(0x30c, 0xf4, 2, 2, 0x332).
     *
     * 0x332 = GPU_SAMPLED_IMAGE | GPU_MIPMAP_COMPLETE | CPU_READ_OFTEN |
     *         CPU_WRITE_RARELY | GPU_FRAMEBUFFER
     *
     * CPU_READ_OFTEN and CPU_WRITE_RARELY matter: the vendor copies the frame out
     * over CPU access. A GPU-only usage mask lets the submission return without
     * ever delivering pixels, which is the classic silent black HUD.
     */
    private val bufferUsage = 0x332L

    /** True once the vendor channel is open and the frame surface exists. */
    val available: Boolean get() = started && (hab?.available == true)

    /** Raw habCreate() result from the last open attempt, for diagnostics. */
    val lastCreateResult: Long? get() = hab?.lastCreateResult

    /** Raw habOpen() result from the last open attempt, for diagnostics. */
    val lastOpenResult: Int? get() = hab?.lastOpenResult

    fun start(): Boolean {
        var logLine: String? = null
        val ok = synchronized(lock) {
            if (started) return true
            // ImageReader.newInstance(width, height, format, maxImages, usage) needs 29;
            // Image.getHardwareBuffer needs 28. Both are satisfied on every unit the
            // vendor HAB channel exists on, and the guard keeps minSdk 24 honest.
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                lastFailureReason = "api_lt_29"
                logLine = "HUD HAB: frame path needs API 29 (sdk=${Build.VERSION.SDK_INT})"
                Log.w(tag, logLine!!)
                return@synchronized false
            }
            val manager = try {
                hab ?: HabManager().also { hab = it }
            } catch (error: Throwable) {
                lastFailureReason = "hab_init:${error.javaClass.simpleName}"
                logLine = "HUD HAB: HabManager init failed (${error.javaClass.simpleName})"
                Log.w(tag, logLine!!, error)
                return@synchronized false
            }
            if (!manager.open(width, height, HabManager.DEFAULT_CHANNEL_ARGUMENT)) {
                val reason = manager.lastFailure ?: "open_false"
                lastFailureReason = reason
                logLine = "HUD HAB: open failed ${width}x$height reason=$reason"
                Log.w(tag, "vendor HAB channel unavailable ($reason); HUD stays on the drawn path")
                return@synchronized false
            }
            val ht = HandlerThread("zeekr-hud").apply { start() }
            val h = Handler(ht.looper)
            val ir = try {
                @Suppress("NewApi")
                ImageReader.newInstance(width, height, PixelFormat.RGBX_8888, 2, bufferUsage)
            } catch (error: Throwable) {
                lastFailureReason = "imagereader:${error.javaClass.simpleName}"
                logLine = "HUD HAB: ImageReader failed (${error.javaClass.simpleName})"
                Log.w(tag, logLine!!)
                runCatching { manager.close() }
                runCatching { ht.quitSafely() }
                return@synchronized false
            }
            ir.setOnImageAvailableListener({ r ->
                var rejectCode: Int? = null
                var accepted = false
                synchronized(lock) {
                    if (!started || reader !== r) return@setOnImageAvailableListener
                    val result = runCatching {
                        r.acquireLatestImage()?.use { img ->
                            img.hardwareBuffer?.use(manager::send) ?: HabManager.RESULT_UNAVAILABLE
                        }
                    }.getOrElse { HabManager.RESULT_UNAVAILABLE }
                    if (result != null && result < 0) {
                        rejectCode = result
                        lastFailureReason = manager.lastFailure ?: "send=$result"
                        Log.w(tag, "HAB frame rejected result=$result; Presentation unchanged")
                        closeLocked()
                    } else if (result != null) {
                        lastFailureReason = null
                        accepted = true
                    }
                }
                if (rejectCode != null) {
                    runCatching { onLog("HUD HAB: frame rejected result=$rejectCode") }
                    runCatching { onRejected(rejectCode!!) }
                } else if (accepted) {
                    runCatching { onFrameAccepted() }
                }
            }, h)
            thread = ht
            handler = h
            reader = ir
            lastFailureReason = null
            started = true
            logLine = "HUD HAB: started ${width}x$height channelArg=${ZeekrHudRegion.HAB_CHANNEL_ARGUMENT}"
            Log.i(tag, "HUD output up ${width}x$height channelArg=${ZeekrHudRegion.HAB_CHANNEL_ARGUMENT}")
            true
        }
        logLine?.let { line -> runCatching { onLog(line) } }
        return ok
    }

    /** Capture the tile on the UI thread, then post the bitmap to the vendor surface on its worker. */
    fun drawFrame(draw: (Canvas) -> Unit) {
        val worker = handler ?: return
        if (!framePending.compareAndSet(false, true)) return
        var posted = false
        try {
            val capture = Canvas(frame)
            capture.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            draw(capture)
            posted = worker.post {
                var drawError: String? = null
                try {
                    synchronized(lock) {
                        val surface = reader?.surface ?: return@post
                        val canvas = surface.lockCanvas(null)
                        try {
                            canvas.drawColor(Color.BLACK)
                            canvas.drawBitmap(frame, 0f, 0f, null)
                        } finally {
                            surface.unlockCanvasAndPost(canvas)
                        }
                    }
                } catch (error: RuntimeException) {
                    lastFailureReason = "draw:${error.javaClass.simpleName}"
                    drawError = "HUD HAB: draw failed (${error.javaClass.simpleName})"
                    Log.w(tag, "HAB frame draw failed", error)
                    close()
                } finally {
                    framePending.set(false)
                }
                drawError?.let { line -> runCatching { onLog(line) } }
            }
        } finally {
            if (!posted) framePending.set(false)
        }
    }

    override fun close() = synchronized(lock) { closeLocked() }

    private fun closeLocked() {
        started = false
        runCatching { reader?.close() }
        reader = null
        hab?.close()
        runCatching { thread?.quitSafely() }
        thread = null
        handler = null
    }

    companion object {
        private val PROBE_PATHS = listOf(
            "sys" to "/system/lib64/libHabCamera.so",
            "vnd" to "/vendor/lib64/libHabCamera.so",
            "odm" to "/odm/lib64/libHabCamera.so",
            "ext" to "/system_ext/lib64/libHabCamera.so",
        )

        data class ProbeResult(
            val supported: Boolean,
            val reason: String,
            val libsSummary: String,
            val summaryLine: String,
        )

        /**
         * libhabmanager.so hardcodes dlopen("/system/lib64/libHabCamera.so"), so [supported] remains
         * strictly gated on that path while [probe] reports all candidate directories for diagnosis.
         */
        fun supported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            android.os.Process.is64Bit() && "arm64-v8a" in Build.SUPPORTED_ABIS &&
            File("/system/lib64/libHabCamera.so").isFile

        fun probe(): ProbeResult {
            val sysFile = File("/system/lib64/libHabCamera.so")
            val isApiOk = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
            val is64 = android.os.Process.is64Bit()
            val isArm64 = "arm64-v8a" in Build.SUPPORTED_ABIS
            val libs = PROBE_PATHS.joinToString(",") { (label, path) ->
                val f = File(path)
                val code = when {
                    !f.isFile -> "0"
                    f.canRead() -> "r"
                    else -> "e"
                }
                "$label:$code"
            }
            val reason = when {
                !isApiOk -> "api_lt_29"
                !is64 -> "not_64bit"
                !isArm64 -> "not_arm64"
                !sysFile.isFile -> {
                    val alt = PROBE_PATHS.drop(1).firstOrNull { File(it.second).isFile }?.first
                    if (alt != null) "only_$alt" else "no_lib64"
                }
                !sysFile.canRead() -> "unreadable_lib64"
                else -> "ok"
            }
            val ok = isApiOk && is64 && isArm64 && sysFile.isFile
            val summary = "HUD HAB probe: sup=${if (ok) 1 else 0} reason=$reason " +
                "sdk=${Build.VERSION.SDK_INT} bit64=$is64 libs=[$libs]"
            return ProbeResult(ok, reason, libs, summary)
        }

        fun probeLibrarySummary(): String = probe().summaryLine
    }
}
