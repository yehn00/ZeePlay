package com.shilapi.xcertplay

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], qualifiers = "zh-rCN-w1067dp-h667dp-hdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CarPlayQuickPanelRenderTest {
    @Test
    fun renderQuickPanel() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val width = 1600
        val height = 1000

        val dialog = CarPlayQuickPanel.show(
            activity = activity,
            initialState = CarPlayQuickPanel.State(
                statusSummary = "无线 CarPlay 已连接 · 60fps · Ultra 已开启",
                sidePanelAvailable = true,
                sidePanelShown = true,
                hudEnabled = true,
                nightModeLabel = "夜间模式",
                nightActive = true,
                eqEnabled = true,
                eqLabel = "哈曼 10 段",
                surroundLabel = "5.1 环绕",
                surroundActive = false,
                blindSpotEnabled = false,
            ),
            actions = object : CarPlayQuickPanel.Actions {
                override fun onDismiss() {}
                override fun onOpenFullSettings() {}
                override fun onGoHome() {}
                override fun onToggleSidePanel() {}
                override fun onToggleHud(): Boolean = true
                override fun onCycleNightMode(): Pair<String, Boolean> = "夜间模式" to true
                override fun onToggleEq(): Pair<Boolean, String> = true to "哈曼 10 段"
                override fun onCycleSurround(): Pair<String, Boolean> = "5.1 环绕" to true
                override fun onOpenPerformanceTest() {}
                override fun onOpenSecondaryCast() {}
                override fun onToggleBlindSpot(): Boolean = false
                override fun onReconnect() {}
                override fun onExit() {}
            },
        ) ?: error("QuickPanel dialog was null")

        val decor = dialog.window!!.findViewById<View>(android.R.id.content)
        val rootView = (decor as ViewGroup).getChildAt(0) ?: decor
        // Uncap ScrollView height for showcase capture so all 4 rows (12 tiles) render cleanly.
        fun expandScrollViews(v: View) {
            if (v is ScrollView && v.childCount > 0) {
                val lp = v.layoutParams
                if (lp != null) {
                    lp.height = ViewGroup.LayoutParams.WRAP_CONTENT
                    v.layoutParams = lp
                }
            } else if (v is ViewGroup) {
                for (i in 0 until v.childCount) expandScrollViews(v.getChildAt(i))
            }
        }
        expandScrollViews(decor)

        val ws = View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY)
        val hs = View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        // Clear dim root background only where we draw our subtle automotive gradient
        decor.measure(ws, hs)
        decor.layout(0, 0, width, height)

        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val bgPaint = Paint().apply {
            shader = LinearGradient(
                0f, 0f, width.toFloat(), height.toFloat(),
                intArrayOf(Color.parseColor("#0D1017"), Color.parseColor("#18202C"), Color.parseColor("#0A0C10")),
                null, Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)
        rootView.draw(canvas)

        val outDir = File("build/reports/quick-panel-render").apply { mkdirs() }
        val outFile = File(outDir, "quick-panel-dark.png")
        outFile.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        dialog.dismiss()
        check(outFile.isFile && outFile.length() > 10_000L)
    }
}
