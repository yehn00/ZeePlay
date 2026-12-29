package com.shilapi.xcertplay

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Restrained monochrome scrollable quick-control sheet shown on three-finger swipe down inside
 * CarPlay (Zeekr edition). Uses a 3-column grid (3x3 primary tiles + scrollable 4th row for
 * reconnect / diagnostics / exit) while keeping swipe-up dismissal scoped to the header/handle.
 */
internal object CarPlayQuickPanel {
    data class State(
        val statusSummary: String,
        val sidePanelAvailable: Boolean,
        val sidePanelShown: Boolean,
        val hudEnabled: Boolean,
        val nightModeLabel: String,
        val nightActive: Boolean,
        val eqEnabled: Boolean,
        val eqLabel: String,
        val surroundLabel: String,
        val surroundActive: Boolean,
        val blindSpotEnabled: Boolean,
    )

    interface Actions {
        fun onDismiss()
        fun onOpenFullSettings()
        fun onGoHome()
        fun onToggleSidePanel()
        fun onToggleHud(): Boolean
        fun onCycleNightMode(): Pair<String, Boolean>
        fun onToggleEq(): Pair<Boolean, String>
        fun onCycleSurround(): Pair<String, Boolean>
        fun onOpenPerformanceTest()
        fun onOpenSecondaryCast()
        fun onToggleBlindSpot(): Boolean
        fun onReconnect()
        fun onExit()
    }

    private enum class Icon {
        HOME, SPLIT, HUD, MOON, EQ, SURROUND, PERF, CAST, BLINDSPOT, RECONNECT, QR, POWER, COFFEE
    }

    fun show(activity: Activity, initialState: State, actions: Actions): Dialog? {
        if (activity.isFinishing || activity.isDestroyed) return null
        val d = activity.resources.displayMetrics.density
        val dm = activity.resources.displayMetrics
        fun dp(v: Int): Int = (v * d).toInt()
        fun dpf(v: Float): Float = v * d

        val dialog = Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar_Fullscreen)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        fun dismissCleanly() {
            if (dialog.isShowing) dialog.dismiss()
            actions.onDismiss()
        }

        val root = FrameLayout(activity).apply {
            setBackgroundColor(Color.parseColor("#8A050608"))
            setOnClickListener { dismissCleanly() }
        }

        val panelW = minOf(dp(640), (dm.widthPixels - dp(32)).coerceAtLeast(dp(320)))

