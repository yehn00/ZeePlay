package com.shilapi.xcertplay

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * Restrained OEM monochrome Style B widgets for the Zeekr edition settings screen,
 * matching [CarPlayQuickPanel]'s surface, border, pill, and thin-stroke icon language.
 */
internal object ZeekrSettingsStyleB {
    /** Marker tag so DiPlayActivity's card spacing/button-height normalizer leaves Style B internals intact. */
    const val TAG_KEEP_LAYOUT = "zeekr_style_b_keep"

    private data class Tokens(
        val cardSurface: Int,
        val cardBorder: Int,
        val primaryFill: Int,
        val primaryText: Int,
        val secondaryFill: Int,
        val secondaryBorder: Int,
        val secondaryText: Int,
        val trackFill: Int,
        val trackBorder: Int,
        val inactiveSegmentText: Int,
        val titleText: Int,
        val subtitleText: Int,
        val activeSubText: Int,
        val statusPillFill: Int,
        val statusPillText: Int,
        val activeStatusPillFill: Int,
        val activeStatusPillText: Int,
        val iconInactive: Int,
        val iconActive: Int,
        val ripple: Int,
        val focusRing: Int,
    )

    private val DARK = Tokens(
        cardSurface = Color.parseColor("#17181B"),
        cardBorder = Color.parseColor("#1FFFFFFF"),
        primaryFill = Color.parseColor("#EDEDEF"),
        primaryText = Color.parseColor("#141518"),
        secondaryFill = Color.parseColor("#222429"),
        secondaryBorder = Color.parseColor("#2E3138"),
        secondaryText = Color.parseColor("#ECECEF"),
        trackFill = Color.parseColor("#101114"),
        trackBorder = Color.parseColor("#1AFFFFFF"),
        inactiveSegmentText = Color.parseColor("#99FFFFFF"),
        titleText = Color.parseColor("#F2F2F4"),
        subtitleText = Color.parseColor("#7A7D85"),
        activeSubText = Color.parseColor("#9E141518"),
        statusPillFill = Color.parseColor("#14FFFFFF"),
        statusPillText = Color.parseColor("#B5B8C0"),
        activeStatusPillFill = Color.parseColor("#1A141518"),
        activeStatusPillText = Color.parseColor("#141518"),
        iconInactive = Color.parseColor("#E6FFFFFF"),
        iconActive = Color.parseColor("#141518"),
        ripple = Color.parseColor("#24FFFFFF"),
        focusRing = Color.parseColor("#F08A43"),
    )

    private val LIGHT = Tokens(
        cardSurface = Color.parseColor("#F8F8F9"),
        cardBorder = Color.parseColor("#1A191B1F"),
        primaryFill = Color.parseColor("#1A1C20"),
        primaryText = Color.parseColor("#FFFFFF"),
        secondaryFill = Color.parseColor("#EAEBED"),
        secondaryBorder = Color.parseColor("#D5D7DC"),
        secondaryText = Color.parseColor("#191B1F"),
        trackFill = Color.parseColor("#E6E7EA"),
        trackBorder = Color.parseColor("#14191B1F"),
        inactiveSegmentText = Color.parseColor("#8A191B1F"),
        titleText = Color.parseColor("#191B1F"),
        subtitleText = Color.parseColor("#676B73"),
        activeSubText = Color.parseColor("#B8FFFFFF"),
        statusPillFill = Color.parseColor("#12191B1F"),
        statusPillText = Color.parseColor("#4D5159"),
        activeStatusPillFill = Color.parseColor("#24FFFFFF"),
        activeStatusPillText = Color.parseColor("#FFFFFF"),
        iconInactive = Color.parseColor("#191B1F"),
        iconActive = Color.parseColor("#FFFFFF"),
        ripple = Color.parseColor("#18191B1F"),
        focusRing = Color.parseColor("#DA681C"),
    )

