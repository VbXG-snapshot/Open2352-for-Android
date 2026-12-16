package org.open2352.player.ui.appearance

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Typeface
import android.os.Build
import android.text.SpannableString
import android.text.Spanned
import android.text.style.StyleSpan
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import org.open2352.player.R
import org.open2352.player.ui.CoverColor
import org.open2352.player.ui.Fonts
import org.open2352.player.ui.MarqueeTextView
import org.open2352.player.ui.PlayPauseButton
import org.open2352.player.ui.ThemeUtils
import java.util.regex.Pattern

/** Palette value owned by presentation, never read back from the play button. */
data class AccentColors(val accent: Int, val ink: Int)

class ScreenAppearance(
    private val context: Context,
    private val light: Boolean,
    private val title: TextView,
    private val nowTitle: TextView,
    private val nowBy: TextView,
    private val sleeve: FrameLayout,
    private val cover: ImageView,
    private val play: PlayPauseButton
) {
    val placeholders = PlaceholderCovers()
    val controls = AccentColors(ThemeUtils.themeColor(context, android.R.attr.colorAccent),
        ThemeUtils.themeColor(context, R.attr.cBg))
    var colors = defaultColors()
        private set

    private fun defaultColors(): AccentColors = AccentColors(
        context.resources.getColor(R.color.c_play_default),
        context.resources.getColor(R.color.c_play_ink_default)
    )

    fun paintThemeIcon(icon: ImageView, mode: String?) {
        val iconResource = if (mode!!.equals(ThemeUtils.MODE_LIGHT)) {
            R.drawable.ic_theme_sun
        } else if (mode.equals(ThemeUtils.MODE_DARK)) {
            R.drawable.ic_theme_moon
        } else {
            R.drawable.ic_theme_auto
        }
        icon.setImageResource(iconResource)
    }

    fun paintPlayIconColor() {
        play.setIconColor(if (light) 0xFFFFFFFF.toInt() else 0xFF000000.toInt())
    }

    fun applyLightShadows() {
        // Product compatibility boundary, not the introduction level of setShadowLayer.
        // Preserve hardware acceleration and object shadows on every supported version.
        val brokenTextBlur = Build.VERSION.SDK_INT < Build.VERSION_CODES.P
        val haloEnabled = light && !brokenTextBlur
        applyHalo(title, haloEnabled)
        applyHalo(nowTitle, haloEnabled)
        applyHalo(nowBy, haloEnabled)
        sleeve.elevation = if (light) ThemeUtils.dp(context, 4f).toFloat() else 0f
        play.setObjectShadow(light)
    }

    private fun applyHalo(view: TextView, on: Boolean) {
        if (view is MarqueeTextView) {
            view.setHaloEnabled(on)
        } else if (on) {
            view.setShadowLayer(
                ThemeUtils.dp(context, 6.5f).toFloat(),
                0f,
                ThemeUtils.dp(context, 2f).toFloat(),
                0x14142033
            )
        } else {
            view.setShadowLayer(0f, 0f, 0f, 0)
        }
    }

    fun setNameScrolling(allowed: Boolean) {
        for (view in arrayOf(title, nowTitle, nowBy)) {
            if (view is MarqueeTextView) view.setPlaybackAllowsScroll(allowed)
        }
    }

    fun paintWordmark(name: String) {
        title.textSize = 26f
        if (name.isEmpty()) {
            title.typeface = null
            title.text = wordmark()
            title.textSize = 26f
            return
        }
        title.text = name
        Fonts.applyMixed(title, 100, true)
        val match = OPEN_LEAD.matcher(name)
        if (match.find()) Fonts.applyBoldPrefix(title, match.end(), false)
    }

    fun wordmark(): CharSequence {
        val open = context.getString(R.string.app_wordmark_open)
        val num = context.getString(R.string.app_wordmark_num)
        val text = SpannableString(open + num)
        if (Fonts.available()) {
            text.setSpan(Fonts.faceSpan(Fonts.sans(700)!!), 0, open.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            text.setSpan(
                Fonts.faceSpan(Fonts.sansCondensed(300)!!),
                open.length,
                text.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        } else text.setSpan(StyleSpan(Typeface.BOLD), 0, open.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return text
    }

    fun showPlaceholder(): AccentColors {
        val design = placeholders.next()
        cover.setImageResource(placeholders.resource(design, light))
        return applyCoverColor(null)
    }

    fun applyCoverColor(bitmap: Bitmap?): AccentColors {
        val picked = if (bitmap != null) CoverColor.pick(bitmap) else null
        colors = if (picked != null) AccentColors(picked.play, picked.ink) else defaultColors()
        play.setPlayColors(colors.accent, colors.ink)
        return colors
    }

    /** A null decode is still displayed on metadata/import paths, matching the original. */
    fun showCover(bitmap: Bitmap?): AccentColors {
        cover.setImageBitmap(bitmap)
        return applyCoverColor(bitmap)
    }

    fun applyNowPlayingTypography() {
        Fonts.applyMixed(nowTitle, 500, false)
        Fonts.applyMixed(nowBy, ARTIST_WEIGHT, false)
    }

    /** False defers drawing until the requested cover-size layout has completed. */
    fun sizeSleeve(screenWidth: Int): Boolean {
        if (screenWidth <= 0) return true
        val side = ((screenWidth - ThemeUtils.dp(context, 32f)) * 2 / 3).toInt()
        val lp = sleeve.layoutParams
        if (lp.width != side || lp.height != side) {
            lp.width = side
            lp.height = side
            sleeve.layoutParams = lp
            return false
        }
        return true
    }

    fun renderCover(ejecting: Boolean, reading: Boolean) {
        if (ejecting) {
            cover.animate().translationY(ThemeUtils.dp(context, 20f).toFloat()).alpha(0f).setDuration(420).start()
        } else {
            cover.animate().cancel()
            cover.translationY = 0f
            cover.alpha = if (reading) 0.72f else 1f
            cover.visibility = View.VISIBLE
        }
    }

    fun resetCoverMotion() {
        cover.animate().cancel()
        cover.translationY = 0f
        cover.alpha = 1f
        cover.visibility = View.VISIBLE
    }

    companion object {
        /** Artist line: Regular for both Roboto (Latin) and Source Han (CJK). */
        const val ARTIST_WEIGHT = 400

        fun applySystemBars(context: Context, light: Boolean, window: Window) {
            val bg = ThemeUtils.themeColor(context, R.attr.cBg)
            // API 21/22 only support light status icons: composite exactly 15% black.
            val statusBg = if (light && Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
                android.graphics.Color.rgb(
                    Math.round(android.graphics.Color.red(bg) * 0.85f),
                    Math.round(android.graphics.Color.green(bg) * 0.85f),
                    Math.round(android.graphics.Color.blue(bg) * 0.85f))
            } else bg
            window.statusBarColor = statusBg
            window.navigationBarColor = bg
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) window.isNavigationBarContrastEnforced = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val mask = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or
                    (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR else 0)
                window.decorView.systemUiVisibility = (window.decorView.systemUiVisibility and mask.inv()) or
                    (if (light) mask else 0)
            }
            val contentRoot = window.decorView.findViewById<android.view.ViewGroup>(android.R.id.content).getChildAt(0)
            if (contentRoot != null) bindStatusScrims(context, window, contentRoot, statusBg)
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            if (Build.VERSION.SDK_INT >= 35) {
                window.setDecorFitsSystemWindows(false)
                window.statusBarColor = android.graphics.Color.TRANSPARENT
                window.navigationBarColor = android.graphics.Color.TRANSPARENT
                // The app paints its own cBg behind the nav bar; system scrim follows the *system* night mode,
                // so explicit light over dark system got a dark mask. Disable it.
                window.isNavigationBarContrastEnforced = false
                window.isStatusBarContrastEnforced = false
                val content = window.decorView.findViewById<android.view.ViewGroup>(android.R.id.content)
                val root = content.getChildAt(0) ?: return
                val left = root.paddingLeft
                val top = root.paddingTop
                val right = root.paddingRight
                val bottom = root.paddingBottom
                root.setOnApplyWindowInsetsListener { view, insets ->
                    val safe = insets.getInsets(android.view.WindowInsets.Type.systemBars() or
                        android.view.WindowInsets.Type.displayCutout() or android.view.WindowInsets.Type.ime())
                    view.setPadding(left + safe.left, top + safe.top, right + safe.right, bottom + safe.bottom)
                    insets
                }
                root.requestApplyInsets()
            }
        }

        /** Mirror the actual modal alpha every frame, including interrupted reveals and restores.
         * Keep the content's safe insets and pane-local hit testing unchanged. */
        private fun bindStatusScrims(context: Context, window: Window, root: View, bg: Int) {
            val host = root.findViewById<View>(R.id.overlay_root) ?: return
            val scrims = listOf(R.id.rip_scrim, R.id.edit_scrim, R.id.about_scrim)
                .mapNotNull { root.findViewById<View>(it) }
            val color = context.resources.getColor(R.color.c_scrim)
            // ColorDrawable.setAlpha multiplies its base color alpha; start opaque.
            val strips = scrims.map { android.graphics.drawable.ColorDrawable(color or 0xFF000000.toInt()) }
            if (Build.VERSION.SDK_INT >= 35) strips.forEach { root.overlay.add(it) }
            val rootLocation = IntArray(2)
            val location = IntArray(2)
            root.viewTreeObserver.addOnPreDrawListener {
                root.getLocationOnScreen(rootLocation)
                var remaining = 1f
                scrims.forEachIndexed { index, scrim ->
                    val alpha = if (host.isShown && scrim.visibility == View.VISIBLE) scrim.alpha.coerceIn(0f, 1f) else 0f
                    remaining *= 1f - alpha * android.graphics.Color.alpha(color) / 255f
                    if (Build.VERSION.SDK_INT >= 35) {
                        scrim.getLocationOnScreen(location)
                        val left = (location[0] - rootLocation[0]).coerceAtLeast(0)
                        val strip = strips[index]
                        strip.setBounds(left, 0, (left + scrim.width).coerceAtMost(root.width), root.paddingTop)
                        val opacity = (android.graphics.Color.alpha(color) * alpha).toInt()
                        if (strip.alpha != opacity) strip.alpha = opacity
                    }
                }
                if (Build.VERSION.SDK_INT < 35) {
                    val dim = 1f - remaining
                    val result = android.graphics.Color.rgb(
                        (android.graphics.Color.red(bg) * remaining + android.graphics.Color.red(color) * dim).toInt(),
                        (android.graphics.Color.green(bg) * remaining + android.graphics.Color.green(color) * dim).toInt(),
                        (android.graphics.Color.blue(bg) * remaining + android.graphics.Color.blue(color) * dim).toInt())
                    if (window.statusBarColor != result) window.statusBarColor = result
                }
                true
            }
        }

        private val OPEN_LEAD: Pattern = Pattern.compile(
            "^(?:[\"“«「『][（(](?:Open(?:[ -]Source)?|开放|开源)[）)][\"”»」』]" +
                "|[\"“«「『](?:Open(?:[ -]Source)?|开放|开源)[\"”»」』]" +
                "|[（(](?:Open(?:[ -]Source)?|开放|开源)[）)]" +
                "|Open(?:[ -]Source)?(?![A-Za-z])|开放|开源)", Pattern.CASE_INSENSITIVE)
    }
}