        val panel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(10), dp(22), dp(18))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpf(24f)
                setColor(Color.parseColor("#EB17181B"))
                setStroke(dp(1).coerceAtLeast(1), Color.parseColor("#1FFFFFFF"))
            }
            elevation = dpf(18f)
            isClickable = true
        }

        // Scope swipe-up dismissal to the top handle + header zone so inner grid scrolling works cleanly.
        val dismissZone = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        var dragStartY = 0f
        dismissZone.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> { dragStartY = ev.rawY; false }
                MotionEvent.ACTION_UP -> {
                    if (dragStartY - ev.rawY > dp(48)) { dismissCleanly(); true } else false
                }
                else -> false
            }
        }

        // Drag handle bar
        dismissZone.addView(View(activity).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpf(3f)
                setColor(Color.parseColor("#38FFFFFF"))
            }
        }, LinearLayout.LayoutParams(dp(44), dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dp(2)
            bottomMargin = dp(14)
        })

        // Header row: green live dot + "iPhone" + summary, right "设置" pill
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(View(activity).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#30D158"))
            }
        }, LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(8) })
        header.addView(TextView(activity).apply {
            text = "iPhone"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(Color.parseColor("#F5F5F7"))
        }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(10) })
        header.addView(TextView(activity).apply {
            text = initialState.statusSummary
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.parseColor("#73FFFFFF"))
            maxLines = 1
        }, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(TextView(activity).apply {
            text = "设置"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(Color.parseColor("#D9FFFFFF"))
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(7), dp(18), dp(7))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpf(18f)
                setColor(Color.parseColor("#14FFFFFF"))
            }
            setOnClickListener {
                if (dialog.isShowing) dialog.dismiss()
                actions.onOpenFullSettings()
            }
        })
        dismissZone.addView(header, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        panel.addView(dismissZone, LinearLayout.LayoutParams(-1, -2))

        // Hairline divider
        panel.addView(View(activity).apply {
            setBackgroundColor(Color.parseColor("#12FFFFFF"))
        }, LinearLayout.LayoutParams(-1, dp(1).coerceAtLeast(1)).apply { bottomMargin = dp(12) })

        fun buildTile(
            icon: Icon,
            title: String,
            subtitle: String,
            active: Boolean,
            danger: Boolean = false,
            onClick: (tile: View, iconView: TileIconView, titleView: TextView, subView: TextView, dotView: View) -> Unit,
        ): View {
            val tile = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                isClickable = true
                isFocusable = true
            }
            val topRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val iconView = TileIconView(activity, icon)
            val dotView = View(activity).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor("#40141518"))
                }
            }
            topRow.addView(iconView, LinearLayout.LayoutParams(dp(20), dp(20)))
            topRow.addView(View(activity), LinearLayout.LayoutParams(0, 1, 1f))
            topRow.addView(dotView, LinearLayout.LayoutParams(dp(5), dp(5)))
            tile.addView(topRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })

            val titleView = TextView(activity).apply {
                text = title
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTypeface(Typeface.DEFAULT, Typeface.BOLD)
                maxLines = 1
            }
            val subView = TextView(activity).apply {
                text = subtitle
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                maxLines = 1
            }
            tile.addView(titleView, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(2) })
            tile.addView(subView, LinearLayout.LayoutParams(-1, -2))

            fun applyVisual(isActive: Boolean) {
                tile.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dpf(14f)
                    if (isActive) {
                        setColor(Color.parseColor("#EDEDEF"))
                    } else {
                        setColor(Color.parseColor("#12FFFFFF"))
                        setStroke(dp(1).coerceAtLeast(1), Color.parseColor("#12FFFFFF"))
                    }
                }
                val fg = when {
                    isActive -> Color.parseColor("#141518")
                    danger -> Color.parseColor("#FF7B72")
                    else -> Color.parseColor("#F2F2F4")
                }
                val fgSub = if (isActive) Color.parseColor("#9E141518") else Color.parseColor("#66FFFFFF")
                val ic = when {
                    isActive -> Color.parseColor("#141518")
                    danger -> Color.parseColor("#FF7B72")
                    else -> Color.parseColor("#E6FFFFFF")
                }
                titleView.setTextColor(fg)
                subView.setTextColor(fgSub)
                iconView.setTint(ic)
                dotView.visibility = if (isActive) View.VISIBLE else View.INVISIBLE
            }
            applyVisual(active)
            tile.tag = ::applyVisual
            tile.setOnClickListener { onClick(tile, iconView, titleView, subView, dotView) }
            return tile
        }

        @Suppress("UNCHECKED_CAST")
        fun refreshTile(tile: View, active: Boolean) {
            (tile.tag as? (Boolean) -> Unit)?.invoke(active)
        }

        var hudState = initialState.hudEnabled
        var blindSpotState = initialState.blindSpotEnabled
        val tileGap = dp(10)
        val tileH = dp(82)

        fun addTile(row: LinearLayout, view: View, isLast: Boolean) {
            row.addView(view, LinearLayout.LayoutParams(0, tileH, 1f).apply {
                if (!isLast) marginEnd = tileGap
            })
        }

        val grid = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }

        // Row 1: 车机桌面 · 分屏侧栏 · HUD 投屏
        val row1 = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        addTile(row1, buildTile(Icon.HOME, "车机桌面", "后台保持", false) { _, _, _, _, _ ->
            dismissCleanly()
            actions.onGoHome()
        }, false)
        addTile(
            row1,
            buildTile(
                Icon.SPLIT,
                "分屏侧栏",
                if (!initialState.sidePanelAvailable) "全屏" else if (initialState.sidePanelShown) "侧栏" else "全屏",
                initialState.sidePanelShown,
            ) { _, _, _, _, _ ->
                if (initialState.sidePanelAvailable) {
                    dismissCleanly()
                    actions.onToggleSidePanel()
                }
            },
            false,
        )
        addTile(row1, buildTile(Icon.HUD, "HUD 投屏", if (hudState) "已开启" else "已关闭", hudState) { tile, _, _, sub, _ ->
            hudState = actions.onToggleHud()
            sub.text = if (hudState) "已开启" else "已关闭"
            refreshTile(tile, hudState)
        }, true)

        // Row 2: 夜间模式 · 音效 EQ · 环绕上混
        val row2 = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        addTile(row2, buildTile(Icon.MOON, "夜间模式", initialState.nightModeLabel, initialState.nightActive) { tile, _, _, sub, _ ->
            val (label, active) = actions.onCycleNightMode()
            sub.text = label
            refreshTile(tile, active)
        }, false)
        addTile(row2, buildTile(Icon.EQ, "音效 EQ", initialState.eqLabel, initialState.eqEnabled) { tile, _, _, sub, _ ->
            val (active, label) = actions.onToggleEq()
            sub.text = label
            refreshTile(tile, active)
        }, false)
        addTile(row2, buildTile(Icon.SURROUND, "环绕上混", initialState.surroundLabel, initialState.surroundActive) { tile, _, _, sub, _ ->
            val (label, active) = actions.onCycleSurround()
            sub.text = label
            refreshTile(tile, active)
        }, true)

        // Row 3: 性能测试 · 副屏投屏 · 转向补盲
        val row3 = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        addTile(row3, buildTile(Icon.PERF, "性能测试", "计时战报", false) { _, _, _, _, _ ->
            dismissCleanly()
            actions.onOpenPerformanceTest()
        }, false)
        addTile(row3, buildTile(Icon.CAST, "副屏投屏", "后排/副驾", false) { _, _, _, _, _ ->
            dismissCleanly()
            actions.onOpenSecondaryCast()
        }, false)
        addTile(row3, buildTile(Icon.BLINDSPOT, "转向补盲", if (blindSpotState) "已开启" else "已关闭", blindSpotState) { tile, _, _, sub, _ ->
            blindSpotState = actions.onToggleBlindSpot()
            sub.text = if (blindSpotState) "已开启" else "已关闭"
            refreshTile(tile, blindSpotState)
        }, true)

        // Row 4 (pull down): 重连 · 诊断码 · 退出
        val row4 = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        addTile(row4, buildTile(Icon.RECONNECT, "重连", "轻触重启", false) { _, _, _, _, _ ->
            dismissCleanly()
            actions.onReconnect()
        }, false)
        addTile(row4, buildTile(Icon.QR, "诊断码", "导出状态", false) { _, _, _, _, _ ->
            showDiagnosticQr(activity)
        }, false)
        addTile(row4, buildTile(Icon.POWER, "退出", "断开连接", false, danger = true) { _, _, _, _, _ ->
            AlertDialog.Builder(activity)
                .setTitle("退出 ZeePlay")
                .setMessage("确认断开当前 CarPlay 连接并退出吗？")
                .setPositiveButton("退出") { _, _ ->
                    dismissCleanly()
                    actions.onExit()
                }
                .setNegativeButton("取消", null)
                .show()
        }, true)

        grid.addView(row1, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = tileGap })
        grid.addView(row2, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = tileGap })
        grid.addView(row3, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = tileGap })
        grid.addView(row4, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(4) })

        // Cap ScrollView height to show ~3 rows cleanly (with a hint of row 4 peeking) on car screens.
        val desiredVisible = tileH * 3 + tileGap * 2 + dp(26)
        val screenBudget = (dm.heightPixels - dp(210)).coerceAtLeast(tileH * 2)
        val scrollHeight = minOf(desiredVisible, screenBudget)

        val scroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = true
            isScrollbarFadingEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(grid, FrameLayout.LayoutParams(-1, -2))
        }
        panel.addView(scroll, LinearLayout.LayoutParams(-1, scrollHeight).apply { bottomMargin = dp(14) })

        // Footer row
        val footer = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val coffeeBtn = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(6), dp(14), dp(6))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpf(16f)
                setColor(Color.parseColor("#0EFFFFFF"))
                setStroke(dp(1).coerceAtLeast(1), Color.parseColor("#14FFFFFF"))
            }
            setOnClickListener { showCoffeeQr(activity) }
        }
        coffeeBtn.addView(TileIconView(activity, Icon.COFFEE).apply {
            setTint(Color.parseColor("#A6FFFFFF"))
        }, LinearLayout.LayoutParams(dp(15), dp(15)).apply { marginEnd = dp(6) })
        coffeeBtn.addView(TextView(activity).apply {
            text = "请喝咖啡"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor("#B3FFFFFF"))
        })
        footer.addView(coffeeBtn, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(14) })

        footer.addView(TextView(activity).apply {
            text = "向下滑动查看更多 · 顶部上滑收起"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(Color.parseColor("#47FFFFFF"))
            maxLines = 1
        }, LinearLayout.LayoutParams(0, -2, 1f))

        footer.addView(TextView(activity).apply {
            text = "返回 CarPlay"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(Color.parseColor("#F2F2F4"))
            setPadding(dp(16), dp(7), dp(16), dp(7))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpf(16f)
                setColor(Color.parseColor("#1FFFFFFF"))
            }
            setOnClickListener { dismissCleanly() }
        })
        panel.addView(footer, LinearLayout.LayoutParams(-1, -2))

        root.addView(panel, FrameLayout.LayoutParams(panelW, -2).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            topMargin = dp(28)
        })
        dialog.setContentView(root, ViewGroup.LayoutParams(-1, -1))
        dialog.setOnCancelListener { actions.onDismiss() }
        dialog.show()
        return dialog
    }

    private fun showCoffeeQr(activity: Activity) {
        Thread({
            val bitmap = runCatching {
                activity.assets.open("zeeplay-coffee-qr.png").use { BitmapFactory.decodeStream(it) }
            }.getOrNull()
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed || bitmap == null) return@runOnUiThread
                val d = activity.resources.displayMetrics.density
                val w = minOf((360 * d).toInt(), activity.resources.displayMetrics.widthPixels - (48 * d).toInt())
                    .coerceAtLeast((160 * d).toInt())
                val image = ImageView(activity).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    adjustViewBounds = true
                    setImageBitmap(bitmap)
                }
                val container = FrameLayout(activity).apply {
                    val p = (16 * d).toInt()
                    setPadding(p, p, p, p)
                    addView(image, FrameLayout.LayoutParams(w, -2, Gravity.CENTER))
                }
                val qrDialog = AlertDialog.Builder(activity).setView(container).show()
                qrDialog.setCanceledOnTouchOutside(true)
                image.setOnClickListener { qrDialog.dismiss() }
                container.setOnClickListener { qrDialog.dismiss() }
            }
        }, "quick-coffee-qr").start()
    }

    private fun showDiagnosticQr(activity: Activity) {
        runCatching {
            val snapshot = DiagnosticQrCodec.collect(activity.applicationContext)
            val encoded = DiagnosticQrCodec.encode(snapshot)
            val summary = DiagnosticQrCodec.formatHumanSummary(activity, snapshot)
            val d = activity.resources.displayMetrics.density
            fun dp(v: Int): Int = (v * d).toInt()
            val body = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(12), dp(20), dp(12))
                addView(TextView(activity).apply {
                    text = summary
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setTextColor(Color.parseColor("#E6E6EA"))
                    setTextIsSelectable(true)
                }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
                val side = dp(240)
                val qrBitmap = QrCodeRenderer.render(encoded.text, side)
                addView(ImageView(activity).apply {
                    setImageDrawable(BitmapDrawable(activity.resources, qrBitmap).apply {
                        setFilterBitmap(false)
                        setAntiAlias(false)
                    })
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    setBackgroundColor(Color.WHITE)
                    setPadding(dp(12), dp(12), dp(12), dp(12))
                }, LinearLayout.LayoutParams(side + dp(24), side + dp(24)).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                })
            }
            AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("显示诊断二维码")
                .setView(ScrollView(activity).apply { addView(body) })
                .setPositiveButton("关闭", null)
                .show()
        }
    }

    private class TileIconView(context: android.content.Context, private val icon: Icon) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = Color.WHITE
        }

        fun setTint(color: Int) {
            paint.color = color
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val s = minOf(width, height).toFloat()
            if (s <= 0f) return
            paint.strokeWidth = s * 0.085f
            val u = s / 24f

            when (icon) {
                Icon.HOME -> {
                    val path = Path().apply {
                        moveTo(3 * u, 11 * u); lineTo(12 * u, 3.5f * u); lineTo(21 * u, 11 * u)
                        moveTo(5.5f * u, 9.5f * u); lineTo(5.5f * u, 20 * u); lineTo(18.5f * u, 20 * u); lineTo(18.5f * u, 9.5f * u)
                    }
                    canvas.drawPath(path, paint)
                }
                Icon.SPLIT -> {
                    canvas.drawRoundRect(RectF(3 * u, 5 * u, 21 * u, 19 * u), 2.5f * u, 2.5f * u, paint)
                    canvas.drawLine(14 * u, 5 * u, 14 * u, 19 * u, paint)
                }
                Icon.HUD -> {
                    val path = Path().apply {
                        moveTo(12 * u, 3.5f * u); lineTo(19 * u, 20 * u); lineTo(12 * u, 16 * u); lineTo(5 * u, 20 * u); close()
                    }
                    canvas.drawPath(path, paint)
                }
                Icon.MOON -> {
                    val path = Path().apply {
                        val r = RectF(4.5f * u, 4 * u, 19.5f * u, 19 * u)
                        arcTo(r, -55f, 250f, false)
                        quadTo(12 * u, 14.5f * u, 16.2f * u, 5.8f * u)
                    }
                    canvas.drawPath(path, paint)
                }
                Icon.EQ -> {
                    canvas.drawLine(5 * u, 7 * u, 19 * u, 7 * u, paint)
                    canvas.drawLine(5 * u, 12 * u, 19 * u, 12 * u, paint)
                    canvas.drawLine(5 * u, 17 * u, 19 * u, 17 * u, paint)
                    paint.style = Paint.Style.FILL
                    canvas.drawCircle(9 * u, 7 * u, 1.8f * u, paint)
                    canvas.drawCircle(15.5f * u, 12 * u, 1.8f * u, paint)
                    canvas.drawCircle(11 * u, 17 * u, 1.8f * u, paint)
                    paint.style = Paint.Style.STROKE
                }
                Icon.SURROUND -> {
                    canvas.drawCircle(12 * u, 12 * u, 2.2f * u, paint)
                    canvas.drawArc(RectF(6.5f * u, 6.5f * u, 17.5f * u, 17.5f * u), -45f, 90f, false, paint)
                    canvas.drawArc(RectF(6.5f * u, 6.5f * u, 17.5f * u, 17.5f * u), 135f, 90f, false, paint)
                    canvas.drawArc(RectF(3 * u, 3 * u, 21 * u, 21 * u), -50f, 100f, false, paint)
                    canvas.drawArc(RectF(3 * u, 3 * u, 21 * u, 21 * u), 130f, 100f, false, paint)
                }
                Icon.PERF -> {
                    canvas.drawArc(RectF(3.5f * u, 5 * u, 20.5f * u, 22 * u), 160f, 220f, false, paint)
                    canvas.drawLine(12 * u, 13.5f * u, 16.5f * u, 8.5f * u, paint)
                    paint.style = Paint.Style.FILL
                    canvas.drawCircle(12 * u, 13.5f * u, 1.5f * u, paint)
                    paint.style = Paint.Style.STROKE
                }
                Icon.CAST -> {
                    canvas.drawRoundRect(RectF(3 * u, 4.5f * u, 21 * u, 17.5f * u), 2 * u, 2 * u, paint)
                    canvas.drawLine(8.5f * u, 20.5f * u, 15.5f * u, 20.5f * u, paint)
                    canvas.drawLine(12 * u, 17.5f * u, 12 * u, 20.5f * u, paint)
                }
                Icon.BLINDSPOT -> {
                    val eye = Path().apply {
                        moveTo(2.5f * u, 12 * u)
                        quadTo(12 * u, 4.5f * u, 21.5f * u, 12 * u)
                        quadTo(12 * u, 19.5f * u, 2.5f * u, 12 * u)
                        close()
                    }
                    canvas.drawPath(eye, paint)
                    canvas.drawCircle(12 * u, 12 * u, 2.8f * u, paint)
                }
                Icon.RECONNECT -> {
                    canvas.drawArc(RectF(4.5f * u, 4.5f * u, 19.5f * u, 19.5f * u), -35f, 290f, false, paint)
                    val path = Path().apply {
                        moveTo(15.5f * u, 4 * u); lineTo(19.2f * u, 7.6f * u); lineTo(14.5f * u, 8.6f * u)
                    }
                    canvas.drawPath(path, paint)
                }
                Icon.QR -> {
                    canvas.drawRoundRect(RectF(3.5f * u, 3.5f * u, 10 * u, 10 * u), u, u, paint)
                    canvas.drawRoundRect(RectF(14 * u, 3.5f * u, 20.5f * u, 10 * u), u, u, paint)
                    canvas.drawRoundRect(RectF(3.5f * u, 14 * u, 10 * u, 20.5f * u), u, u, paint)
                    paint.style = Paint.Style.FILL
                    canvas.drawRect(RectF(14.5f * u, 14.5f * u, 17.5f * u, 17.5f * u), paint)
                    canvas.drawRect(RectF(18 * u, 18 * u, 20.5f * u, 20.5f * u), paint)
                    paint.style = Paint.Style.STROKE
                }
                Icon.POWER -> {
                    canvas.drawArc(RectF(4.5f * u, 5.5f * u, 19.5f * u, 20.5f * u), -50f, 280f, false, paint)
                    canvas.drawLine(12 * u, 3 * u, 12 * u, 11.5f * u, paint)
                }
                Icon.COFFEE -> {
                    canvas.drawRoundRect(RectF(4.5f * u, 8 * u, 16 * u, 17.5f * u), 2 * u, 2 * u, paint)
                    canvas.drawArc(RectF(14.5f * u, 9.5f * u, 19.5f * u, 14.5f * u), -90f, 180f, false, paint)
                    canvas.drawLine(4 * u, 19.5f * u, 17 * u, 19.5f * u, paint)
                }
            }
        }
    }
}
