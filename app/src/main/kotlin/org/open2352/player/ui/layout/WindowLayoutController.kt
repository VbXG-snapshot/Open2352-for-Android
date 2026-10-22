package org.open2352.player.ui.layout

import android.app.Activity
import android.os.Build
import android.view.WindowInsets

/** Window geometry excludes safe bars/cutout once, and deliberately never excludes IME. */
class WindowLayoutController(private val activity: Activity) {
    fun contentSizeDp(): Pair<Float, Float> {
        val density = activity.resources.displayMetrics.density
        if (Build.VERSION.SDK_INT >= 30) {
            val metrics = activity.windowManager.currentWindowMetrics
            val safe = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            return (metrics.bounds.width() - safe.left - safe.right) / density to
                (metrics.bounds.height() - safe.top - safe.bottom) / density
        }
        // Configuration describes this app window, including split-screen, not the display.
        // Unlike the adjustResize root/visible frame it is not reduced by a keyboard.
        val config = activity.resources.configuration
        return config.screenWidthDp.toFloat() to config.screenHeightDp.toFloat()
    }
}
