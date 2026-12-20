package org.open2352.player.ui

import android.app.Activity
import android.content.DialogInterface
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuffColorFilter
import android.graphics.drawable.Drawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.open2352.player.R
import org.open2352.player.ui.about.AboutCard
import org.open2352.player.ui.album.DiscAlbumSession
import org.open2352.player.ui.appearance.AccentColors
import org.open2352.player.ui.appearance.setInputAccent
import org.open2352.player.ui.editor.AlbumEditor
import org.open2352.player.ui.overlay.CardHost
import org.open2352.player.ui.ripping.RipSettingsCard
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.util.ReflectionHelpers.getField
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class SettingsThemeColorsTest {
    private class Fixture(light: Boolean) {
        val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(),
            if (light) R.style.Theme_Open2352_Light else R.style.Theme_Open2352)
        val root = FrameLayout(context)
        val scrim = FrameLayout(context)
        val card = LayoutInflater.from(context).inflate(R.layout.dialog_about, scrim, false)
        val selected = mutableListOf<String>()
        val owner: AboutCard
        val selector: View get() = card.findViewById(R.id.settings_theme)
        val menu: ViewGroup get() = root.findViewWithTag("settings-theme-menu")
        val items: LinearLayout get() = menu.getChildAt(0) as LinearLayout
        init {
            ThemeUtils.saveMode(context, if (light) ThemeUtils.MODE_LIGHT else ThemeUtils.MODE_DARK)
            root.addView(scrim, FrameLayout.LayoutParams(-1, -1))
            scrim.addView(card, FrameLayout.LayoutParams(-1, 500))
            owner = AboutCard(context, CardHost(root, View(context)), scrim, card,
                Handler(Looper.getMainLooper()), { false }, { "Open2352" })
            owner.bindSettings(View(context)) { selected += it; ThemeUtils.saveMode(context, it) }
            layout()
        }
        fun layout(width: Int = root.width.takeIf { it > 0 } ?: 400,
                   height: Int = root.height.takeIf { it > 0 } ?: 800) {
            repeat(3) {
                root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                root.layout(0, 0, width, height)
                root.viewTreeObserver.dispatchOnPreDraw()
                card.viewTreeObserver.dispatchOnPreDraw()
                root.findViewWithTag<View>("settings-theme-menu")?.viewTreeObserver?.dispatchOnPreDraw()
            }
        }
        fun settle() { Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300)) }
        fun open() { selector.performClick(); layout(); settle() }
    }
    @Test @Config(sdk = [21, 22, 27, 37])
    fun buttonsAndPlatformDialogsUseThemeActionColors() {
        for (light in listOf(true, false)) {
            val f = Fixture(light)
            val expected = if (light) 0xff0f4c81.toInt() else 0xff94bbdd.toInt()
            assertEquals(expected, f.context.resources.getColor(if (light) R.color.c_action_light else R.color.c_action_dark))
            assertEquals(expected, ThemeUtils.themeColor(f.context, android.R.attr.colorAccent))
            val play = PlayPauseButton(f.context)
            assertEquals(expected, play.getPlayColor())
            assertEquals(CoverColor.inkFor(expected), play.getInkColor())
            assertEquals(expected, f.card.findViewById<TextView>(R.id.settings_verification_history).currentTextColor)
            assertEquals(expected, ThemeUtils.themeColor(f.context, android.R.attr.colorControlActivated))
            val rip = LayoutInflater.from(f.context).inflate(R.layout.dialog_rip, f.root, false)
            for (id in listOf(R.id.rip_back, R.id.rip_apply, R.id.rip_confirm, R.id.rip_verification_history)) {
                assertEquals(expected, rip.findViewById<TextView>(id).currentTextColor)
            }
            val dialog = android.app.AlertDialog.Builder(f.context).setMessage("校验")
                .setPositiveButton(android.R.string.ok, null).setNegativeButton(android.R.string.cancel, null).create()
            assertEquals(expected, ThemeUtils.themeColor(dialog.context, android.R.attr.colorAccent))
        }
    }

    private fun activity(light: Boolean = false) = Robolectric.buildActivity(Activity::class.java).setup().get().apply {
        setTheme(if (light) R.style.Theme_Open2352_Light else R.style.Theme_Open2352)
        setContentView(R.layout.activity_main)
        Fonts.init(this)
    }

    @Test @Config(sdk = [21, 22, 28])
    fun focusedFieldsFollowAccentWithoutEditingDraftOrChangingIdleLines() {
        val activity = activity()
        val card = activity.findViewById<View>(R.id.edit_card)
        val host = CardHost(activity.findViewById(R.id.overlay_root), activity.findViewById(R.id.btn_rip))
        val session = DiscAlbumSession().apply { onTrackList(MainActivityFixture.disc()) }
        var color = 0xff88efaa.toInt()
        val editor = AlbumEditor(activity, session, emptyList(), host, activity.findViewById(R.id.edit_scrim),
            card, Handler(Looper.getMainLooper()), { color }, { false }, {}, {}, {}, {}, {})
        editor.open(false, -1, null)
        val title = card.findViewWithTag<EditText>("title")
        val year = card.findViewWithTag<EditText>("year")
        assertTrue(title.requestFocus())
        title.setText("my draft")
        title.setSelection(3)
        val draft = editor.captureDraft()
        val disabledSave = card.findViewById<TextView>(R.id.edit_save)
        disabledSave.isEnabled = false
        val disabled = disabledSave.currentTextColor
        color = 0xffaaccee.toInt()
        editor.refreshAccent()
        val label = (title.parent as ViewGroup).getChildAt(0) as TextView
        assertEquals(color, label.currentTextColor)
        assertEquals(draft, editor.captureDraft())
        assertEquals(disabled, disabledSave.currentTextColor)
        disabledSave.isEnabled = true
        assertEquals(3, title.selectionStart)
        assertEquals("my draft", title.text.toString())
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            assertTrue(color in pixels(title.background))
            assertFalse(color in pixels(year.background))
        } else {
            // Pre-O Robolectric has no native bitmap renderer; inspect the actual stroke paint.
            val layers = title.background.current as android.graphics.drawable.LayerDrawable
            val stroke = org.robolectric.util.ReflectionHelpers.getField<android.graphics.Paint>(layers.getDrawable(0), "mStrokePaint")
            assertEquals(color, stroke.color)
        }
        for (id in listOf(R.id.edit_cancel, R.id.edit_save, R.id.edit_cover, R.id.edit_refresh)) {
            assertEquals(color, card.findViewById<TextView>(id).currentTextColor)
        }
    }

    @Test @Config(sdk = [21])
    fun selectorFocusChangesActualStrokeAndKeepsIdleLineOnLollipop() {
        val f = Fixture(false)
        val background = f.selector.background
        fun stroke(vararg state: Int): Paint {
            background.state = state
            val current = background.current as LayerDrawable
            return getField(current.getDrawable(0), "mStrokePaint")
        }
        val enabled = android.R.attr.state_enabled
        val focused = android.R.attr.state_focused
        val idle = stroke(enabled).color
        for (color in listOf(0xff97eeaa.toInt(), 0xffdeaaee.toInt())) {
            f.owner.setAccent(color)
            assertEquals(color, stroke(enabled, focused).color)
            assertEquals(2f, stroke(enabled, focused).strokeWidth, 0f)
            assertEquals(idle, stroke(enabled).color)
            assertEquals(1f, stroke(enabled).strokeWidth, 0f)
            assertEquals(idle, stroke(focused).color)
        }
    }

    // Legacy Robolectric doesn't rasterize bitmaps. Read the filter and base alpha actually
    // used by the native BitmapDrawable/NinePatchDrawable, not the View's requested tint.
    private fun legacyPaint(drawable: Drawable): Pair<Int, Float> {
        val filter = getField<PorterDuffColorFilter>(drawable, "mTintFilter")
        return getField<Int>(filter, "mColor") to getField(drawable.constantState, "mBaseAlpha")
    }

    @Test @Config(sdk = [21, 22])
    fun nativeDisabledAndUncheckedCheckboxPaintsSurviveTheFirstAccent() {
        val activity = activity()
        val box = activity.findViewById<CheckBox>(R.id.rip_ctdb)
        val enabled = android.R.attr.state_enabled
        val checked = android.R.attr.state_checked
        val button = getField<Drawable>(box, "mButtonDrawable")
        fun paints(): List<Pair<Int, Float>> = listOf(intArrayOf(checked), intArrayOf(), intArrayOf(enabled),
            intArrayOf(enabled, checked)).map { state ->
            button.state = state
            button.jumpToCurrentState()
            legacyPaint(button.current)
        }
        val native = paints()
        var color = 0xff92ef81.toInt()
        val settings = ripSettings(activity) { AccentColors(color, -1) }
        assertFalse(box.isEnabled)
        assertTrue(box.isChecked)
        val disabledAlpha = box.alpha
        for (accent in listOf(color, 0xffdb93ee.toInt())) {
            color = accent
            settings.refreshAccent()
            assertEquals(disabledAlpha, box.alpha, 0f)
            assertEquals(native.take(3) + (color to native.last().second), paints())
        }
    }

    private fun over(fg: Int, alpha: Int, bg: Int): Int {
        fun blend(a: Int, b: Int) = (a * alpha + b * (255 - alpha) + 127) / 255
        return Color.rgb(blend(Color.red(fg), Color.red(bg)), blend(Color.green(fg), Color.green(bg)),
            blend(Color.blue(fg), Color.blue(bg)))
    }

    private fun contrast(a: Int, b: Int): Double {
        fun linear(channel: Int): Double {
            val c = channel / 255.0
            return if (c <= 0.04045) c / 12.92 else Math.pow((c + .055) / 1.055, 2.4)
        }
        fun y(color: Int) = .2126 * linear(Color.red(color)) + .7152 * linear(Color.green(color)) +
            .0722 * linear(Color.blue(color))
        return (maxOf(y(a), y(b)) + .05) / (minOf(y(a), y(b)) + .05)
    }

    // Legacy Robolectric does not rasterize NinePatch. Composite the actual native content
    // and settled ripple, in draw order, at each opaque row of the focus mask.
    @Test @Config(sdk = [21], qualifiers = "mdpi")
    fun nativeInputRecolorsAnAlreadyFocusedRipple() {
        val activity = activity(light = true)
        val offset = EditText(activity)
        val card = ThemeUtils.themeColor(activity, R.attr.cSurface2)
        val default = ThemeUtils.themeColor(activity, android.R.attr.colorAccent)
        val background = offset.background as InsetDrawable
        background.setBounds(0, 0, 240, 48)
        background.state = intArrayOf(android.R.attr.state_enabled)
        val ripple = background.drawable as RippleDrawable
        fun bitmap(drawable: Drawable): Bitmap = getField(getField<Any>(drawable, "mNinePatch"), "mBitmap")
        val mask = bitmap(ripple.findDrawableByLayerId(android.R.id.mask)!!)
        fun alphaAt(image: Bitmap, fromBottom: Int) = Color.alpha(image.getPixel(image.width / 2, image.height - fromBottom))
        val samples = (1..mask.height).filter { alphaAt(mask, it) == 255 }
        assertEquals(listOf(1, 2), samples)
        val padding = listOf(offset.paddingLeft, offset.paddingTop, offset.paddingRight, offset.paddingBottom)
        offset.setText("-21"); offset.setSelection(2)
        val listener = View.OnFocusChangeListener { _, _ -> fail("Color refresh must not change focus") }
        offset.onFocusChangeListener = listener
        background.state = intArrayOf(android.R.attr.state_enabled, android.R.attr.state_focused)
        val colors = listOf(0xff178317.toInt(), default, 0xff923663.toInt())
        var installed: Drawable? = null
        val observed = colors.map { accent ->
            offset.setInputAccent(accent)
            background.jumpToCurrentState()
            val content = ripple.getDrawable(0)
            if (installed == null) installed = content else assertSame(installed, content)
            val active = content.current
            val (tint, baseAlpha) = legacyPaint(active)
            assertEquals(ripple.findDrawableByLayerId(android.R.id.mask)!!.bounds, active.bounds)
            assertSame(mask, bitmap(active))
            assertEquals(255, active.alpha)
            val highlight = getField<Any>(ripple, "mBackground")
            val alpha = Math.round(getField<Int>(highlight, "mColorAlpha") * getField<Float>(highlight, "mOuterOpacity"))
            assertSame(background, offset.background)
            assertSame(listener, offset.onFocusChangeListener)
            assertEquals(padding, listOf(offset.paddingLeft, offset.paddingTop, offset.paddingRight, offset.paddingBottom))
            assertEquals("-21", offset.text.toString()); assertEquals(2, offset.selectionStart)
            samples.map { row ->
                val opacity = alphaAt(bitmap(active), row) * (active.alpha / 255f) * baseAlpha * (Color.alpha(tint) / 255f)
                val base = over(tint, Math.round(opacity), card)
                over(getField(highlight, "mColorOpaque"), alpha, base)
            }
        }
        val ratios = observed.map { line -> line.map { contrast(it, card) } }
        println("API 21 offset focus contrast (green, theme, replacement): $ratios")
        assertTrue("Composited focus contrast: $ratios", ratios.flatten().all { it >= 3.0 })
        assertEquals(colors.map { listOf(it, it) }, observed)
    }

    @Test @Config(sdk = [21, 22, 28, 37])
    fun nativeInputKeepsIdleAndDisabledPaintWhenFocusChanges() {
        val activity = activity(light = true)
        val offset = EditText(activity)
        val background = offset.background
        val enabled = android.R.attr.state_enabled
        val focus = android.R.attr.state_focused
        val card = ThemeUtils.themeColor(activity, R.attr.cSurface2)
        fun paint(vararg state: Int): List<Int> {
            background.state = state
            background.jumpToCurrentState()
            if (Build.VERSION.SDK_INT >= 28) return pixels(background)
            val inner = (background as InsetDrawable).drawable!!
            val layer = if (inner is RippleDrawable) inner.getDrawable(0) else inner
            val (tint, baseAlpha) = legacyPaint(layer.current.current)
            return listOf(over(tint, Math.round(Color.alpha(tint) * baseAlpha), card))
        }
        val disabled = paint()
        val idle = paint(enabled)
        val default = ThemeUtils.themeColor(activity, android.R.attr.colorAccent)
        offset.setInputAccent(default)
        assertEquals(disabled, paint())
        assertEquals(idle, paint(enabled))
        for (color in listOf(0xff178317.toInt(), default, 0xff923663.toInt())) {
            offset.setInputAccent(color)
            val focused = paint(enabled, focus)
            val line = focused.maxBy { Color.alpha(it) }
            assertEquals(color, line)
            assertTrue(contrast(line, card) >= 3.0)
        }
        assertEquals(disabled, paint())
        assertEquals(idle, paint(enabled))
    }

    private fun ripSettings(activity: Activity, colors: () -> AccentColors): RipSettingsCard {
        val host = CardHost(activity.findViewById(R.id.overlay_root), activity.findViewById(R.id.btn_rip))
        return RipSettingsCard(activity, host, activity.findViewById(R.id.rip_scrim), activity.findViewById(R.id.rip_card),
            activity.findViewById(R.id.rip_menu), activity.findViewById(R.id.rip_menu_items),
            colors, { false }, { fail() }, { fail() }, { fail() }, { fail() }, directService = org.open2352.player.rip.verification.ctdb.fixtureIdentity)
    }

    @Test @Config(sdk = [21, 22, 28])
    fun checkedControlsKeepNormalAndDisabledStatesAndCurrentDraft() {
        val activity = activity()
        val card = activity.findViewById<View>(R.id.rip_card)
        var colors = AccentColors(0xff92ef81.toInt(), 0xff0b0f14.toInt())
        val settings = ripSettings(activity) { colors }
        settings.open(null)
        val enabled = android.R.attr.state_enabled
        val checked = android.R.attr.state_checked
        val boxes = listOf(R.id.rip_verification, R.id.rip_ctdb, R.id.rip_ctdb_direct)
            .map { card.findViewById<CheckBox>(it) }
        val states = boxes.map { it.isChecked to it.isEnabled }
        settings.refreshAccent()
        fun state(box: CheckBox, vararg attrs: Int): Int {
            assertNotNull(activity.resources.getResourceEntryName(box.id), box.buttonTintList)
            return box.buttonTintList!!.getColorForState(attrs, 0)
        }
        val inactive = boxes.map { listOf(state(it, enabled), state(it, checked), state(it)) }
        colors = AccentColors(0xffeca8be.toInt(), colors.ink)
        settings.refreshAccent()
        assertEquals(states, boxes.map { it.isChecked to it.isEnabled })
        for ((i, box) in boxes.withIndex()) {
            assertEquals(colors.accent, state(box, enabled, checked))
            assertEquals(inactive[i], listOf(state(box, enabled), state(box, checked), state(box)))
            assertNotEquals(colors.accent, state(box, enabled))
            assertNotEquals(colors.accent, state(box, checked))
        }
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            val native = CheckBox(activity)
            val actual = boxes.last()
            for (enabledState in listOf(true, false)) for (check in listOf(false, true)) {
                for (box in listOf(native, actual)) {
                    box.isEnabled = enabledState
                    box.isChecked = check
                    box.jumpDrawablesToCurrentState()
                }
                val painted = pixels(actual.buttonDrawable!!)
                if (enabledState && check) assertTrue(colors.accent in painted)
                else assertArrayEquals("Only enabled checks may change", pixels(native.buttonDrawable!!).toIntArray(),
                    painted.toIntArray())
            }
            actual.isChecked = false
            actual.isEnabled = true
        }
        boxes.first().performClick()
        boxes[1].performClick()
        assertFalse(settings.captureDraft()!!.ctdbEnabled)
        card.findViewById<View>(R.id.spin_mode_btn).performClick()
        assertEquals(colors.accent, card.findViewById<TextView>(R.id.spin_mode_label).currentTextColor)
        val menu = activity.findViewById<LinearLayout>(R.id.rip_menu_items)
        card.findViewById<View>(R.id.spin_format_btn).performClick()
        val wav = menu.getChildAt(1) as LinearLayout
        colors = AccentColors(0xff94eeac.toInt(), colors.ink)
        settings.refreshAccent()
        settings.refreshOpenMenu()
        assertSame(wav, menu.getChildAt(1))
        assertEquals(colors.accent, (wav.getChildAt(0) as TextView).currentTextColor)
        assertEquals(colors.accent, card.findViewById<TextView>(R.id.spin_format_label).currentTextColor)
        assertTrue(menu.getChildAt(0).performClick())
        assertEquals("FLAC", settings.captureDraft()!!.format)
        assertFalse(settings.captureDraft()!!.ctdbEnabled)
        boxes.last().performClick()
        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        assertEquals(colors.accent, dialog.getButton(DialogInterface.BUTTON_POSITIVE).currentTextColor)
        colors = AccentColors(0xfff0cccc.toInt(), colors.ink)
        settings.refreshAccent()
        assertEquals(colors.accent, dialog.getButton(DialogInterface.BUTTON_NEGATIVE).currentTextColor)
        assertTrue(dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick())
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue(boxes.last().isChecked)
        assertFalse(settings.captureDraft()!!.ctdbDirect!!.previous.ctdb)
        settings.dispose()
    }

    private fun pixels(drawable: Drawable): List<Int> {
        val bitmap = Bitmap.createBitmap(240, 48, Bitmap.Config.ARGB_8888)
        drawable.setBounds(0, 0, 240, 48)
        drawable.draw(Canvas(bitmap))
        val colors = IntArray(240 * 48)
        bitmap.getPixels(colors, 0, 240, 0, 0, 240, 48)
        bitmap.recycle()
        return colors.toList()
    }
    @Test fun accentChangesRepaintOpenMenuActionsAndClickableSourceLinkInPlace() {
        val f = Fixture(true)
        f.open()
        val selectedRow = f.items.getChildAt(0) as LinearLayout
        val otherRow = f.items.getChildAt(1) as LinearLayout
        val accent = 0xff207347.toInt()
        f.owner.setAccent(accent)
        assertSame(selectedRow, f.items.getChildAt(0))
        assertEquals(View.VISIBLE, f.menu.visibility)
        assertEquals(accent, (selectedRow.getChildAt(0) as TextView).currentTextColor)
        assertEquals(ThemeUtils.themeColor(f.context, R.attr.cFg), (otherRow.getChildAt(0) as TextView).currentTextColor)
        for (id in listOf(R.id.settings_theme_label, R.id.settings_verification_history, R.id.about_back)) {
            assertEquals(accent, f.card.findViewById<TextView>(id).currentTextColor)
        }
        assertTrue(otherRow.performClick())
        assertEquals(listOf(ThemeUtils.MODE_DARK), f.selected)
        f.card.findViewById<View>(R.id.about_btn_source).performClick()
        val body = f.card.findViewById<TextView>(R.id.about_detail_body)
        val link = body.urls.single()
        assertEquals(accent, body.linkTextColors.defaultColor)
        val next = 0xff883366.toInt()
        f.owner.setAccent(next)
        assertEquals(next, body.linkTextColors.defaultColor)
        assertSame(link, body.urls.single())
        assertTrue(body.linksClickable)
    }

    private fun visuals(light: Boolean) {
        val f = Fixture(light)
        f.owner.setAccent(0xff009688.toInt())
        assertTrue("Theme must reuse RIP's label/value field, not a Spinner", f.selector is LinearLayout)
        val selector = f.selector as LinearLayout
        val rip = LayoutInflater.from(f.context).inflate(R.layout.dialog_rip, f.root, false)
        val reference = rip.findViewById<LinearLayout>(R.id.spin_format_btn)
        val value = selector.getChildAt(0) as TextView
        val referenceValue = reference.getChildAt(0) as TextView
        assertEquals(if (light) "亮色" else "暗色", value.text.toString())
        assertEquals(reference.layoutParams.height, selector.layoutParams.height)
        assertEquals(reference.paddingBottom, selector.paddingBottom)
        assertEquals(referenceValue.currentTextColor, value.currentTextColor)
        assertEquals(referenceValue.textSize, value.textSize)
        assertArrayEquals("Inactive field line must not be tinted", pixels(reference.background).toIntArray(),
            pixels(selector.background).toIntArray())
        selector.background.state = intArrayOf(android.R.attr.state_enabled, android.R.attr.state_focused)
        val focused = pixels(selector.background)
        assertEquals(0, focused.first())
        assertEquals(0xff009688.toInt(), focused.last())
        selector.background.state = selector.drawableState
        assertEquals(pixels((reference.getChildAt(1) as ImageView).drawable),
            pixels((selector.getChildAt(1) as ImageView).drawable))
        val label = (selector.parent as ViewGroup).getChildAt(0) as TextView
        assertEquals("主题", label.text.toString())
        assertEquals(ThemeUtils.themeColor(f.context, R.attr.cMuted), label.currentTextColor)
        assertTrue(f.selected.isEmpty())
        f.open()
        assertEquals(View.VISIBLE, f.menu.visibility)
        assertEquals(selector.width, f.menu.layoutParams.width)
        assertEquals(1f, f.menu.alpha)
        assertNull(f.menu.clipBounds)
        assertEquals(0xff009688.toInt(), label.currentTextColor)
        assertEquals(3, f.items.childCount)
        for ((index, text) in listOf("亮色", "暗色", "跟随系统").withIndex()) {
            val row = f.items.getChildAt(index) as LinearLayout
            val textView = row.getChildAt(0) as TextView
            assertEquals(text, textView.text.toString())
            assertEquals(if (index == if (light) 0 else 1) 0xff009688.toInt()
                else ThemeUtils.themeColor(f.context, R.attr.cFg), textView.currentTextColor)
            assertEquals(ThemeUtils.dp(f.context, 48f), row.minimumHeight)
        }
        assertEquals(pixels(f.context.getDrawable(R.drawable.bg_card)!!), pixels(f.menu.background))
        f.items.getChildAt(2).performClick(); f.settle()
        assertEquals(listOf(ThemeUtils.MODE_AUTO), f.selected)
        assertEquals("跟随系统", value.text.toString())
        assertEquals(View.GONE, f.menu.visibility)
        assertEquals(ThemeUtils.themeColor(f.context, R.attr.cMuted), label.currentTextColor)
    }
    @Test fun lightSelectorAndMenuReuseRipVisuals() = visuals(true)
    @Test fun darkSelectorAndMenuReuseRipVisuals() = visuals(false)
    @Test fun backOutsideToggleAndGeometryDismissOnlyMenu() {
        val f = Fixture(false)
        f.open(); assertTrue(f.owner.handleBack()); f.settle()
        assertEquals(View.GONE, f.menu.visibility)
        assertEquals(View.VISIBLE, f.scrim.visibility)
        f.open(); f.scrim.performClick(); f.settle()
        assertEquals(View.GONE, f.menu.visibility)
        assertEquals(View.VISIBLE, f.scrim.visibility)
        f.open()
        val outside = f.root.getChildAt(f.root.indexOfChild(f.menu) - 1)
        for (action in listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_UP)) {
            val event = android.view.MotionEvent.obtain(0, 10, action, 1f, 1f, 0)
            assertTrue("Outside dismissal owns the gesture", outside.dispatchTouchEvent(event))
            event.recycle()
        }
        f.settle()
        assertEquals(View.GONE, f.menu.visibility)
        assertEquals(View.VISIBLE, f.scrim.visibility)
        f.open(); f.selector.performClick(); f.settle()
        assertEquals(View.GONE, f.menu.visibility)
        f.open(); f.items.getChildAt(1).performClick(); f.settle()
        assertTrue("Reselecting the saved theme must not request recreation", f.selected.isEmpty())
        f.open(); f.layout(873, 903)
        assertEquals(View.GONE, f.menu.visibility)
        f.open()
        assertEquals(f.selector.width, f.menu.layoutParams.width)
        val bounds = f.menu.layoutParams as FrameLayout.LayoutParams
        assertTrue(bounds.topMargin >= 0)
        assertTrue(bounds.topMargin + bounds.height <= f.root.height)
        assertTrue(f.selected.isEmpty())
    }
}
