package com.shilapi.xcertplay

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.Keep
import java.util.Locale

/** Pure snapshot of one output audio device for unit-testable classification. */
data class AudioDeviceInfoSnapshot(
    val id: Int,
    val type: Int,
    val productName: String,
    val address: String,
)

enum class AudioChannelKind(val badge: String) {
    EXTERIOR_CANDIDATE("疑似车外"),
    CABIN_SPEAKER("车内"),
    BUS_OR_UNKNOWN("总线/未知"),
    STANDARD_OUTPUT("常规"),
}

data class ClassifiedAudioDevice(
    val device: AudioDeviceInfoSnapshot,
    val kind: AudioChannelKind,
    val typeLabel: String,
    val reason: String,
)

data class MegaphoneProbeReport(
    val devices: List<ClassifiedAudioDevice>,
    val exteriorCandidates: List<ClassifiedAudioDevice>,
    val verdict: String,
)

/**
 * Strictly read-only audio output channel inspector (Zeekr edition).
 *
 * NEVER opens a microphone or routes microphone audio to cabin speakers (prevents howling).
 */
@Keep
object ZeekrMegaphoneProbe {
    private const val PREFS_NAME = "zeekr_ext_megaphone_probe"
    private const val KEY_ENABLED = "enabled"

    const val NO_CHANNEL_VERDICT = "未检测到车外扬声器通道（无 ADB 非系统权限下已禁用，防止车内啸叫）"

    // Exact AOSP AudioDeviceInfo.TYPE_* values so classifyDevices stays JVM unit-testable.
    private const val TYPE_UNKNOWN = 0
    private const val TYPE_BUILTIN_EARPIECE = 1
    private const val TYPE_BUILTIN_SPEAKER = 2
    private const val TYPE_WIRED_HEADSET = 3
    private const val TYPE_WIRED_HEADPHONES = 4
    private const val TYPE_LINE_ANALOG = 5
    private const val TYPE_LINE_DIGITAL = 6
    private const val TYPE_BLUETOOTH_SCO = 7
    private const val TYPE_BLUETOOTH_A2DP = 8
    private const val TYPE_HDMI = 9
    private const val TYPE_HDMI_ARC = 10
    private const val TYPE_USB_DEVICE = 11
    private const val TYPE_USB_ACCESSORY = 12
    private const val TYPE_DOCK = 13
    private const val TYPE_FM = 14
    private const val TYPE_TELEPHONY = 18
    private const val TYPE_AUX_LINE = 19
    private const val TYPE_IP = 20
    private const val TYPE_BUS = 21
    private const val TYPE_USB_HEADSET = 22
    private const val TYPE_HEARING_AID = 23
    private const val TYPE_BUILTIN_SPEAKER_SAFE = 24
    private const val TYPE_BLE_HEADSET = 26
    private const val TYPE_BLE_SPEAKER = 27
    private const val TYPE_HDMI_EARC = 29
    private const val TYPE_BLE_BROADCAST = 30

    private val EXTERIOR_KEYWORDS = listOf(
        "exterior", "external", "ext_spk", "ext-spk", "avas", "pedestrian",
        "megaphone", "horn", "outside", "outdoor", "pws", "车外", "喊话", "行人提示",
    )

