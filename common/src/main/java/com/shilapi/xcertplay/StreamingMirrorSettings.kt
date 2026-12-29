package com.shilapi.xcertplay

import android.content.Context

internal object StreamingMirrorSettings {
    val cropPresets = listOf(1f, 1.10f, 1.25f, 1.45f)

    data class Selection(val camera: String, val display: Int)

    private fun prefs(context: Context) = context.getSharedPreferences("zeekr_streaming_mirror", Context.MODE_PRIVATE)

    fun enabled(context: Context) = prefs(context).getBoolean("enabled", false)
    fun setEnabled(context: Context, value: Boolean) { prefs(context).edit().putBoolean("enabled", value).apply() }

    fun camera(context: Context) = prefs(context).getString("camera", null)
    fun setCamera(context: Context, value: String) { prefs(context).edit().putString("camera", value).apply() }

    fun display(context: Context) = prefs(context).getInt("display", -1)
    fun setDisplay(context: Context, value: Int) { prefs(context).edit().putInt("display", value).apply() }

    fun crop(context: Context) = prefs(context).getInt("crop", 0).coerceIn(cropPresets.indices)
    fun setCrop(context: Context, value: Int) { prefs(context).edit().putInt("crop", value).apply() }

    fun flip(context: Context) = prefs(context).getBoolean("flip", true)
    fun setFlip(context: Context, value: Boolean) { prefs(context).edit().putBoolean("flip", value).apply() }

    fun note(context: Context, key: String) = prefs(context).getString("note_$key", "").orEmpty()

    fun setNote(context: Context, key: String, value: String) {
        prefs(context).edit().putString("note_$key", value.trim()).apply()
    }

    fun selection(context: Context): Selection? {
        val camera = camera(context) ?: return null
        val display = display(context).takeIf { it > 0 } ?: return null
        return Selection(camera, display)
    }
}
