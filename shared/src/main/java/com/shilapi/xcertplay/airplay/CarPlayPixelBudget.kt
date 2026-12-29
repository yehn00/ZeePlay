package com.shilapi.xcertplay.airplay

import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Optional cap on the total pixels declared to the iPhone across the main screen and the
 * instrument cluster. The default tier keeps today's declared sizes untouched; a lower tier
 * shrinks both displays by the same linear factor so their balance (and the cluster's share)
 * is preserved while the iPhone encodes and the head unit decodes fewer pixels. Physical
 * sizes stay as declared, like [CarPlayDisplayScale], so CarPlay's UI scale does not change;
 * only the stream resolution drops. Opt-in for A/B measurement; no tier is a new default.
 */
object CarPlayPixelBudget {
    enum class Tier(val maxTotalPixels: Long?) {
        FULL(null),
        MP_3_7(3_700_000L),
        MP_2_7(2_700_000L),
    }

    val DEFAULT: Tier = Tier.FULL

    fun fromName(name: String?): Tier = Tier.entries.firstOrNull { it.name == name } ?: DEFAULT

    fun totalPixels(main: AirPlayDisplayConfig, cluster: AirPlayDisplayConfig?): Long =
        main.widthPixels.toLong() * main.heightPixels +
            (cluster?.let { it.widthPixels.toLong() * it.heightPixels } ?: 0L)

    /**
     * The declared main/cluster pair under [tier]. Returns the inputs unchanged when the tier
     * is [Tier.FULL] or the pair already fits, so the default path declares exactly what it
     * declared before this setting existed.
     */
    fun apply(
        main: AirPlayDisplayConfig,
        cluster: AirPlayDisplayConfig?,
        tier: Tier,
    ): Pair<AirPlayDisplayConfig, AirPlayDisplayConfig?> {
        val budget = tier.maxTotalPixels ?: return main to cluster
        val total = totalPixels(main, cluster)
        if (total <= budget) return main to cluster
        val factor = sqrt(budget.toDouble() / total.toDouble())
        return shrink(main, factor) to cluster?.let { shrink(it, factor) }
    }

    private fun shrink(display: AirPlayDisplayConfig, factor: Double): AirPlayDisplayConfig {
        val width = evenFloor(display.widthPixels, factor)
        val height = evenFloor(display.heightPixels, factor)
        return display.copy(
            widthPixels = width,
            heightPixels = height,
            viewArea = display.viewArea?.let { insets(it, factor, width, height) },
            safeArea = display.safeArea?.let { insets(it, factor, width, height) },
            viewAreas = display.viewAreas?.map { area ->
                val areaWidth = evenFloor(area.width, factor)
                val areaHeight = evenFloor(area.height, factor)
                area.copy(
                    width = areaWidth,
                    height = areaHeight,
                    // Clamp origin so rounding can never push the area past the shrunk canvas.
                    originX = scaled(area.originX, factor).coerceAtMost((width - areaWidth).coerceAtLeast(0)),
                    originY = scaled(area.originY, factor).coerceAtMost((height - areaHeight).coerceAtLeast(0)),
                )
            },
        )
    }

    /** Video decoders need even dimensions; flooring also keeps the result within budget. */
    private fun evenFloor(pixels: Int, factor: Double): Int =
        (floor(pixels * factor).toInt() and 1.inv()).coerceAtLeast(2)

    private fun scaled(pixels: Int, factor: Double): Int =
        (pixels * factor).roundToInt().coerceAtLeast(0)

    private fun insets(insets: AirPlayInsets, factor: Double, width: Int, height: Int): AirPlayInsets {
        val left = scaled(insets.left, factor).coerceAtMost((width - 1).coerceAtLeast(0))
        val top = scaled(insets.top, factor).coerceAtMost((height - 1).coerceAtLeast(0))
        return AirPlayInsets(
            top = top,
            bottom = scaled(insets.bottom, factor).coerceAtMost((height - 1 - top).coerceAtLeast(0)),
            left = left,
            right = scaled(insets.right, factor).coerceAtMost((width - 1 - left).coerceAtLeast(0)),
        )
    }
}
