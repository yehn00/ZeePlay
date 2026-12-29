/*
 * ZeePlay — Zeekr 8295 HAB (Hardware Acceleration Buffer) HUD bridge.
 * GPLv3 (see LICENSE).
 *
 * The Zeekr SA8295 head unit does not let an ordinary app link the HUD camera
 * library directly. The vendor unit ships `libHabCamera.so` in /system/lib64 and
 * a thin wrapper, `libhabmanager.so`, whose JNI surface this class reproduces
 * symbol for symbol. The wrapper dlopen()s the vendor library and forwards to
 *
 *     hab_camera_create()  -> int   (0 = success)
 *     hab_camera_open()    -> int   (0 = success, argument is the channel id)
 *     hab_camera_close()   -> int
 *     hab_camera_release() -> int
 *     registerFrameCallback / unregisterFrameCallback
 *
 * and publishes the frame through AHardwareBuffer. We keep the wrapper's
 * original package (`com.pc.hablib`) and class name (`HabManager`) on purpose:
 * the exported symbols are mangled to
 * `Java_com_pc_hablib_HabManager_native_1*`, so renaming the class would
 * require rebuilding the .so. Keeping the name is the whole point.
 *
 * Everything here fails soft. On firmware without the vendor library, or on a
 * non-arm64 device, `open()` returns false and the caller keeps the drawn HUD.
 */

package com.pc.hablib

import android.hardware.HardwareBuffer
import android.util.Log

class HabManager {

    private val tag = "Zeekr-HAB"

    /** True only after create() and open() both succeeded. */
    @Volatile
    var available: Boolean = false
        private set

    /** The channel id last passed to habOpen(), for diagnostics. */
    @Volatile
    var channel: Int = -1
        private set

    @Volatile
    var panelWidth: Int = 0
        private set

    @Volatile
    var panelHeight: Int = 0
        private set

    /** Concise last failure code/reason for diagnostics, cleared on a successful [open]. */
    @Volatile
    var lastFailure: String? = null
        private set

    /** Raw result of the last habCreate() call, kept for diagnostics. */
    @Volatile
    var lastCreateResult: Long? = null
        private set

    /** Raw result of the last habOpen() call, or null when open was not reached. */
    @Volatile
    var lastOpenResult: Int? = null
        private set

    /**
     * Set the HUD panel geometry, create the channel and open it.
     *
     * [width] and [height] are the pixel size the vendor panel accepts (780x244
     * on the Zeekr 001 / 8295). [channel] is the argument forwarded to
     * hab_camera_open; the shipped client passes 0.
     *
     * Returns true when the channel is open and [send] may be called. Returns
     * false otherwise; the reason is logged once and is never thrown.
     */
    fun open(width: Int, height: Int, channel: Int = DEFAULT_CHANNEL_ARGUMENT): Boolean = synchronized(portLock) {
        if (available) return@synchronized true
        // A previous host closes on its own worker; take the channel over instead of
        // leaving the HUD dark until the retry backoff expires.
        owner?.let { stale -> if (!stale.available) stale.close() }
        if (owner != null) {
            lastFailure = "busy"
            return@synchronized false
        }
        if (width <= 0 || height <= 0 || channel < 0) {
            lastFailure = "bad_args(${width}x${height},$channel)"
            Log.w(tag, "open rejected bad arguments w=$width h=$height channelArg=$channel")
            return@synchronized false
        }
        lastCreateResult = null
        lastOpenResult = null
        try {
            setImageInfo(width, height, HUD_IMAGE_FLAG)
            val created = habCreate()
            lastCreateResult = created
            // Vendor contract, mirrored from the shipped 8295 client: a successful
            // create returns a non-negative result. Later calls take the channel argument.
            if (created < 0L) {
                lastFailure = "habCreate=$created"
                Log.w(tag, "habCreate failed result=$created")
                return@synchronized false
            }
            val opened = habOpen(channel.toLong())
            lastOpenResult = opened
            if (opened < 0L) {
                lastFailure = "habOpen=$opened"
                Log.w(tag, "habOpen failed arg=$channel result=$opened")
                runCatching { habRelease(channel.toLong()) }
                return@synchronized false
            }
            owner = this
            this.channel = channel
            panelWidth = width
            panelHeight = height
            lastFailure = null
            available = true
            Log.i(tag, "HAB opened createResult=$created arg=$channel panel=${width}x$height")
            true
        } catch (error: UnsatisfiedLinkError) {
            lastFailure = "UnsatisfiedLinkError"
            Log.w(tag, "libhabmanager unavailable on this ABI/firmware: ${error.message}")
            false
        } catch (error: NoSuchMethodError) {
            lastFailure = "NoSuchMethodError"
            Log.w(tag, "libhabmanager JNI signature mismatch: ${error.message}")
            false
        } catch (error: Throwable) {
            lastFailure = error.javaClass.simpleName
            Log.w(tag, "HAB open threw ${error.javaClass.simpleName}: ${error.message}")
            false
        }
    }

