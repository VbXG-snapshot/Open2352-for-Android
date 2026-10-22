package org.open2352.player.ui

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.open2352.player.R
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@GraphicsMode(GraphicsMode.Mode.LEGACY)
class AdaptivePlaybackLayoutTest {
    private fun screen(width: Int, height: Int, densityDpi: Int? = null, fontScale: Float = 1f): View {
        val controller = Robolectric.buildActivity(Activity::class.java)
        val activity = controller.get()
        controller.setup()
        activity.setTheme(R.style.Theme_Open2352)
        val context = densityDpi?.let {
            android.view.ContextThemeWrapper(activity.createConfigurationContext(android.content.res.Configuration(activity.resources.configuration).apply { this.densityDpi = it; this.fontScale = fontScale }), R.style.Theme_Open2352)
        } ?: activity
        activity.setContentView(android.view.LayoutInflater.from(context).inflate(R.layout.activity_main, null))
        val root = activity.findViewById<View>(R.id.screen)
        root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, width, height)
        return root
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun bookTocHeadingTopAlignsWithAlbumTitleAcrossDensityAndLargeFonts() {
        assertDualPaneHeadingAlignment(873, 903, org.open2352.player.ui.layout.AdaptiveLayoutPolicy.Mode.BOOK)
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun wideTocHeadingTopAlignsWithAlbumTitleAcrossDensityAndLargeFonts() {
        assertDualPaneHeadingAlignment(990, 640, org.open2352.player.ui.layout.AdaptiveLayoutPolicy.Mode.WIDE)
    }

    private fun assertDualPaneHeadingAlignment(width: Int, height: Int, mode: org.open2352.player.ui.layout.AdaptiveLayoutPolicy.Mode) {
        for (dpi in listOf(120, 160, 320)) for (fontScale in listOf(1f, 1.6f)) {
            val density = dpi / 160f
            fun pixels(dp: Int) = kotlin.math.round(dp * density).toInt()
            // Large text needs a genuinely BOOK-capable window, not a forced mode.
            val paneWidth = if (mode == org.open2352.player.ui.layout.AdaptiveLayoutPolicy.Mode.BOOK && fontScale > 1f) 1073 else width
            val paneHeight = if (mode == org.open2352.player.ui.layout.AdaptiveLayoutPolicy.Mode.BOOK && fontScale > 1f) 1303 else height
            val root = screen(pixels(paneWidth), pixels(paneHeight), dpi, fontScale)
            // Insets belong to the outer safe viewport, never to either individual pane.
            root.setPadding(pixels(20), pixels(32), pixels(20), pixels(28))
            val body = root.findViewById<org.open2352.player.ui.layout.AdaptivePlaybackLayout>(R.id.screen_body)
            for ((w, h) in listOf(paneWidth to paneHeight, 400 to 800, paneWidth to paneHeight)) {
                val actualWidth = pixels(w + 40)
                val actualHeight = pixels(h + 60)
                root.measure(View.MeasureSpec.makeMeasureSpec(actualWidth, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(actualHeight, View.MeasureSpec.EXACTLY))
                root.layout(0, 0, actualWidth, actualHeight)
                if (w == 400) continue
                assertEquals(mode, body.paneLayout.mode)
                val title = root.findViewById<View>(R.id.app_title)
                val header = root.findViewById<View>(R.id.pick_all).parent as ViewGroup
                val heading = (0 until header.childCount).map(header::getChildAt)
                    .filterIsInstance<android.widget.TextView>().first { it.id != R.id.toc_meta }
                val titlePosition = IntArray(2)
                val headingPosition = IntArray(2)
                title.getLocationInWindow(titlePosition)
                heading.getLocationInWindow(headingPosition)
                assertEquals("$mode heading/title top at $dpi dpi, font=$fontScale", titlePosition[1], headingPosition[1])
                val tracks = root.findViewById<View>(R.id.track_list)
                val tracksPosition = IntArray(2)
                tracks.getLocationInWindow(tracksPosition)
                assertTrue("track header must not overlap the scroll viewport", tracksPosition[1] >= headingPosition[1] + heading.height)
                assertEquals("track viewport stays inside safe bottom", pixels(32 + h), tracksPosition[1] + tracks.height)
            }
        }
    }

    @Test fun bookMovesActualTracksLeftAndReservesEditorBelowPlayer() {
        val root = screen(873, 903)
        val list = root.findViewById<View>(R.id.track_list)
        val play = root.findViewById<View>(R.id.btn_play)
        val location = IntArray(2)
        list.getLocationInWindow(location)
        assertTrue("tracks must start at top, not below the player", location[1] < 100)
        play.getLocationInWindow(location)
        assertTrue("actual transport belongs in right column", location[0] > 392)
        val playBottom = location[1] + play.height
        val editor = root.findViewWithTag<FrameLayout>("resident_editor_region")
        assertNotNull("a bounded non-overlay host is required", editor)
        assertTrue(editor.height >= 208)
        val transport = root.findViewById<View>(R.id.btn_rip).parent as View
        transport.getLocationInWindow(location)
        assertTrue(location[1] + transport.height >= playBottom)
        // The transparent hit host spans the right pane so raised content stays touchable.
        assertEquals(0, editor.top)
    }

    @Test fun wideCoverIsSquareHeightLimitedAndTransportStaysAtBottom() {
        val root = screen(990, 640)
        val cover = root.findViewById<View>(R.id.sleeve)
        assertEquals(cover.width, cover.height)
        assertTrue("wide cover must honor height budget", cover.height in 160..360)
        val next = root.findViewById<View>(R.id.btn_next)
        val location = IntArray(2)
        next.getLocationInWindow(location)
        assertTrue("transport must remain bottom anchored", location[1] >= 570)
    }

    @Test fun compactKeepsLegacySleeveAndTracksBelowTransport() {
        val root = screen(400, 800)
        assertEquals(245, root.findViewById<View>(R.id.sleeve).width)
        val list = root.findViewById<View>(R.id.track_list)
        val next = root.findViewById<View>(R.id.btn_next)
        val listLocation = IntArray(2)
        val nextLocation = IntArray(2)
        list.getLocationInWindow(listLocation)
        next.getLocationInWindow(nextLocation)
        assertTrue(listLocation[1] > nextLocation[1] + next.height)
        assertTrue(list.parent is android.widget.LinearLayout)
    }

    @Test fun shortCompactReservesTracksAndScrollsChromeWithoutReplacingControls() {
        val root = screen(990, 439)
        val play = root.findViewById<View>(R.id.btn_play)
        val list = root.findViewById<android.widget.ListView>(R.id.track_list)
        list.adapter = android.widget.ArrayAdapter(root.context, android.R.layout.simple_list_item_1, (1..60).map { "Track $it" })
        for ((width, height) in listOf(990 to 439, 400 to 180, 400 to 800, 990 to 439)) {
            root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, width, height)
            assertSame(play, root.findViewById(R.id.btn_play))
            assertTrue("useful track viewport at ${width}x$height: ${list.height}", list.height >= minOf(96, (height * .35f).toInt()))
            val location = IntArray(2)
            list.getLocationInWindow(location)
            assertTrue("list stays inside root", location[1] >= 0 && location[1] + list.height <= height)
            assertReachableTransport(root, height)
            list.setSelection(59)
            list.requestLayout()
            root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, width, height)
            assertEquals(59, list.lastVisiblePosition)
            if (height == 800) assertEquals(245, root.findViewById<View>(R.id.sleeve).width)
        }
    }

