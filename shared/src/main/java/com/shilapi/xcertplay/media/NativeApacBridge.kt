package com.shilapi.xcertplay.media

/** JNI names match the optional XcertPlay APAC library provisioned for a local build. */
object NativeApacBridge {
    val available: Boolean by lazy { runCatching { System.loadLibrary("xcertplay_apac") }.isSuccess }

    external fun nativeCreate(cookie: ByteArray, info: IntArray): Long
    external fun nativeChannelLayoutTag(handle: Long): Int
    external fun nativeDecode(handle: Long, packet: ByteArray, pcm: FloatArray): Int
    external fun nativeDestroy(handle: Long)
    external fun nativeReset(handle: Long)
}