    /**
     * Hand one rendered frame to the vendor. The vendor copies the pixels out
     * during the call, so the buffer is not retained past this return.
     *
     * Returns 0 on success, a negative code when unavailable or rejected.
     */
    fun send(buffer: HardwareBuffer?): Int = synchronized(portLock) {
        if (!available || buffer == null) return@synchronized RESULT_UNAVAILABLE
        runCatching { sendHardwareBuffer(channel.toLong(), buffer) }
            .onFailure {
                lastFailure = "send:${it.javaClass.simpleName}"
                Log.w(tag, "sendHardwareBuffer threw ${it.javaClass.simpleName}")
            }
            .getOrDefault(RESULT_UNAVAILABLE)
            .also { rc -> if (rc < 0) lastFailure = "send=$rc" }
    }

    /** Unregister the callback and release the channel. Safe to call repeatedly. */
    fun close(): Unit = synchronized(portLock) {
        if (owner !== this) return@synchronized
        val active = channel.toLong()
        available = false
        channel = -1
        // Vendor order: close the camera channel, then release the resources.
        // Reversed, habClose would run against an already-released handle.
        runCatching { habClose(active) }
            .onFailure { Log.w(tag, "habClose failed ${it.javaClass.simpleName}") }
        runCatching { habRelease(active) }
            .onFailure { Log.w(tag, "habRelease failed ${it.javaClass.simpleName}") }
        owner = null
    }

    // ------------------------------------------------------------------
    // JNI surface. These names and descriptors must match the exported
    // symbols of libhabmanager.so exactly; that is why the class package
    // and class name are fixed.
    // ------------------------------------------------------------------

    private external fun native_setImageInfo(width: Int, height: Int, flag: Int)
    private external fun native_habCreate(): Long
    private external fun native_habOpen(handle: Long): Int
    private external fun native_habRelease(handle: Long): Int
    private external fun native_habClose(handle: Long): Int
    private external fun native_sendHardwareBuffer(handle: Long, buffer: HardwareBuffer): Int

    fun setImageInfo(width: Int, height: Int, flag: Int) = native_setImageInfo(width, height, flag)

    fun habCreate(): Long = native_habCreate()

    fun habOpen(handle: Long): Int = native_habOpen(handle)

    fun habRelease(handle: Long): Int = native_habRelease(handle)

    fun habClose(handle: Long): Int = native_habClose(handle)

    fun sendHardwareBuffer(handle: Long, buffer: HardwareBuffer): Int =
        native_sendHardwareBuffer(handle, buffer)

    companion object {
        private val portLock = Any()
        private var owner: HabManager? = null

        init {
            // Matches libhabmanager.so's System.loadLibrary("habmanager").
            System.loadLibrary("habmanager")
        }

        /** Third argument to setImageInfo on the Zeekr 8295 HUD panel. */
        const val HUD_IMAGE_FLAG = 1

        /**
         * Argument the shipped 8295 client passes to habOpen after habCreate.
         * It is the constant 0 there; the vendor library selects the HUD channel
         * itself. Kept as a named constant so a field test can try other values
         * without touching the call site.
         */
        const val DEFAULT_CHANNEL_ARGUMENT = 0

        const val RESULT_UNAVAILABLE = -2
    }
}
