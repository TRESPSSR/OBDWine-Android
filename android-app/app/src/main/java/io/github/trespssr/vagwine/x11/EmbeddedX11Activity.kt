package io.github.trespssr.vagwine.x11

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.FrameLayout
import android.widget.TextView

/**
 * Dedicated `:x11` surface activity for optional embedded `libXlorie.so` rendering.
 */
class EmbeddedX11Activity : Activity(), SurfaceHolder.Callback {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = FrameLayout(this)
        val surfaceView = SurfaceView(this).apply {
            holder.addCallback(this@EmbeddedX11Activity)
        }
        val status = TextView(this).apply {
            text = "VagWine Embedded X11 (:0)"
            textSize = 13f
            setPadding(24, 16, 24, 16)
        }
        root.addView(surfaceView)
        root.addView(
            status,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START,
            ),
        )
        setContentView(root)
    }

    override fun surfaceCreated(holder: SurfaceHolder) = Unit

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

    override fun surfaceDestroyed(holder: SurfaceHolder) = Unit
}
