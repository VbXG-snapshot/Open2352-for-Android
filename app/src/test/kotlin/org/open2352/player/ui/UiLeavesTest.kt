package org.open2352.player.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.open2352.player.R
import org.open2352.player.ui.about.AboutCard
import org.open2352.player.ui.appearance.AccentColors
import org.open2352.player.ui.appearance.ScreenAppearance
import org.open2352.player.ui.overlay.CardHost
import org.open2352.player.ui.ripping.RipOptions
import org.open2352.player.ui.ripping.RipSettingsCard
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [RevealsTest.RevealFactory::class])
@LooperMode(LooperMode.Mode.PAUSED)
class UiLeavesTest {
    @Test fun ripJobLineIncludesSelectedPublicationPolicy() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        assertTrue(RipOptions().jobLine(context).contains(context.getString(R.string.rip_policy_local)))
        assertTrue(RipOptions(publicationPolicy = org.open2352.player.rip.secure.PublicationPolicy.RequireQualifiedCache)
            .jobLine(context).contains(context.getString(R.string.rip_policy_strict)))
    }

    private fun screen(densityDpi: Int? = null): Activity {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        densityDpi?.let {
            @Suppress("DEPRECATION")
            activity.resources.updateConfiguration(android.content.res.Configuration(activity.resources.configuration).apply { this.densityDpi = it }, activity.resources.displayMetrics)
        }
        activity.setTheme(R.style.Theme_Open2352)
        activity.setContentView(R.layout.activity_main)
        Fonts.init(activity)
        return activity
    }

    private fun host(activity: Activity): CardHost = CardHost(
        activity.findViewById(R.id.overlay_root), activity.findViewById(R.id.btn_rip)
    )

    private fun layout(root: View) {
        root.measure(View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, 400, 800)
    }

    private fun finishOpening(activity: Activity) {
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        val root = activity.findViewById<FrameLayout>(R.id.overlay_root)
        layout(root)
        root.viewTreeObserver.dispatchOnPreDraw()
        RevealsTest.RevealFactory.animation!!.end()
    }

    @Test fun cardHostWaitsForLayoutBeforeRevealAndRunsHiddenCloseImmediately() {
        val activity = screen()
        activity.resources.displayMetrics.density = 1f
        val root = FrameLayout(activity)
        layout(root)
        val anchor = object : View(activity) {
            override fun getLocationOnScreen(location: IntArray) {
                location[0] = 100
                location[1] = 100
            }
        }
        anchor.layout(0, 0, 40, 20)
        val host = CardHost(root, anchor)
        val scrim = View(activity)
        var positioning: Runnable? = null
        val card = object : View(activity) {
            override fun post(action: Runnable): Boolean {
                positioning = action
                return true
            }
        }
        root.addView(scrim, FrameLayout.LayoutParams(400, 800))
        root.addView(card, FrameLayout.LayoutParams(344, 200))
        scrim.visibility = View.GONE
        card.visibility = View.GONE
        activity.setContentView(root)
        layout(root)
        val origin = IntArray(2)
        val events = mutableListOf<String>()
        host.close(scrim, card, origin, Runnable { events.add("hidden-close") })
        assertEquals(listOf("hidden-close"), events)
        host.show(scrim, card, null, origin, Runnable {
            assertEquals(128, card.top)
            assertEquals(200, card.height)
            assertEquals(View.VISIBLE, card.visibility)
            assertSame(card, RevealsTest.RevealFactory.target)
            assertArrayEquals(intArrayOf(92, -18), origin)
            assertEquals(92, RevealsTest.RevealFactory.cx)
            assertEquals(-18, RevealsTest.RevealFactory.cy)
            events.add("shown-after-reveal-start")
        })
        assertEquals(View.VISIBLE, scrim.visibility)
        assertEquals(0f, scrim.alpha, 0f)
        assertEquals(View.INVISIBLE, card.visibility)
        assertEquals(listOf("hidden-close"), events)
        // Run the positioning post, but deliberately do not draw until its new layout.
        positioning!!.run()
        assertEquals(128, (card.layoutParams as FrameLayout.LayoutParams).topMargin)
        assertEquals(View.INVISIBLE, card.visibility)
        assertEquals(listOf("hidden-close"), events)
        layout(root)
        root.viewTreeObserver.dispatchOnPreDraw()
        assertEquals(listOf("hidden-close", "shown-after-reveal-start"), events)
        root.viewTreeObserver.dispatchOnPreDraw()
        assertEquals(2, events.size)
        RevealsTest.RevealFactory.animation!!.end()
        host.close(scrim, card, origin, Runnable {
            assertEquals(View.GONE, scrim.visibility)
            assertEquals(View.GONE, card.visibility)
            events.add("closed-after-cleanup")
        })
        assertEquals(2, events.size)
        RevealsTest.RevealFactory.animation!!.end()
        assertEquals(listOf("hidden-close", "shown-after-reveal-start", "closed-after-cleanup"), events)
    }

    @Test fun settingsButtonOpensCardAndGuardsFreshBackClick() {
        val activity = screen()
        val about = AboutCard(activity, host(activity),
            activity.findViewById(R.id.about_scrim), activity.findViewById(R.id.about_card),
            Handler(Looper.getMainLooper()), { false }, { "Open2352" })
        val settings = activity.findViewById<View>(R.id.btn_settings)
        about.bindSettings(settings) {}
        assertEquals(View.GONE, activity.findViewById<View>(R.id.about_scrim).visibility)
        settings.performClick()
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.about_scrim).visibility)
        activity.findViewById<View>(R.id.about_btn_license).performClick()
        activity.findViewById<View>(R.id.about_back).performClick()
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.about_detail).visibility)
        // The legacy guard uses wall time, not the paused looper's uptime.
        val openedAt = AboutCard::class.java.getDeclaredField("openedAt")
        openedAt.isAccessible = true
        openedAt.setLong(about, System.currentTimeMillis() - 450)
        activity.findViewById<View>(R.id.about_back).performClick()
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.about_home).visibility)
    }

    @Test fun reviewQualitySummaryUsesCallerResourceLocale() {
        val activity = screen()
        val report = org.open2352.player.rip.secure.TrackQualityReport(0, 0, 3, 0, -1)
        val method = report.javaClass.methods.firstOrNull { it.name == "summary" && it.parameterTypes.contentEquals(arrayOf(android.content.Context::class.java)) }
        assertNotNull("Quality summary cannot use caller resources", method)
        assertEquals(activity.getString(R.string.rip_quality_fast_fmt, 3), method!!.invoke(report, activity))
    }

    @Test fun reviewExtractionModeFieldUsesDensityThemeAndAccessibility() {
        val activity = screen(320)
        val settings = RipSettingsCard(activity, host(activity),
            activity.findViewById(R.id.rip_scrim), activity.findViewById(R.id.rip_card),
            activity.findViewById(R.id.rip_menu), activity.findViewById(R.id.rip_menu_items),
            { AccentColors(0xff123456.toInt(), 0xffffffff.toInt()) }, { false }, {}, {}, {}, {})
        val field = activity.findViewById<View>(R.id.rip_card).findViewWithTag<TextView>("extraction-mode")
        val button = activity.findViewById<View>(R.id.spin_mode_btn)
        assertEquals(64, button.layoutParams.height)
        assertTrue(button.isFocusable)
        assertEquals(ThemeUtils.themeColor(activity, R.attr.cFg), field.currentTextColor)
        assertTrue(button.contentDescription.toString().contains(field.text))
        settings.refreshAccent()
        assertEquals(ThemeUtils.themeColor(activity, R.attr.cFg), field.currentTextColor)
    }

    @Test fun ripSettingsDiscardDraftAndCommitBeforeConfirmCompletion() {
        val activity = screen()
        var committed: RipOptions? = null
        val confirmations = mutableListOf<RipOptions>()
        val callbackOrder = mutableListOf<String>()
        val settings = RipSettingsCard(activity, host(activity),
            activity.findViewById(R.id.rip_scrim), activity.findViewById(R.id.rip_card),
            activity.findViewById(R.id.rip_menu), activity.findViewById(R.id.rip_menu_items),
            { AccentColors(0xff123456.toInt(), 0xffffffff.toInt()) }, { false },
            {
                committed = it
                callbackOrder.add("committed")
            }, { }, {
                assertEquals("superseded close cannot hide replacement session", View.VISIBLE,
                    activity.findViewById<View>(R.id.rip_scrim).visibility)
                confirmations.add(it)
                callbackOrder.add("confirmed")
            }, { })
        fun select16() {
            settings.open(activity.findViewById(R.id.btn_rip))
            activity.findViewById<View>(R.id.spin_speed_btn).performClick()
            activity.findViewById<LinearLayout>(R.id.rip_menu_items).getChildAt(2).performClick()
        }
        select16()
        assertEquals("16×", activity.findViewById<TextView>(R.id.spin_speed_value).text.toString())
        settings.open(null)
        assertEquals("8×", activity.findViewById<TextView>(R.id.spin_speed_value).text.toString())
        select16()
        finishOpening(activity)
        activity.findViewById<View>(R.id.rip_confirm).performClick()
        assertEquals(RipOptions(16, "WAV", 5), committed)
        assertEquals(listOf("committed"), callbackOrder)
        assertTrue(confirmations.isEmpty())
        val pendingConfirmation = RevealsTest.RevealFactory.animation!!
        pendingConfirmation.pause()
        // Commit another option while the earlier close callback is pending. The legacy
        // callback reads current options at completion rather than capturing the draft.
        settings.open(null)
        finishOpening(activity)
        activity.findViewById<View>(R.id.spin_speed_btn).performClick()
        activity.findViewById<LinearLayout>(R.id.rip_menu_items).getChildAt(3).performClick()
        activity.findViewById<View>(R.id.rip_apply).performClick()
        assertEquals(RipOptions(24, "WAV", 5), committed)
        val replacementClose = RevealsTest.RevealFactory.animation!!
        replacementClose.pause()
        assertEquals(listOf("committed", "committed"), callbackOrder)
        assertTrue(confirmations.isEmpty())
        pendingConfirmation.end()
        assertEquals(listOf(RipOptions(24, "WAV", 5)), confirmations)
        assertEquals(listOf("committed", "committed", "confirmed"), callbackOrder)
        assertEquals("replacement remains visible until its own close ends", View.VISIBLE,
            activity.findViewById<View>(R.id.rip_scrim).visibility)
        replacementClose.end()
        assertEquals(View.GONE, activity.findViewById<View>(R.id.rip_scrim).visibility)
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
        assertEquals(1, confirmations.size)
        assertEquals(listOf("committed", "committed", "confirmed"), callbackOrder)
    }

    @Test fun ripSettingsOrdinaryConfirmHidesBeforeCompletionAndCommitsImmediately() {
        val activity = screen()
        val scrim = activity.findViewById<View>(R.id.rip_scrim)
        val callbacks = mutableListOf<String>()
        val settings = RipSettingsCard(activity, host(activity), scrim, activity.findViewById(R.id.rip_card),
            activity.findViewById(R.id.rip_menu), activity.findViewById(R.id.rip_menu_items),
            { AccentColors(0xff123456.toInt(), 0xffffffff.toInt()) }, { false },
            { callbacks.add("committed") }, {}, {
                assertEquals("ordinary close hides before callback", View.GONE, scrim.visibility)
                callbacks.add("confirmed")
            }, {})
        settings.open(null)
        finishOpening(activity)
        activity.findViewById<View>(R.id.rip_confirm).performClick()
        val close = RevealsTest.RevealFactory.animation!!
        close.pause()
        assertEquals(listOf("committed"), callbacks)
        assertEquals(View.VISIBLE, scrim.visibility)
        close.end()
        assertEquals(listOf("committed", "confirmed"), callbacks)
        assertEquals(View.GONE, scrim.visibility)
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
        assertEquals(listOf("committed", "confirmed"), callbacks)
    }

    private fun pendingMenuDraw(menu: View): android.view.ViewTreeObserver.OnPreDrawListener {
        val listeners = org.robolectric.util.ReflectionHelpers.getField<Any>(
            menu.viewTreeObserver, "mOnPreDrawListeners")
        val data = org.robolectric.util.ReflectionHelpers.getField<ArrayList<android.view.ViewTreeObserver.OnPreDrawListener>>(
            listeners, "mData")
        return data.last()
    }

    private fun menuAnimator(settings: RipSettingsCard): android.animation.ValueAnimator? =
        org.robolectric.util.ReflectionHelpers.getField(
            org.robolectric.util.ReflectionHelpers.getField<Any>(settings, "selectorMenu"), "animator")

    @Test fun staleMenuDrawAndCloseCompletionCannotDisturbReplacementOrAccentRefresh() {
        val activity = screen()
        var colors = AccentColors(0xff123456.toInt(), 0xffffffff.toInt())
        val settings = RipSettingsCard(activity, host(activity),
            activity.findViewById(R.id.rip_scrim), activity.findViewById(R.id.rip_card),
            activity.findViewById(R.id.rip_menu), activity.findViewById(R.id.rip_menu_items),
            { colors }, { false }, { }, { }, { }, { })
        settings.open(null)
        finishOpening(activity)
        val menu = activity.findViewById<View>(R.id.rip_menu)
        val items = activity.findViewById<LinearLayout>(R.id.rip_menu_items)
        val speed = activity.findViewById<View>(R.id.spin_speed_btn)
        val format = activity.findViewById<View>(R.id.spin_format_btn)
        speed.performClick()
        val staleSpeedDraw = pendingMenuDraw(menu)
        format.performClick()
        staleSpeedDraw.onPreDraw()
        assertNull(menuAnimator(settings))
        assertEquals("format", menu.tag)
        assertEquals(2, items.childCount)
        assertEquals(0f, menu.alpha, 0f)
        layout(activity.findViewById(R.id.overlay_root))
        menu.viewTreeObserver.dispatchOnPreDraw()
        menuAnimator(settings)!!.end()
        assertEquals(1f, menu.alpha, 0f)
        assertNull(menu.clipBounds)

        // Save a real close listener before reset removes it from the old animator.
        format.performClick()
        val obsoleteClose = menuAnimator(settings)!!
        val obsoleteCompletion = obsoleteClose.listeners!!.toList()
        speed.performClick()
        for (listener in obsoleteCompletion) listener.onAnimationEnd(obsoleteClose)
        obsoleteClose.end()
        assertEquals(View.VISIBLE, menu.visibility)
        assertEquals("speed", menu.tag)
        assertEquals(8, items.childCount)
        assertTrue(items.getChildAt(2).isEnabled)

        val staleBeforeAccentDraw = pendingMenuDraw(menu)
        colors = AccentColors(0xffabcdef.toInt(), 0xff000000.toInt())
        settings.refreshAccent()
        settings.refreshOpenMenu()
        staleBeforeAccentDraw.onPreDraw()
        assertNull(menuAnimator(settings))
        assertEquals("speed", menu.tag)
        assertEquals(8, items.childCount)
        val selectedLabel = (items.getChildAt(1) as LinearLayout).getChildAt(0) as TextView
        assertEquals(colors.accent, selectedLabel.currentTextColor)
        layout(activity.findViewById(R.id.overlay_root))
        menu.viewTreeObserver.dispatchOnPreDraw()
        menuAnimator(settings)!!.end()
        assertEquals(View.VISIBLE, menu.visibility)
        assertEquals(1f, menu.alpha, 0f)
        assertNull(menu.clipBounds)
        items.getChildAt(2).performClick()
        menuAnimator(settings)!!.end()
        assertEquals(View.GONE, menu.visibility)
        assertEquals("16×", activity.findViewById<TextView>(R.id.spin_speed_value).text.toString())
        assertEquals(0, items.childCount)
    }

    private fun appearance(activity: Activity, light: Boolean, context: Context = activity) =
        ScreenAppearance(context, light,
            activity.findViewById(R.id.app_title), activity.findViewById(R.id.now_title),
            activity.findViewById(R.id.now_by), activity.findViewById(R.id.sleeve),
            activity.findViewById(R.id.cover), activity.findViewById(R.id.btn_play))

    private fun placeholderContext(activity: Activity, load: (Int) -> Drawable): Context {
        val resources = object : Resources(activity.assets, activity.resources.displayMetrics,
            activity.resources.configuration) {
            override fun getDrawable(id: Int, theme: Theme?): Drawable = load(id)
        }
        return object : ContextWrapper(activity) {
            override fun getResources(): Resources = resources
        }
    }

    @Test fun screenAppearanceRepeatedPlaceholdersChangeDesignAndImageResource() {
        val activity = screen()
        val cover = activity.findViewById<ImageView>(R.id.cover)
        for (light in listOf(true, false)) {
            val appearance = appearance(activity, light)
            assertNull(appearance.placeholders.current)
            var previousDesign: String? = null
            var previousResource = 0
            repeat(30) {
                appearance.showPlaceholder()
                val design = checkNotNull(appearance.placeholders.current)
                val resource = Shadows.shadowOf(cover.drawable).createdFromResId
                assertNotEquals(previousDesign, design)
                assertNotEquals(previousResource, resource)
                assertEquals(appearance.placeholders.resource(design, light), resource)
                previousDesign = design
                previousResource = resource
            }
        }
    }

    @Test fun screenAppearanceRestoresVeilInExactThemeForOnlyOneShow() {
        val activity = screen()
        val cover = activity.findViewById<ImageView>(R.id.cover)
        for ((light, expected) in listOf(true to R.drawable.placeholder_veil_light,
            false to R.drawable.placeholder_veil_dark)) {
            val appearance = appearance(activity, light)
            appearance.placeholders.restore("veil")
            appearance.showPlaceholder()
            assertEquals("veil", appearance.placeholders.current)
            assertEquals(expected, Shadows.shadowOf(cover.drawable).createdFromResId)
            appearance.showPlaceholder()
            val next = checkNotNull(appearance.placeholders.current)
            assertNotEquals("veil", next)
            assertEquals(appearance.placeholders.resource(next, light),
                Shadows.shadowOf(cover.drawable).createdFromResId)
        }
    }

    private fun themeDefaults(activity: Activity, light: Boolean) = AccentColors(
        ThemeUtils.themeColor(activity, android.R.attr.colorAccent),
        if (light) 0xfff8f7f4.toInt() else 0xff1c0d06.toInt()
    )

    private fun assertReadable(activity: Activity, colors: AccentColors) {
        fun ratio(other: Int): Double {
            val a = Color.luminance(colors.accent)
            val b = Color.luminance(other)
            return (maxOf(a, b) + 0.05) / (minOf(a, b) + 0.05)
        }
        val alert = android.app.AlertDialog.Builder(activity).create()
        val textBackgrounds = listOf(ThemeUtils.themeColor(activity, R.attr.cBg),
            ThemeUtils.themeColor(activity, R.attr.cSurface2),
            ThemeUtils.themeColor(alert.context, android.R.attr.colorBackground))
        for (bg in textBackgrounds) {
            assertTrue("$colors on ${Integer.toHexString(bg)}: ${ratio(bg)}", ratio(bg) >= 4.5)
        }
        assertTrue(ratio(ThemeUtils.themeColor(activity, R.attr.cBorder)) >= 3.0)
        assertTrue("$colors label contrast ${ratio(colors.ink)}", ratio(colors.ink) >= 4.5)
        assertEquals(maxOf(ratio(0xff1c0d06.toInt()), ratio(0xfff8f7f4.toInt())), ratio(colors.ink), 0.0)
    }

    @Test @Config(sdk = [28, 37])
    fun screenAppearanceUsesActualCardTrackAndAlertBackgroundsForBothThemes() {
        for (light in listOf(false, true)) {
            val activity = screen()
            activity.setTheme(if (light) R.style.Theme_Open2352_Light else R.style.Theme_Open2352)
            val appearance = appearance(activity, light)
            val defaults = themeDefaults(activity, light)
            assertEquals(if (light) 0xff0f4c81.toInt() else 0xff94bbdd.toInt(), defaults.accent)
            assertEquals(defaults, appearance.colors)
            assertReadable(activity, defaults)
            val cover = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
            for (color in listOf(Color.BLUE, Color.RED, Color.GREEN, Color.YELLOW)) {
                cover.eraseColor(color)
                val colors = appearance.showCover(cover)
                assertNotEquals(defaults, colors)
                assertReadable(activity, colors)
                assertSame(colors, appearance.colors)
                if (color == (if (light) Color.BLUE else Color.GREEN)) {
                    assertEquals(checkNotNull(CoverColor.pick(cover)).play, colors.accent)
                }
            }
        }
    }

    @Test fun screenAppearanceEveryPlaceholderRestoresDefaultPaletteWithoutAnotherDrawableLoad() {
        val red = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.RED)
        }
        try {
            for (light in listOf(true, false)) {
                val activity = screen(320)
                activity.setTheme(if (light) R.style.Theme_Open2352_Light else R.style.Theme_Open2352)
                val cover = activity.findViewById<ImageView>(R.id.cover)
                val play = activity.findViewById<PlayPauseButton>(R.id.btn_play)
                val defaults = themeDefaults(activity, light)
                val appearance = appearance(activity, light, placeholderContext(activity) {
                    // An Error intentionally escapes the old RuntimeException fallback.
                    // The ImageView retains its real context for the one display load.
                    throw AssertionError("placeholder palette must not load a second drawable")
                })
                for (design in appearance.placeholders.designs) {
                    assertNotEquals(defaults, appearance.showCover(red))
                    assertSame(red, (cover.drawable as BitmapDrawable).bitmap)
                    appearance.placeholders.restore(design)
                    assertEquals(defaults, appearance.showPlaceholder())
                    assertEquals(defaults, appearance.colors)
                    assertEquals(defaults.accent, play.getPlayColor())
                    assertEquals(defaults.ink, play.getInkColor())
                    assertEquals(appearance.placeholders.resource(design, light),
                        Shadows.shadowOf(cover.drawable).createdFromResId)
                }
            }
        } finally {
            red.recycle()
        }
    }

    @Test fun screenAppearanceRealCoverAndNullPreserveExistingBehaviorAndPendingPlaceholder() {
        val activity = screen()
        val appearance = appearance(activity, false)
        val cover = activity.findViewById<ImageView>(R.id.cover)
        val red = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        appearance.placeholders.restore("veil")
        val colors = appearance.showCover(red)
        assertTrue(Color.red(colors.accent) > Color.green(colors.accent))
        assertReadable(activity, colors)
        assertSame(red, (cover.drawable as BitmapDrawable).bitmap)
        assertFalse(red.isRecycled)
        assertEquals(Color.RED, red.getPixel(0, 0))
        assertEquals("veil", appearance.placeholders.current)
        assertEquals(themeDefaults(activity, false), appearance.showCover(null))
        val cleared = cover.drawable
        assertTrue(cleared == null || (cleared is BitmapDrawable && cleared.bitmap == null))
        assertEquals("veil", appearance.placeholders.current)
        appearance.showPlaceholder()
        assertEquals("veil", appearance.placeholders.current)
        assertEquals(R.drawable.placeholder_veil_dark, Shadows.shadowOf(cover.drawable).createdFromResId)
        red.recycle()
    }

    @Test fun screenAppearanceResetsChromaticPaletteForGrayCover() {
        val activity = screen()
        val appearance = appearance(activity, false)
        val play = activity.findViewById<PlayPauseButton>(R.id.btn_play)
        val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.GREEN)
        val green = appearance.applyCoverColor(bitmap)
        assertEquals(0xff5ae25a.toInt(), green.accent)
        assertEquals(green, AccentColors(play.getPlayColor(), play.getInkColor()))
        bitmap.eraseColor(0xff777777.toInt())
        val colors = appearance.applyCoverColor(bitmap)
        assertEquals(themeDefaults(activity, false), colors)
        assertEquals(colors, AccentColors(play.getPlayColor(), play.getInkColor()))
        appearance.paintWordmark("")
        assertEquals("Open2352", activity.findViewById<TextView>(R.id.app_title).text.toString())
        assertEquals(26f, activity.findViewById<TextView>(R.id.app_title).textSize /
            activity.resources.displayMetrics.scaledDensity, 0.1f)
    }
}