    private fun tokens(isLight: Boolean) = if (isLight) LIGHT else DARK

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).roundToInt()

    private fun strokePx(context: Context): Int = maxOf(1, dp(context, 1))

    private fun focusRing(context: Context, t: Tokens, radiusDp: Float): StateListDrawable =
        StateListDrawable().apply {
            addState(
                intArrayOf(android.R.attr.state_focused),
                GradientDrawable().apply {
                    setColor(Color.TRANSPARENT)
                    cornerRadius = radiusDp * context.resources.displayMetrics.density
                    setStroke(dp(context, 3), t.focusRing)
                },
            )
        }

    fun cardBackground(context: Context, isLight: Boolean, radiusDp: Float = 18f): GradientDrawable {
        val t = tokens(isLight)
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusDp * context.resources.displayMetrics.density
            setColor(t.cardSurface)
            setStroke(strokePx(context), t.cardBorder)
        }
    }

    fun pillBackground(
        context: Context,
        primary: Boolean,
        isLight: Boolean,
        radiusDp: Float = 14f,
    ): RippleDrawable {
        val t = tokens(isLight)
        val radiusPx = radiusDp * context.resources.displayMetrics.density
        val bgShape = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            if (primary) {
                setColor(t.primaryFill)
            } else {
                setColor(t.secondaryFill)
                setStroke(strokePx(context), t.secondaryBorder)
            }
        }
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(Color.WHITE)
        }
        return RippleDrawable(ColorStateList.valueOf(t.ripple), bgShape, mask)
    }

    fun primaryTextColor(isLight: Boolean): Int = tokens(isLight).primaryText
    fun secondaryTextColor(isLight: Boolean): Int = tokens(isLight).secondaryText

    data class PillAction(
        val title: String,
        val primary: Boolean = false,
        val enabled: Boolean = true,
        val onClick: () -> Unit,
    )

    fun actionPillRow(
        context: Context,
        actions: List<PillAction>,
        isLight: Boolean,
        heightDp: Int = 48,
        gapDp: Int = 10,
    ): LinearLayout {
        val t = tokens(isLight)
        return LinearLayout(context).apply {
            tag = TAG_KEEP_LAYOUT
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            actions.forEachIndexed { index, action ->
                val pill = TextView(context).apply {
                    text = action.title
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    typeface = Typeface.create("sans-serif-medium", if (action.primary) Typeface.BOLD else Typeface.NORMAL)
                    setTextColor(if (action.primary) t.primaryText else t.secondaryText)
                    gravity = Gravity.CENTER
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    includeFontPadding = false
                    setPadding(dp(context, 16), 0, dp(context, 16), 0)
                    minHeight = dp(context, heightDp)
                    background = pillBackground(context, action.primary, isLight, radiusDp = 14f)
                    foreground = focusRing(context, t, 14f)
                    isClickable = action.enabled
                    isFocusable = action.enabled
                    isEnabled = action.enabled
                    alpha = if (action.enabled) 1f else 0.48f
                    setOnClickListener { action.onClick() }
                }
                addView(
                    pill,
                    LinearLayout.LayoutParams(0, dp(context, heightDp), 1f).apply {
                        if (index < actions.lastIndex) marginEnd = dp(context, gapDp)
                    },
                )
            }
        }
    }

    /**
     * Recessed segmented pill control for compact 2–4 option settings.
     * Switches immediately on tap and invokes [onSelected] only when selection changes.
     */
    fun segmentedChoice(
        context: Context,
        title: String,
        options: List<String>,
        selectedIndex: Int,
        isLight: Boolean,
        enabled: Boolean = true,
        onSelected: (Int) -> Unit,
    ): LinearLayout {
        val t = tokens(isLight)
        val density = context.resources.displayMetrics.density
        var current = selectedIndex.coerceIn(0, (options.size - 1).coerceAtLeast(0))

        val container = LinearLayout(context).apply {
            tag = TAG_KEEP_LAYOUT
            orientation = LinearLayout.VERTICAL
        }

        val header = TextView(context).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(t.titleText)
            setPadding(0, 0, 0, dp(context, 8))
        }
        container.addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val track = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val pad = dp(context, 4)
            setPadding(pad, pad, pad, pad)
            alpha = if (enabled) 1f else 0.48f
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 14f * density
                setColor(t.trackFill)
                setStroke(strokePx(context), t.trackBorder)
            }
        }

        val segmentViews = mutableListOf<TextView>()
        fun renderSegments() {
            segmentViews.forEachIndexed { idx, view ->
                val active = idx == current
                view.setTextColor(if (active) t.primaryText else t.inactiveSegmentText)
                view.typeface = Typeface.create("sans-serif-medium", if (active) Typeface.BOLD else Typeface.NORMAL)
                view.isSelected = active
                val segShape = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 10f * density
                    setColor(if (active) t.primaryFill else Color.TRANSPARENT)
                }
                val mask = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 10f * density
                    setColor(Color.WHITE)
                }
                view.background = RippleDrawable(ColorStateList.valueOf(t.ripple), segShape, mask)
            }
        }

        options.forEachIndexed { idx, label ->
            val seg = TextView(context).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
                setPadding(dp(context, 10), 0, dp(context, 10), 0)
                minHeight = dp(context, 42)
                isClickable = enabled
                isFocusable = enabled
                isEnabled = enabled
                foreground = focusRing(context, t, 10f)
                setOnClickListener {
                    if (idx == current) return@setOnClickListener
                    current = idx
                    renderSegments()
                    onSelected(idx)
                }
            }
            segmentViews += seg
            track.addView(
                seg,
                LinearLayout.LayoutParams(0, dp(context, 42), 1f).apply {
                    if (idx < options.lastIndex) marginEnd = dp(context, 2)
                },
            )
        }
        renderSegments()
        container.addView(track, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return container
    }

    enum class ExtensionIcon {
        PERF, CAST, BLINDSPOT, CINEMA, MEGAPHONE, EQ
    }

    data class ExtensionTile(
        val icon: ExtensionIcon,
        val title: String,
        val subtitle: String,
        val statusText: String? = null,
        val active: Boolean = false,
        val onClick: () -> Unit,
    )

    fun extensionTileGrid(
        context: Context,
        tiles: List<ExtensionTile>,
        isLight: Boolean,
        gapDp: Int = 10,
    ): LinearLayout {
        val t = tokens(isLight)
        val density = context.resources.displayMetrics.density
        val grid = LinearLayout(context).apply {
            tag = TAG_KEEP_LAYOUT
            orientation = LinearLayout.VERTICAL
        }

        fun buildTile(item: ExtensionTile): View {
            val active = item.active
            val tileShape = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 16f * density
                if (active) {
                    setColor(t.primaryFill)
                } else {
                    setColor(t.cardSurface)
                    setStroke(strokePx(context), t.cardBorder)
                }
            }
            val mask = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 16f * density
                setColor(Color.WHITE)
            }
            return LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(context, 16), dp(context, 14), dp(context, 16), dp(context, 14))
                minimumHeight = dp(context, 92)
                isClickable = true
                isFocusable = true
                background = RippleDrawable(ColorStateList.valueOf(t.ripple), tileShape, mask)
                foreground = focusRing(context, t, 16f)
                setOnClickListener { item.onClick() }

                val topRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                topRow.addView(
                    LineIconView(context, item.icon).apply {
                        setTint(if (active) t.iconActive else t.iconInactive)
                    },
                    LinearLayout.LayoutParams(dp(context, 20), dp(context, 20)),
                )
                topRow.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
                if (!item.statusText.isNullOrBlank()) {
                    topRow.addView(
                        TextView(context).apply {
                            text = item.statusText
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                            typeface = Typeface.create("sans-serif-medium", if (active) Typeface.BOLD else Typeface.NORMAL)
                            setTextColor(if (active) t.activeStatusPillText else t.statusPillText)
                            includeFontPadding = false
                            maxLines = 1
                            setPadding(dp(context, 8), dp(context, 3), dp(context, 8), dp(context, 3))
                            background = GradientDrawable().apply {
                                shape = GradientDrawable.RECTANGLE
                                cornerRadius = 10f * density
                                setColor(if (active) t.activeStatusPillFill else t.statusPillFill)
                            }
                        },
                    )
                }
                addView(
                    topRow,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = dp(context, 12)
                    },
                )

                addView(
                    TextView(context).apply {
                        text = item.title
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                        setTextColor(if (active) t.primaryText else t.titleText)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        includeFontPadding = false
                    },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = dp(context, 3)
                    },
                )

                addView(
                    TextView(context).apply {
                        text = item.subtitle
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        setTextColor(if (active) t.activeSubText else t.subtitleText)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        includeFontPadding = false
                    },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
                )
            }
        }

        val rows = tiles.chunked(2)
        rows.forEachIndexed { rowIdx, pair ->
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            row.addView(
                buildTile(pair[0]),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                    marginEnd = dp(context, gapDp)
                },
            )
            if (pair.size > 1) {
                row.addView(
                    buildTile(pair[1]),
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f),
                )
            } else {
                row.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
            }
            grid.addView(
                row,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (rowIdx < rows.lastIndex) bottomMargin = dp(context, gapDp)
                },
            )
        }
        return grid
    }

    /** Crisp thin-stroke monochrome Canvas line icons matching [CarPlayQuickPanel.TileIconView]. */
    private class LineIconView(context: Context, private val icon: ExtensionIcon) : View(context) {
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
                ExtensionIcon.PERF -> {
                    canvas.drawArc(RectF(3.5f * u, 5 * u, 20.5f * u, 22 * u), 160f, 220f, false, paint)
                    canvas.drawLine(12 * u, 13.5f * u, 16.5f * u, 8.5f * u, paint)
                    paint.style = Paint.Style.FILL
                    canvas.drawCircle(12 * u, 13.5f * u, 1.5f * u, paint)
                    paint.style = Paint.Style.STROKE
                }
                ExtensionIcon.CAST -> {
                    canvas.drawRoundRect(RectF(3 * u, 4.5f * u, 21 * u, 17.5f * u), 2 * u, 2 * u, paint)
                    canvas.drawLine(8.5f * u, 20.5f * u, 15.5f * u, 20.5f * u, paint)
                    canvas.drawLine(12 * u, 17.5f * u, 12 * u, 20.5f * u, paint)
                }
                ExtensionIcon.BLINDSPOT -> {
                    val eye = Path().apply {
                        moveTo(2.5f * u, 12 * u)
                        quadTo(12 * u, 4.5f * u, 21.5f * u, 12 * u)
                        quadTo(12 * u, 19.5f * u, 2.5f * u, 12 * u)
                        close()
                    }
                    canvas.drawPath(eye, paint)
                    canvas.drawCircle(12 * u, 12 * u, 2.8f * u, paint)
                }
                ExtensionIcon.CINEMA -> {
                    canvas.drawRoundRect(RectF(3 * u, 5 * u, 21 * u, 19 * u), 2.5f * u, 2.5f * u, paint)
                    val play = Path().apply {
                        moveTo(10 * u, 9 * u)
                        lineTo(15.5f * u, 12 * u)
                        lineTo(10 * u, 15 * u)
                        close()
                    }
                    canvas.drawPath(play, paint)
                }
                ExtensionIcon.MEGAPHONE -> {
                    val cone = Path().apply {
                        moveTo(4 * u, 10 * u)
                        lineTo(9 * u, 10 * u)
                        lineTo(15.5f * u, 6 * u)
                        lineTo(15.5f * u, 18 * u)
                        lineTo(9 * u, 14 * u)
                        lineTo(4 * u, 14 * u)
                        close()
                    }
                    canvas.drawPath(cone, paint)
                    canvas.drawArc(RectF(16.5f * u, 9 * u, 20.5f * u, 15 * u), -55f, 110f, false, paint)
                }
                ExtensionIcon.EQ -> {
                    canvas.drawLine(5 * u, 7 * u, 19 * u, 7 * u, paint)
                    canvas.drawLine(5 * u, 12 * u, 19 * u, 12 * u, paint)
                    canvas.drawLine(5 * u, 17 * u, 19 * u, 17 * u, paint)
                    paint.style = Paint.Style.FILL
                    canvas.drawCircle(9 * u, 7 * u, 1.8f * u, paint)
                    canvas.drawCircle(15.5f * u, 12 * u, 1.8f * u, paint)
                    canvas.drawCircle(11 * u, 17 * u, 1.8f * u, paint)
                    paint.style = Paint.Style.STROKE
                }
            }
        }
    }
}
