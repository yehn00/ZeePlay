package com.shilapi.xcertplay.airplay.buffered

/** Authenticates the APAP record body using the same library as the APAC decoder. */
internal object NativeApapBridge {
    external fun nativeAuthenticate(key: ByteArray, body: ByteArray, info: IntArray): ByteArray?
}
