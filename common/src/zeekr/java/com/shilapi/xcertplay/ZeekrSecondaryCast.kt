package com.shilapi.xcertplay

import android.app.Activity
import android.app.ActivityOptions
import android.app.Dialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.text.Editable
import android.text.TextWatcher
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.Keep
import java.util.Locale

/**
 * Standalone secondary-display app launcher (Zeekr edition).
 *
 * Lists non-primary valid displays (`displayId != 0`) and installed launchable apps, then
 * launches the selected app on the chosen display via `ActivityOptions.setLaunchDisplayId`.
 */
@Keep
object ZeekrSecondaryCast {
    private const val PREFS_NAME = "zeekr_ext_secondary_cast"
    private const val KEY_ENABLED = "enabled"

    data class DisplayOption(
        val displayId: Int,
        val width: Int,
        val height: Int,
        val name: String,
        val label: String,
        val flags: Int,
    )

    data class AppOption(
        val label: String,
        val packageName: String,
        val activityName: String,
        val icon: Drawable?,
    )

    fun isEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, value).apply()
    }

    fun listSecondaryDisplays(context: Context): List<DisplayOption> = runCatching {
        val dm = context.applicationContext.getSystemService(DisplayManager::class.java) ?: return emptyList()
        dm.displays
            .filter { it.displayId != Display.DEFAULT_DISPLAY && it.isValid }
            .sortedBy { it.displayId }
            .map { display ->
                val (w, h) = displaySize(display)
                val cleanName = display.name.orEmpty().trim().take(24)
                val suffix = if (cleanName.isNotEmpty()) " · $cleanName" else ""
                DisplayOption(
                    displayId = display.displayId,
                    width = w,
                    height = h,
                    name = cleanName,
                    label = "D${display.displayId}  ${w}×${h}$suffix",
                    flags = display.flags,
                )
            }
    }.getOrDefault(emptyList())

    @Suppress("DEPRECATION")
    fun listLaunchableApps(context: Context): List<AppOption> = runCatching {
        val pm = context.applicationContext.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            pm.queryIntentActivities(intent, 0)
        }
        val selfPkg = context.packageName
        val seen = HashSet<String>()
        resolved.mapNotNull { info ->
            val act = info.activityInfo ?: return@mapNotNull null
            val pkg = act.packageName ?: return@mapNotNull null
            if (pkg == selfPkg || !seen.add(pkg)) return@mapNotNull null
            val label = runCatching { info.loadLabel(pm).toString() }.getOrDefault(pkg).trim().ifEmpty { pkg }
            val icon = runCatching { info.loadIcon(pm) }.getOrNull()
            AppOption(label, pkg, act.name, icon)
        }.sortedBy { it.label.lowercase(Locale.CHINA) }
    }.getOrDefault(emptyList())

    fun launchOnDisplay(context: Context, app: AppOption, displayId: Int): Result<Unit> {
        if (displayId == Display.DEFAULT_DISPLAY) {
            return Result.failure(IllegalArgumentException("目标不能是主屏 D0"))
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return Result.failure(UnsupportedOperationException("当前系统版本不支持跨屏启动"))
        }
        return runCatching {
            val intent = Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .setComponent(ComponentName(app.packageName, app.activityName))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val opts = ActivityOptions.makeBasic().setLaunchDisplayId(displayId)
            context.startActivity(intent, opts.toBundle())
        }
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
        val panelW = minOf(dp(660), (screenW - dp(32)).coerceAtLeast(dp(320)))
        val maxListH = minOf(dp(320), (screenH * 0.46f).toInt().coerceAtLeast(dp(180)))

        val panel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(20), dp(24), dp(18))
            background = rect(dpf(24f), Color.parseColor("#EB17181B"), Color.parseColor("#1FFFFFFF"), dp(1))
            elevation = dpf(18f)
            isClickable = true
        }

        var displays: List<DisplayOption> = emptyList()
        var selectedDisplayId: Int? = null
        var allApps: List<AppOption> = emptyList()

        val displayRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val statusText = TextView(activity).apply {
            text = "正在扫描副屏与已安装应用…"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor("#80FFFFFF"))
        }
        val appContainer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val searchInput = EditText(activity).apply {
            hint = "筛选应用名称或包名"
            setHintTextColor(Color.parseColor("#59FFFFFF"))
            setTextColor(Color.parseColor("#EDEDEF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setSingleLine(true)
            setPadding(dp(14), dp(9), dp(14), dp(9))
            background = rect(dpf(12f), Color.parseColor("#12FFFFFF"), Color.parseColor("#14FFFFFF"), dp(1))
        }

        fun renderDisplays() {
            displayRow.removeAllViews()
            if (displays.isEmpty()) {
                displayRow.addView(TextView(activity).apply {
                    text = "未检测到可用副屏（仅主屏 D0）"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setTextColor(Color.parseColor("#99FFFFFF"))
                    setPadding(dp(14), dp(10), dp(14), dp(10))
                    background = rect(dpf(12f), Color.parseColor("#10FFFFFF"), Color.parseColor("#14FFFFFF"), dp(1))
                }, LinearLayout.LayoutParams(-1, -2))
                return
            }
            if (displays.none { it.displayId == selectedDisplayId }) {
                selectedDisplayId = displays.first().displayId
            }
            displays.forEachIndexed { idx, opt ->
                val active = opt.displayId == selectedDisplayId
                displayRow.addView(TextView(activity).apply {
                    text = opt.label
                    maxLines = 1
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setTypeface(Typeface.DEFAULT, Typeface.BOLD)
                    setPadding(dp(14), dp(8), dp(14), dp(8))
                    setTextColor(if (active) Color.parseColor("#141518") else Color.parseColor("#D9FFFFFF"))
                    background = rect(
                        dpf(14f),
                        if (active) Color.parseColor("#EDEDEF") else Color.parseColor("#12FFFFFF"),
                        if (active) Color.TRANSPARENT else Color.parseColor("#14FFFFFF"),
                        if (active) 0 else dp(1),
                    )
                    setOnClickListener {
                        selectedDisplayId = opt.displayId
                        renderDisplays()
                    }
                }, LinearLayout.LayoutParams(-2, -2).apply {
                    if (idx < displays.lastIndex) marginEnd = dp(8)
                })
            }
        }

        fun renderApps(filter: String) {
            appContainer.removeAllViews()
            val q = filter.trim().lowercase(Locale.ROOT)
            val filtered = if (q.isEmpty()) allApps else allApps.filter {
                it.label.lowercase(Locale.ROOT).contains(q) || it.packageName.lowercase(Locale.ROOT).contains(q)
            }
            if (filtered.isEmpty()) {
                appContainer.addView(TextView(activity).apply {
                    text = if (allApps.isEmpty()) "未读取到可启动应用（可能受系统应用列表可见性限制）" else "没有匹配的应用"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setTextColor(Color.parseColor("#73FFFFFF"))
                    setPadding(dp(4), dp(16), dp(4), dp(16))
                })
                return
            }
            filtered.forEachIndexed { idx, app ->
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                    background = rect(dpf(12f), Color.parseColor("#0FFFFFFF"), Color.parseColor("#12FFFFFF"), dp(1))
                    setOnClickListener {
                        val targetId = selectedDisplayId
                        if (targetId == null) {
                            Toast.makeText(activity, "当前没有可用的目标副屏", Toast.LENGTH_SHORT).show()
                            return@setOnClickListener
                        }
                        launchOnDisplay(activity, app, targetId)
                            .onSuccess {
                                val msg = "已向 D$targetId 发起启动：${app.label}"
                                statusText.text = msg
                                Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
                            }
                            .onFailure { err ->
                                val msg = "车机阻止了跨屏启动：${err.message ?: err.javaClass.simpleName}"
                                statusText.text = msg
                                Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()
                            }
                    }
                }
                val iconView = ImageView(activity).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    if (app.icon != null) setImageDrawable(app.icon)
                }
                row.addView(iconView, LinearLayout.LayoutParams(dp(34), dp(34)).apply { marginEnd = dp(12) })
                val meta = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(TextView(activity).apply {
                        text = app.label
                        maxLines = 1
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                        setTypeface(Typeface.DEFAULT, Typeface.BOLD)
                        setTextColor(Color.parseColor("#F2F2F4"))
                    })
                    addView(TextView(activity).apply {
                        text = app.packageName
                        maxLines = 1
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                        setTextColor(Color.parseColor("#66FFFFFF"))
                    })
                }
                row.addView(meta, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(10) })
                row.addView(TextView(activity).apply {
                    text = "投送"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setTypeface(Typeface.DEFAULT, Typeface.BOLD)
                    setTextColor(Color.parseColor("#141518"))
                    setPadding(dp(12), dp(5), dp(12), dp(5))
                    background = rect(dpf(14f), Color.parseColor("#EDEDEF"), Color.TRANSPARENT, 0)
                })
                appContainer.addView(row, LinearLayout.LayoutParams(-1, -2).apply {
                    if (idx < filtered.lastIndex) bottomMargin = dp(8)
                })
            }
        }

        fun reload() {
            displays = listSecondaryDisplays(activity)
            renderDisplays()
            statusText.text = "正在加载已安装应用…"
            Thread({
                val apps = listLaunchableApps(activity)
                activity.runOnUiThread {
                    if (!dialog.isShowing || activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                    allApps = apps
                    statusText.text = "发现 ${displays.size} 块副屏 · ${apps.size} 个应用"
                    renderApps(searchInput.text?.toString().orEmpty())
                }
            }, "zeekr-secondary-cast-apps").apply {
                isDaemon = true
                start()
            }
        }

        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(activity).apply {
                text = "副屏应用投送"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                setTypeface(Typeface.DEFAULT, Typeface.BOLD)
                setTextColor(Color.parseColor("#F5F5F7"))
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(pillButton(activity, "刷新", dp, dpf) { reload() }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
            addView(pillButton(activity, "关闭", dp, dpf) { dialog.dismiss() })
        }
        panel.addView(header, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        panel.addView(View(activity).apply { setBackgroundColor(Color.parseColor("#12FFFFFF")) },
            LinearLayout.LayoutParams(-1, dp(1).coerceAtLeast(1)).apply { bottomMargin = dp(12) })

        panel.addView(TextView(activity).apply {
            text = "目标副屏"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor("#80FFFFFF"))
        }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
        panel.addView(displayRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        panel.addView(searchInput, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                renderApps(s?.toString().orEmpty())
            }
        })

        val scroll = ScrollView(activity).apply { addView(appContainer) }
        panel.addView(scroll, LinearLayout.LayoutParams(-1, maxListH).apply { bottomMargin = dp(10) })
        panel.addView(statusText, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(4) })
        panel.addView(TextView(activity).apply {
            text = "需车机系统允许跨屏启动；部分受保护应用可能会被拦截"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(Color.parseColor("#4DFFFFFF"))
        }, LinearLayout.LayoutParams(-1, -2))

        root.addView(panel, FrameLayout.LayoutParams(panelW, -2).apply { gravity = Gravity.CENTER })
        dialog.setContentView(root, ViewGroup.LayoutParams(-1, -1))
        dialog.show()
        reload()
    }

    @Suppress("DEPRECATION")
    private fun displaySize(display: Display): Pair<Int, Int> {
        val mode = runCatching { display.mode }.getOrNull()
        if (mode != null && mode.physicalWidth > 0 && mode.physicalHeight > 0) {
            return mode.physicalWidth to mode.physicalHeight
        }
        val metrics = DisplayMetrics()
        runCatching { display.getRealMetrics(metrics) }
        return metrics.widthPixels to metrics.heightPixels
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
