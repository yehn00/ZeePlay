package com.shilapi.xcertplay

import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import java.security.MessageDigest

/**
 * Lightweight runtime signing-certificate check and XOR string-mask helper for Zeekr builds.
 * Zero external dependencies and safe (non-throwing) under Robolectric/host tests.
 */
internal object ZeekrIntegrityGuard {
    /**
     * Returns the lowercase hex SHA-256 digest of the primary APK signing certificate,
     * or null when unavailable (for example, in host unit tests without signing metadata).
     */
    fun signingCertSha256(context: Context): String? =
        signingCertSha256All(context).firstOrNull()

    /**
     * Returns true if any active signing certificate on [context]'s package matches
     * [expectedSha256] (colons and whitespace ignored, case-insensitive).
     */
    fun matchesExpectedSignature(context: Context, expectedSha256: String): Boolean {
        val normalized = normalizeHex(expectedSha256)
        if (normalized.isEmpty()) return false
        val expectedBytes = hexToBytes(normalized) ?: return false
        return signingCertDigests(context).any { MessageDigest.isEqual(it, expectedBytes) }
    }

    /**
     * Returns lowercase hex SHA-256 digests for all active signing certificates.
     */
    fun signingCertSha256All(context: Context): List<String> =
        signingCertDigests(context).map(::toHex)

    /**
     * XOR-masks a UTF-8 string using a simple rolling byte key derived from [key].
     */
    fun mask(value: String, key: Int): ByteArray {
        val raw = value.toByteArray(Charsets.UTF_8)
        return ByteArray(raw.size) { index ->
            (raw[index].toInt() xor keyByte(key, index)).toByte()
        }
    }

    /**
     * Reverses [mask] to recover the original UTF-8 string.
     */
    fun unmask(masked: ByteArray, key: Int): String {
        val out = ByteArray(masked.size) { index ->
            (masked[index].toInt() xor keyByte(key, index)).toByte()
        }
        return String(out, Charsets.UTF_8)
    }

    private fun keyByte(key: Int, index: Int): Int = (key + index * 31) and 0xFF

    private fun signingCertDigests(context: Context): List<ByteArray> = runCatching {
        val signatures = packageSignatures(context)
        if (signatures.isEmpty()) return emptyList()
        val digest = MessageDigest.getInstance("SHA-256")
        signatures.map { sig -> digest.digest(sig.toByteArray()) }
    }.getOrDefault(emptyList())

    @Suppress("DEPRECATION")
    private fun packageSignatures(context: Context): Array<Signature> {
        val pm = context.packageManager ?: return emptyArray()
        val pkg = context.packageName ?: return emptyArray()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val info = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
                ?.signingInfo ?: return emptyArray()
            if (info.hasMultipleSigners()) {
                info.apkContentsSigners
            } else {
                info.signingCertificateHistory
            } ?: emptyArray()
        } else {
            pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES)
                ?.signatures ?: emptyArray()
        }
    }

    private fun normalizeHex(value: String): String =
        value.filterNot { it == ':' || it.isWhitespace() }.lowercase()

    private fun hexToBytes(hex: String): ByteArray? {
        if (hex.length % 2 != 0) return null
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            val hi = hex[i * 2].digitToIntOrNull(16) ?: return null
            val lo = hex[i * 2 + 1].digitToIntOrNull(16) ?: return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    private fun toHex(bytes: ByteArray): String {
        val chars = CharArray(bytes.size * 2)
        val digits = "0123456789abcdef"
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            chars[i * 2] = digits[v ushr 4]
            chars[i * 2 + 1] = digits[v and 0x0F]
        }
        return String(chars)
    }
}
