/*
 * ZeePlay — Zeekr adaptation. GPLv3 (see LICENSE).
 *
 * Compact turn tile for the windshield HUD: a large maneuver arrow with the distance and the road
 * under it, drawn light on black (black emits no light on the projector) so it fits the small square
 * the HUD leaves free next to the car's own widgets. Fed by the same iAP2 guidance as the cluster
 * turn card; nothing is streamed from the iPhone for this mode.
 */
package com.shilapi.xcertplay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.text.format.DateFormat
import android.view.MotionEvent
import android.view.View
import androidx.core.content.ContextCompat
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.hud.ClusterTurnGuidance

internal class HudTurnTileView(context: Context) : View(context) {
    // Coordinates are normalized to the tile, so the saved placement works at any HUD size.
    private val stock = listOf(PointF(.50f, .31f), PointF(.50f, .74f), PointF(.50f, .92f), PointF(.50f, .58f))
    var positions: List<PointF>? = null
        set(value) { field = value; invalidate() }
    var editPositions = false
    private var dragged = -1
    private val etaFormat = DateFormat.getTimeFormat(context)
    private var guidance: ClusterTurnGuidance? = null
    private var glyph: Drawable? = null
    private var glyphTag = -1

    private val distancePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }
    private val roadPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(205, 228, 255)
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }
    private val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(10, 132, 255) }
    private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }

    private var arrivalEpochSeconds: Long? = null

    fun setGuidance(next: ClusterTurnGuidance?) {
        if (next == guidance) return
        guidance = next
        arrivalEpochSeconds = next?.arrivalEpochSeconds ?: next?.remainingSeconds?.takeIf { it >= 0 }
            ?.let { System.currentTimeMillis() / 1000 + it }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val next = guidance ?: return
        val side = minOf(width, height).toFloat()
        if (side <= 0f) return
        val left = (width - side) / 2f
        val top = (height - side) / 2f
        val points = positions ?: stock
        fun x(index: Int) = left + side * points[index].x
        fun y(index: Int) = top + side * points[index].y

        if (next.icon != 0) {
            val g = side * 0.58f
            drawGlyph(canvas, next, x(0) - g / 2f, y(0) - g / 2f, g)
        }
        fun drawLabel(text: String, index: Int, size: Float, paint: Paint) {
            paint.textSize = side * size
            val halfWidth = minOf(points[index].x, 1f - points[index].x) * side
            canvas.drawText(ellipsize(text, halfWidth * 2f, paint), x(index),
                y(index) - (paint.ascent() + paint.descent()) / 2f, paint)
        }
        drawLabel(distanceLabel(next.distanceMeters), 1, .21f, distancePaint)
        val road = roadLabel(next)
        if (road.isNotEmpty()) drawLabel(road, 2, .115f, roadPaint)
        if (positions != null || editPositions) {
            arrivalEpochSeconds?.let {
                drawLabel(etaFormat.format(java.util.Date(it * 1000)), 3, .10f, roadPaint)
            }
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!editPositions) return super.onTouchEvent(event)
        val side = minOf(width, height).toFloat()
        if (side <= 0) return false
        val x = (event.x - (width - side) / 2) / side
        val y = (event.y - (height - side) / 2) / side
        val points = positions ?: stock
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragged = points.indices.minBy { index ->
                    val dx = x - points[index].x
                    val dy = y - points[index].y
                    dx * dx + dy * dy
                }
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> if (dragged in points.indices) {
                val edge = if (dragged == 0) .29f else .10f
                val margin = if (dragged == 0) .29f else .07f
                positions = points.toMutableList().also {
                    it[dragged] = PointF(x.coerceIn(edge, 1f - edge), y.coerceIn(margin, 1f - margin))
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragged = -1
                parent?.requestDisallowInterceptTouchEvent(false)
                if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
            }
        }
        return true
    }

    override fun performClick(): Boolean { super.performClick(); return true }

    private fun drawGlyph(canvas: Canvas, next: ClusterTurnGuidance, left: Float, top: Float, side: Float) {
        val resId = glyphRes(next.icon)
        if (resId != glyphTag) {
            glyph = ContextCompat.getDrawable(context, resId)?.mutate()?.apply { setTint(Color.WHITE) }
            glyphTag = resId
        }
        glyph?.setBounds(left.toInt(), top.toInt(), (left + side).toInt(), (top + side).toInt())
        glyph?.draw(canvas)
        val exit = next.roundaboutExit.takeIf { it in 1..9 } ?: return
        val d = side * 0.36f
        val cx = left + side - d / 2f
        val cy = top + side - d / 2f
        canvas.drawCircle(cx, cy, d / 2f, badgePaint)
        badgeTextPaint.textSize = d * 0.62f
        canvas.drawText(exit.toString(), cx, cy - (badgeTextPaint.descent() + badgeTextPaint.ascent()) / 2f, badgeTextPaint)
    }

    // Same AMap NEW_ICON vocabulary and labels as ClusterTurnCardView; kept local so the cluster card
    // (which already works on the car) is not touched.
    private fun glyphRes(icon: Int): Int = when (icon) {
        2 -> R.drawable.ic_turn_card_turn_left
        3 -> R.drawable.ic_turn_card_turn_right
        4 -> R.drawable.ic_turn_card_turn_slight_left
        5 -> R.drawable.ic_turn_card_turn_slight_right
        6 -> R.drawable.ic_turn_card_turn_sharp_left
        7 -> R.drawable.ic_turn_card_turn_sharp_right
        8 -> R.drawable.ic_turn_card_u_turn_left
        19 -> R.drawable.ic_turn_card_u_turn_right
        11, 12, 17, 18 -> R.drawable.ic_turn_card_roundabout_right
        15 -> R.drawable.ic_turn_card_sports_score
        else -> R.drawable.ic_turn_card_straight
    }

    private fun distanceLabel(meters: Int): String = when {
        meters <= 20 -> context.getString(R.string.turn_card_now)
        meters < 1000 -> context.getString(R.string.turn_card_distance_m, meters)
        else -> context.getString(R.string.turn_card_distance_km, meters / 100 / 10f)
    }

    private fun roadLabel(next: ClusterTurnGuidance): String =
        if (next.roundaboutExit in 1..9) context.getString(R.string.turn_card_exit, next.roundaboutExit) else next.road

    private fun ellipsize(text: String, maxWidth: Float, paint: Paint): String {
        if (paint.measureText(text) <= maxWidth) return text
        val ellipsis = "…"
        var end = text.length
        while (end > 0 && paint.measureText(text.take(end) + ellipsis) > maxWidth) end--
        return if (end == 0) ellipsis else text.take(end) + ellipsis
    }
}
