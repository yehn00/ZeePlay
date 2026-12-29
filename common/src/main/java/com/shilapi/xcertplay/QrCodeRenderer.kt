package com.shilapi.xcertplay

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.google.zxing.qrcode.encoder.ByteMatrix
import com.google.zxing.qrcode.encoder.Encoder

/**
 * Renders pure-ASCII diagnostic payloads with ECC M, >= 4-module pure-white quiet zone,
 * and integer-multiple pixel scaling (never inverted in dark mode, no bilinear blur).
 */
internal object QrCodeRenderer {
    const val QUIET_ZONE_MODULES = 4

    fun encodeMatrix(payload: String): ByteMatrix {
        val hints = mapOf(EncodeHintType.CHARACTER_SET to "ISO-8859-1")
        return Encoder.encode(payload, ErrorCorrectionLevel.M, hints).matrix
    }

    fun render(payload: String, targetSidePx: Int): Bitmap {
        val matrix = encodeMatrix(payload)
        val totalModules = matrix.width + 2 * QUIET_ZONE_MODULES
        val scale = maxOf(1, targetSidePx / totalModules)
        val sidePx = totalModules * scale
        val pixels = IntArray(sidePx * sidePx) { Color.WHITE }

        for (my in 0 until matrix.height) {
            val py0 = (my + QUIET_ZONE_MODULES) * scale
            for (mx in 0 until matrix.width) {
                if (matrix.get(mx, my).toInt() != 1) continue
                val px0 = (mx + QUIET_ZONE_MODULES) * scale
                for (dy in 0 until scale) {
                    val rowStart = (py0 + dy) * sidePx + px0
                    pixels.fill(Color.BLACK, rowStart, rowStart + scale)
                }
            }
        }
        return Bitmap.createBitmap(pixels, sidePx, sidePx, Bitmap.Config.ARGB_8888)
    }
}
