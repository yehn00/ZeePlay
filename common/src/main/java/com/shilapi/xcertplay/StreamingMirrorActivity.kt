package com.shilapi.xcertplay

import android.app.Activity
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.widget.FrameLayout

/** A separate task so launching the mirror cannot move the CarPlay task to the secondary display. */
class StreamingMirrorActivity : Activity() {
    private lateinit var content: FrameLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        content = FrameLayout(this)
        setContentView(content)
    }

    override fun onStart() {
        super.onStart()
        if (!attach()) finish()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!attach()) finish()
    }

    private fun attach(): Boolean = StreamingMirrorService.current?.attach(
        this, content, intent.getLongExtra(StreamingMirrorService.EXTRA_TOKEN, -1),
        windowManager.defaultDisplay.displayId,
    ) == true

    override fun onStop() {
        StreamingMirrorService.current?.detach(this, destroyed = false)
        super.onStop()
    }

    override fun onDestroy() {
        StreamingMirrorService.current?.detach(this, destroyed = true)
        super.onDestroy()
    }
}