    @Test fun realViewsHonorDensityOverridesForShortCompactAndNormalPhone() {
        for (dpi in listOf(120, 160, 320)) {
            val scale = dpi / 160f
            fun pixels(dp: Int) = kotlin.math.round(dp * scale).toInt()
            for ((width, height) in listOf(990 to 439, 400 to 800)) {
                val root = screen(pixels(width), pixels(height), dpi)
                assertEquals(scale, root.resources.displayMetrics.density, .001f)
                val body = root.findViewById<org.open2352.player.ui.layout.AdaptivePlaybackLayout>(R.id.screen_body)
                assertEquals(org.open2352.player.ui.layout.AdaptiveLayoutPolicy.Mode.COMPACT, body.paneLayout.mode)
                if (height == 800) assertEquals(pixels(245).toFloat(), root.findViewById<View>(R.id.sleeve).width.toFloat(), 1f)
                else {
                    assertTrue(root.findViewById<View>(R.id.track_list).height >= pixels(96))
                    assertReachableTransport(root, pixels(height))
                }
            }
        }
    }

    @Test fun emptyViewTravelsWithTracksAndKeepsIndependentRemainingHeight() {
        val root = screen(400, 800)
        val body = root.findViewById<ViewGroup>(R.id.screen_body)
        val list = root.findViewById<android.widget.ListView>(R.id.track_list)
        val empty = android.widget.TextView(root.context)
        body.addView(empty, android.widget.LinearLayout.LayoutParams(-1, 0, 1f))
        list.emptyView = empty
        for ((width, height) in listOf(873 to 903, 990 to 640, 400 to 800)) {
            root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, width, height)
            assertSame(list.parent, empty.parent)
            assertTrue("empty state retains independently allocated height", empty.height > 100)
            assertEquals(View.GONE, list.visibility)
        }
    }

    @Test fun longTitleStaysAt26spAcrossPhoneAndFoldPaneResizes() {
        val root = screen(400, 800)
        val title = root.findViewById<android.widget.TextView>(R.id.app_title)
        val appearance = org.open2352.player.ui.appearance.ScreenAppearance(root.context, false, title,
            root.findViewById(R.id.now_title), root.findViewById(R.id.now_by),
            root.findViewById(R.id.sleeve), root.findViewById(R.id.cover), root.findViewById(R.id.btn_play))
        appearance.paintWordmark("A very long album title ".repeat(100))
        for ((width, height) in listOf(400 to 800, 873 to 903, 990 to 640)) {
            root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, width, height)
            assertTrue(title is MarqueeTextView)
            assertEquals(26f, title.textSize / title.resources.displayMetrics.scaledDensity, .01f)
        }
    }

    @Test fun windowControllerKeepsBookModeWhenImeShrinksContentRoot() {
        val root = screen(873, 903)
        val activity = root.context as Activity
        @Suppress("DEPRECATION")
        activity.resources.updateConfiguration(android.content.res.Configuration(activity.resources.configuration).apply {
            screenWidthDp = 873
            screenHeightDp = 903
        }, activity.resources.displayMetrics)
        val body = root.findViewById<org.open2352.player.ui.layout.AdaptivePlaybackLayout>(R.id.screen_body)
        body.windowLayoutController = org.open2352.player.ui.layout.WindowLayoutController(activity)
        root.measure(View.MeasureSpec.makeMeasureSpec(873, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, 873, 500)
        assertEquals(org.open2352.player.ui.layout.AdaptiveLayoutPolicy.Mode.BOOK, body.paneLayout.mode)
        assertEquals(903f, body.paneLayout.player.height)
        assertEquals("track viewport ends above keyboard", 500, body.trackRegion.bottom)
        val list = root.findViewById<android.widget.ListView>(R.id.track_list)
        list.adapter = android.widget.ArrayAdapter(activity, android.R.layout.simple_list_item_1, (1..60).map { "Track $it" })
        root.measure(View.MeasureSpec.makeMeasureSpec(873, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, 873, 500)
        list.setSelection(59)
        list.requestLayout()
        root.measure(View.MeasureSpec.makeMeasureSpec(873, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, 873, 500)
        assertEquals("final track remains scroll reachable", 59, list.lastVisiblePosition)
        assertTrue("list ends inside visible root", list.bottom <= 500)
        assertTrue("resident host starts inside visible root", body.residentEditorHost.top < 500)
        assertEquals(500, body.residentEditorHost.bottom)
        assertTrue(body.residentEditorHost.height >= 150)
        assertReachableTransport(root, 500)
    }

    private fun assertReachableTransport(root: View, height: Int) {
        val button = root.findViewById<View>(R.id.btn_next)
        var parent = button.parent
        var scroll: android.widget.ScrollView? = null
        while (parent is View) {
            if (parent is android.widget.ScrollView) scroll = parent
            parent = parent.parent
        }
        scroll?.fullScroll(View.FOCUS_DOWN)
        val location = IntArray(2)
        button.getLocationInWindow(location)
        assertTrue("transport reachable above keyboard: y=${location[1]}", location[1] >= 0 && location[1] + button.height <= height)
    }

    @Test fun wideImeViewportKeepsTrackEndAndTransportReachableEvenBelowChromeHeight() {
        val root = screen(990, 640)
        val activity = root.context as Activity
        @Suppress("DEPRECATION")
        activity.resources.updateConfiguration(android.content.res.Configuration(activity.resources.configuration).apply {
            screenWidthDp = 990; screenHeightDp = 640
        }, activity.resources.displayMetrics)
        val body = root.findViewById<org.open2352.player.ui.layout.AdaptivePlaybackLayout>(R.id.screen_body)
        body.windowLayoutController = org.open2352.player.ui.layout.WindowLayoutController(activity)
        for (height in listOf(400, 180)) {
            root.measure(View.MeasureSpec.makeMeasureSpec(990, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, 990, height)
            assertEquals(org.open2352.player.ui.layout.AdaptiveLayoutPolicy.Mode.WIDE, body.paneLayout.mode)
            assertEquals(height, body.trackRegion.bottom)
            assertReachableTransport(root, height)
        }
    }

    class MetricsActivity : Activity() {
        var suppliedMetrics: android.view.WindowMetrics? = null
        override fun getWindowManager(): android.view.WindowManager {
            val platform = super.getWindowManager()
            return object : android.view.WindowManager by platform {
                override fun getCurrentWindowMetrics(): android.view.WindowMetrics =
                    suppliedMetrics ?: platform.currentWindowMetrics
            }
        }
    }

    @Test @Config(sdk = [30])
    fun currentWindowMetricsSafeBoundsAreClassifiedOnceWhileImeBoundsRenderSeparately() {
        val activity = Robolectric.buildActivity(MetricsActivity::class.java).setup().get()
        activity.setTheme(R.style.Theme_Open2352)
        activity.setContentView(R.layout.activity_main)
        val insets = android.view.WindowInsets.Builder()
            .setInsetsIgnoringVisibility(android.view.WindowInsets.Type.systemBars(), android.graphics.Insets.of(20, 32, 20, 28))
            .setInsets(android.view.WindowInsets.Type.ime(), android.graphics.Insets.of(0, 0, 0, 431))
            .build()
        // Only the OS metrics boundary is supplied; the controller and native hierarchy are real.
        activity.suppliedMetrics = android.view.WindowMetrics(android.graphics.Rect(0, 0, 913, 963), insets)
        val root = activity.findViewById<View>(R.id.screen)
        val body = root.findViewById<org.open2352.player.ui.layout.AdaptivePlaybackLayout>(R.id.screen_body)
        body.windowLayoutController = org.open2352.player.ui.layout.WindowLayoutController(activity)
        for (bottomInset in listOf(28, 431, 28)) {
            // Equivalent to the existing safe/IME root padding owner; layout must not subtract again.
            root.setPadding(20, 32, 20, bottomInset)
            root.measure(View.MeasureSpec.makeMeasureSpec(913, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(963, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, 913, 963)
            assertEquals(org.open2352.player.ui.layout.AdaptiveLayoutPolicy.Mode.BOOK, body.paneLayout.mode)
            assertEquals(873f, body.paneLayout.player.right)
            assertEquals(903f, body.paneLayout.player.bottom)
            assertEquals(873, body.width)
            assertEquals(931 - bottomInset, body.trackRegion.bottom)
            assertEquals(body.height, body.residentEditorHost.bottom)
            assertTrue(body.residentEditorHost.top < body.height)
            assertReachableTransport(root, 963 - bottomInset)
        }
    }

    @Test fun resizeKeepsViewIdentityListenersAndConvergesWithoutPredrawSizing() {
        val root = screen(873, 903)
        val play = root.findViewById<View>(R.id.btn_play)
        var clicks = 0
        play.setOnClickListener { clicks++ }
        for ((width, height) in listOf(990 to 640, 400 to 800, 873 to 903)) {
            root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, width, height)
            assertSame(play, root.findViewById(R.id.btn_play))
            play.performClick()
            assertTrue(root.findViewById<View>(R.id.sleeve).height > 0)
        }
        assertEquals(3, clicks)
    }
}