    fun isEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, value).apply()
    }

    /** Pure, read-only classifier over audio output device snapshots. */
    fun classifyDevices(devices: List<AudioDeviceInfoSnapshot>): MegaphoneProbeReport {
        val classified = devices.map { dev ->
            val hay = "${dev.productName} ${dev.address}".lowercase(Locale.ROOT)
            val matchedKeyword = EXTERIOR_KEYWORDS.firstOrNull { hay.contains(it) }
            val typeLabel = audioTypeLabel(dev.type)
            when {
                matchedKeyword != null -> ClassifiedAudioDevice(
                    device = dev,
                    kind = AudioChannelKind.EXTERIOR_CANDIDATE,
                    typeLabel = typeLabel,
                    reason = "名称/地址匹配关键字 \"$matchedKeyword\"",
                )
                dev.type == TYPE_BUILTIN_SPEAKER || dev.type == TYPE_BUILTIN_SPEAKER_SAFE -> ClassifiedAudioDevice(
                    device = dev,
                    kind = AudioChannelKind.CABIN_SPEAKER,
                    typeLabel = typeLabel,
                    reason = "车内常规扬声器通道",
                )
                dev.type == TYPE_BUS || dev.type == TYPE_UNKNOWN || dev.type == TYPE_AUX_LINE ||
                    dev.type == TYPE_LINE_ANALOG || dev.type == TYPE_LINE_DIGITAL -> ClassifiedAudioDevice(
                    device = dev,
                    kind = AudioChannelKind.BUS_OR_UNKNOWN,
                    typeLabel = typeLabel,
                    reason = "车载总线或未命名通道（无系统权限无法确认物理位置）",
                )
                else -> ClassifiedAudioDevice(
                    device = dev,
                    kind = AudioChannelKind.STANDARD_OUTPUT,
                    typeLabel = typeLabel,
                    reason = "常规音频输出通道",
                )
            }
        }
        val candidates = classified.filter { it.kind == AudioChannelKind.EXTERIOR_CANDIDATE }
        val verdict = if (candidates.isEmpty()) {
            NO_CHANNEL_VERDICT
        } else {
            "发现 ${candidates.size} 个疑似车外/扩展通道，但无 ADB 非系统权限无法确认物理路由，已保持只读禁用以防车内啸叫"
        }
        return MegaphoneProbeReport(classified, candidates, verdict)
    }

    fun showDialog(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return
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
        val screenH = activity.resources.displayMetrics.heightPixels
        val panelW = minOf(dp(640), (screenW - dp(32)).coerceAtLeast(dp(320)))
        val maxListH = minOf(dp(290), (screenH * 0.42f).toInt().coerceAtLeast(dp(160)))

        val panel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(20), dp(24), dp(18))
            background = rect(dpf(24f), Color.parseColor("#EB17181B"), Color.parseColor("#1FFFFFFF"), dp(1))
            elevation = dpf(18f)
            isClickable = true
        }

        val verdictTv = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor("#FF7B72"))
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = rect(dpf(12f), Color.parseColor("#14FF7B72"), Color.parseColor("#2EFF7B72"), dp(1))
        }
        val listContainer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }

        fun runProbe() {
            val report = classifyDevices(readOutputDevices(activity))
            verdictTv.text = report.verdict
            listContainer.removeAllViews()
            if (report.devices.isEmpty()) {
                listContainer.addView(TextView(activity).apply {
                    text = "未枚举到任何音频输出设备"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setTextColor(Color.parseColor("#73FFFFFF"))
                    setPadding(dp(6), dp(12), dp(6), dp(12))
                })
                return
            }
            report.devices.forEachIndexed { idx, entry ->
                val dev = entry.device
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12), dp(9), dp(12), dp(9))
                    background = rect(dpf(12f), Color.parseColor("#10FFFFFF"), Color.parseColor("#12FFFFFF"), dp(1))
                }
                val meta = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(TextView(activity).apply {
                        val name = dev.productName.ifBlank { "未命名设备" }
                        text = "${entry.typeLabel} · $name (ID ${dev.id})"
                        maxLines = 1
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                        setTypeface(Typeface.DEFAULT, Typeface.BOLD)
                        setTextColor(Color.parseColor("#EDEDEF"))
                    })
                    addView(TextView(activity).apply {
                        val addr = dev.address.ifBlank { "无地址" }
                        text = "address=$addr · ${entry.reason}"
                        maxLines = 2
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                        setTextColor(Color.parseColor("#73FFFFFF"))
                    })
                }
                row.addView(meta, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(10) })
                val highlight = entry.kind == AudioChannelKind.EXTERIOR_CANDIDATE
                row.addView(TextView(activity).apply {
                    text = entry.kind.badge
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    setTypeface(Typeface.DEFAULT, Typeface.BOLD)
                    setPadding(dp(10), dp(4), dp(10), dp(4))
                    setTextColor(if (highlight) Color.parseColor("#141518") else Color.parseColor("#B3FFFFFF"))
                    background = rect(
                        dpf(12f),
                        if (highlight) Color.parseColor("#EDEDEF") else Color.parseColor("#14FFFFFF"),
                        Color.TRANSPARENT,
                        0,
                    )
                })
                listContainer.addView(row, LinearLayout.LayoutParams(-1, -2).apply {
                    if (idx < report.devices.lastIndex) bottomMargin = dp(8)
                })
            }
        }

        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(activity).apply {
                text = "车外喊话探测（只读）"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                setTypeface(Typeface.DEFAULT, Typeface.BOLD)
                setTextColor(Color.parseColor("#F5F5F7"))
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(pillButton(activity, "重新探测", dp, dpf) { runProbe() }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
            addView(pillButton(activity, "关闭", dp, dpf) { dialog.dismiss() })
        }
        panel.addView(header, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        panel.addView(View(activity).apply { setBackgroundColor(Color.parseColor("#12FFFFFF")) },
            LinearLayout.LayoutParams(-1, dp(1).coerceAtLeast(1)).apply { bottomMargin = dp(12) })
        panel.addView(verdictTv, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        panel.addView(ScrollView(activity).apply { addView(listContainer) },
            LinearLayout.LayoutParams(-1, maxListH).apply { bottomMargin = dp(10) })
        panel.addView(TextView(activity).apply {
            text = "仅做音频输出设备只读枚举，绝不打开麦克风或路由至车内扬声器"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(Color.parseColor("#59FFFFFF"))
        }, LinearLayout.LayoutParams(-1, -2))

        root.addView(panel, FrameLayout.LayoutParams(panelW, -2).apply { gravity = Gravity.CENTER })
        dialog.setContentView(root, ViewGroup.LayoutParams(-1, -1))
        dialog.show()
        runProbe()
    }

    private fun readOutputDevices(context: Context): List<AudioDeviceInfoSnapshot> = runCatching {
        val am = context.applicationContext.getSystemService(AudioManager::class.java) ?: return emptyList()
        am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { dev: AudioDeviceInfo ->
            val addr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                runCatching { dev.address }.getOrDefault("")
            } else {
                ""
            }
            AudioDeviceInfoSnapshot(
                id = dev.id,
                type = dev.type,
                productName = runCatching { dev.productName?.toString().orEmpty() }.getOrDefault(""),
                address = addr.orEmpty(),
            )
        }
    }.getOrDefault(emptyList())

    private fun audioTypeLabel(type: Int): String = when (type) {
        TYPE_BUILTIN_EARPIECE -> "听筒"
        TYPE_BUILTIN_SPEAKER -> "内置扬声器"
        TYPE_BUILTIN_SPEAKER_SAFE -> "安全扬声器"
        TYPE_WIRED_HEADSET -> "有线耳麦"
        TYPE_WIRED_HEADPHONES -> "有线耳机"
        TYPE_LINE_ANALOG -> "模拟线路"
        TYPE_LINE_DIGITAL -> "数字线路"
        TYPE_BLUETOOTH_SCO -> "蓝牙 SCO"
        TYPE_BLUETOOTH_A2DP -> "蓝牙 A2DP"
        TYPE_HDMI -> "HDMI"
        TYPE_HDMI_ARC -> "HDMI ARC"
        TYPE_HDMI_EARC -> "HDMI eARC"
        TYPE_USB_DEVICE -> "USB 音频"
        TYPE_USB_ACCESSORY -> "USB 配件"
        TYPE_USB_HEADSET -> "USB 耳麦"
        TYPE_DOCK -> "底座输出"
        TYPE_FM -> "FM"
        TYPE_TELEPHONY -> "通话路由"
        TYPE_AUX_LINE -> "AUX 线路"
        TYPE_IP -> "IP 音频"
        TYPE_BUS -> "车载 BUS"
        TYPE_HEARING_AID -> "助听设备"
        TYPE_BLE_HEADSET -> "BLE 耳麦"
        TYPE_BLE_SPEAKER -> "BLE 扬声器"
        TYPE_BLE_BROADCAST -> "BLE 广播"
        else -> "未知类型 ($type)"
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun rect(radius: Float, fill: Int, stroke: Int, strokePx: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(fill)
            if (strokePx > 0 && stroke != Color.TRANSPARENT) setStroke(strokePx.coerceAtLeast(1), stroke)
        }

    private fun pillButton(
        context: Context,
        text: String,
        dp: (Int) -> Int,
        dpf: (Float) -> Float,
        onClick: () -> Unit,
    ): TextView = TextView(context).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        setTextColor(Color.parseColor("#D9FFFFFF"))
        setPadding(dp(14), dp(6), dp(14), dp(6))
        background = rect(dpf(16f), Color.parseColor("#14FFFFFF"), Color.parseColor("#1FFFFFFF"), dp(1))
        setOnClickListener { onClick() }
    }
}
