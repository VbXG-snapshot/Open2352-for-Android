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

    private fun setRotation(root: View, rotation: Int) {
        val display = (root.context.getSystemService(android.content.Context.DISPLAY_SERVICE)
            as android.hardware.display.DisplayManager).getDisplay(android.view.Display.DEFAULT_DISPLAY)
        org.robolectric.Shadows.shadowOf(display).setRotation(rotation)
        // On device the DisplayListener requests this; the shadow does not notify listeners.
        root.findViewById<View>(R.id.screen_body).requestLayout()
    }

    private fun relayout(root: View, width: Int, height: Int) {
        root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, width, height)
    }

    private fun left(view: View) = IntArray(2).also(view::getLocationInWindow)[0]
    private fun top(view: View) = IntArray(2).also(view::getLocationInWindow)[1]
    /** Right edge of the drawn (non-transparent) pixels of an icon, in window px. */
    private fun inkRight(view: android.widget.ImageView): Float {
        val bitmap = android.graphics.Bitmap.createBitmap(view.width, view.height, android.graphics.Bitmap.Config.ARGB_8888)
        view.draw(android.graphics.Canvas(bitmap))
        var right = -1
        for (x in 0 until bitmap.width) for (y in 0 until bitmap.height)
            if (android.graphics.Color.alpha(bitmap.getPixel(x, y)) > 40) { right = x; break }
        return left(view) + right + 1f
    }

    private fun glyphTop(view: android.widget.TextView): Float {
        val bounds = android.graphics.Rect()
        view.paint.getTextBounds("lH", 0, 2, bounds)
        // getLocationInWindow already includes translationY.
        return top(view) + view.paddingTop - view.paint.fontMetrics.ascent + bounds.top
    }

    /** Elapsed-time ticks relayout every second; a scrolling title must not snap back to 0. */
    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun landscapeRelayoutKeepsScrollingTitleOffset() {
        for (id in listOf(R.id.now_title, R.id.app_title)) assertRelayoutKeepsOffset(id)
    }

    private fun assertRelayoutKeepsOffset(id: Int) {
        val root = screen(710, 321)
        val title = root.findViewById<MarqueeTextView>(id)
        title.text = "A really very extremely long song title that has to scroll in landscape mode"
        relayout(root, 710, 321)
        val offset = MarqueeTextView::class.java.getDeclaredField("mOffset").apply { isAccessible = true }
        offset.set(title, 60f)
        title.scrollTo(60, 0)
        root.viewTreeObserver.dispatchOnPreDraw()
        val maxOffset = MarqueeTextView::class.java.getDeclaredField("mMaxOffset").apply { isAccessible = true }
        assertEquals("before relayout w=${title.width} max=${maxOffset.get(title)} off=${offset.get(title)}", 60, title.scrollX)
        for (time in listOf("0:21", "10:22", "0:23")) {
            root.findViewById<android.widget.TextView>(R.id.elapsed).text = time
            relayout(root, 710, 321)
            root.viewTreeObserver.dispatchOnPreDraw()
            assertEquals("${root.resources.getResourceEntryName(id)} offset after elapsed=$time off=${offset.get(title)} max=${maxOffset.get(title)} w=${title.width}", 60, title.scrollX)
            // A relayout of the album-title row itself (tray icon swap) must not reset it either.
            title.requestLayout()
            relayout(root, 710, 321)
            root.viewTreeObserver.dispatchOnPreDraw()
            assertEquals("${root.resources.getResourceEntryName(id)} offset after own relayout", 60, title.scrollX)
        }
    }

    /** Song title size never depends on which song is shown; the artist line is never clipped. */
    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun landscapeNowPlayingSizeIndependentOfSongText() {
        for (dpi in listOf(480, 640)) {
            val density = dpi / 160f
            val root = screen((678 * density).toInt(), (336 * density).toInt(), dpi)
            val title = root.findViewById<android.widget.TextView>(R.id.now_title)
            val by = root.findViewById<android.widget.TextView>(R.id.now_by)
            val sizes = mutableListOf<Pair<Float, Float>>()
            val artistBaselines = mutableListOf<Float>()
            val artistFixed = mutableListOf<Pair<Float, Float>>()
            val play = root.findViewById<View>(R.id.btn_play)
            val seek = root.findViewById<View>(R.id.seek_bar)
            for ((song, artist) in listOf("Walpurgis -prologue-" to "Aimer", "STAND\u2010ALONE" to "Aimer",
                    "cold rain" to "Aimer", "已读盘" to "选择曲目或按播放开始", "未连接光驱" to "接上 USB 光驱后自动读取")) {
                title.text = song
                by.text = artist
                relayout(root, (678 * density).toInt(), (336 * density).toInt())
                // The artist line is fixed: same size and same baseline for every song.
                artistFixed += by.textSize to (top(by) + by.baseline.toFloat())
                // Visible body height (top .. baseline) is what must match, Latin vs CJK.
                val tBody = InkAlign.bodyInk(title, title.textSize, song).let { it.second - it.first }
                val bBody = InkAlign.bodyInk(by, by.textSize, artist).let { it.second - it.first }
                sizes += tBody to bBody
                val bInk = InkAlign.bodyInk(by, by.textSize, artist)
                val byBase = top(by) + by.baseline.toFloat()
                artistBaselines += byBase + bInk.second
                // Title ink top on play top; equal gaps title -> artist -> seek track.
                val tInk = InkAlign.bodyInk(title, title.textSize, song)
                val titleTop = top(title) + title.baseline + tInk.first
                assertEquals("title top on play top '$song' @$dpi", top(play).toFloat(), titleTop, 1.5f)
                // Equal gaps measured on the fixed reference sample, not the song's own glyphs.
                val rInk = InkAlign.bodyInk(by, by.textSize, "国lH")
                val gap2 = top(seek) + seek.height / 2f - 1.5f * density - (byBase + rInk.second)
                assertTrue("ref gap positive '$song' @$dpi: $gap2", gap2 > 0f)
                // Artist glyphs fit inside its own (clipping) box.
                val (inkTop, inkBottom) = InkAlign.textInk(by)
                assertTrue("artist ink top inside box for '$song' @$dpi: $inkTop", inkTop >= 0f)
                assertTrue("artist ink bottom inside box for '$song' @$dpi: $inkBottom > ${by.height} " +
                    "title=${title.height}/${title.textSize} by=${by.textSize} col=${(title.parent as View).height} " +
                    "mb=${(title.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin} byTop=${by.top}", inkBottom <= by.height)
            }
            assertTrue("artist size fixed across songs @$dpi: $artistFixed",
                artistFixed.all { kotlin.math.abs(it.first - artistFixed[0].first) < 0.01f })
            assertTrue("artist baseline fixed across songs @$dpi: $artistFixed",
                artistFixed.all { kotlin.math.abs(it.second - artistFixed[0].second) < 0.5f })
            // Latin is only lightly corrected: visible height within 80..100% of CJK, never above.
            val cjkTitle = sizes[3].first
            assertTrue("title visible height moderate @$dpi: $sizes",
                sizes.all { it.first <= cjkTitle + 2f * density && it.first >= cjkTitle * 0.8f })
            // Artist bottom stays on (or within 4dp above) the play button's bottom.
            val playBottom = (top(play) + play.height).toFloat()
            assertTrue("artist bottom near play bottom @$dpi: $artistBaselines vs $playBottom",
                artistBaselines.all { it <= playBottom + 1.5f && it >= playBottom - 4f * density })
        }
    }

    // NATIVE graphics: glyph-top alignment needs real font metrics, like the fold heading tests.
    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun phoneLandscapePutsTitleAndCoverOnDeviceTopHalf() {
        // 40dp: tall punch-hole status bar (already clear). 24dp: standard status bar on
        // 16:9 / 18:9 phones -> the top line drops so it is >= 40dp below the screen top.
        for (statusBar in listOf(40, 24, 0)) assertPhoneLandscape(statusBar)
    }

    private fun assertPhoneLandscape(statusBar: Int) {
        val root = screen(710, 321)
        val body = root.findViewById<org.open2352.player.ui.layout.AdaptivePlaybackLayout>(R.id.screen_body)
        body.topSystemInset = { statusBar }
        val clearance = maxOf(0, 40 - statusBar)
        val title = root.findViewById<View>(R.id.app_title)
        val settings = root.findViewById<View>(R.id.btn_settings)
        val tray = root.findViewById<View>(R.id.btn_tray)
        val sleeve = root.findViewById<View>(R.id.sleeve)
        val play = root.findViewById<View>(R.id.btn_play)
        val next = root.findViewById<View>(R.id.btn_next)
        val list = root.findViewById<View>(R.id.track_list)
        for ((rotation, coverOnLeft) in listOf(android.view.Surface.ROTATION_90 to true,
            android.view.Surface.ROTATION_270 to false, android.view.Surface.ROTATION_90 to true)) {
            setRotation(root, rotation)
            relayout(root, 710, 321)
            assertEquals(org.open2352.player.ui.layout.AdaptiveLayoutPolicy.Mode.LANDSCAPE, body.paneLayout.mode)
            val split = if (coverOnLeft) left(list) - 28 else left(sleeve) - 28
            assertTrue("cover half narrower than half: $split", if (coverOnLeft) split < 355 else split > 355)
            val coverHalf = if (coverOnLeft) 0 until split else split until 710
            val otherHalf = if (coverOnLeft) split until 710 else 0 until split
            for (view in listOf(title, (settings as ViewGroup).getChildAt(0), (tray as ViewGroup).getChildAt(0), sleeve))
                assertTrue("$view in cover half at $rotation: ${left(view)}+${view.width} split=$split",
                    left(view) in coverHalf && left(view) + view.width - 1 in coverHalf)
            for (view in listOf(play, next, list))
                assertTrue("${root.resources.getResourceEntryName(view.id)} in other half at $rotation: ${left(view)}",
                    left(view) in otherHalf && left(view) + view.width - 1 in otherHalf)
            assertEquals("cover is square", sleeve.width, sleeve.height)
            assertTrue("cover is large: ${sleeve.width}", sleeve.width >= 200)
            assertTrue("cover below title", top(sleeve) >= top(title) + title.height)
            // Title row spans exactly the cover width: title left edge and tray right edge.
            assertEquals("title starts at cover left", left(sleeve), left(title))
            // Visible ink of both tray glyphs (read and eject) ends at the cover's right edge.
            val trayIcon = (tray as ViewGroup).getChildAt(0) as android.widget.ImageView
            for (res in listOf(R.drawable.ic_tray_read, R.drawable.ic_tray_eject)) {
                trayIcon.setImageResource(res)
                InkAlign.alignEnd(trayIcon) // what PlaybackScreen does after every icon swap
                assertEquals("${root.resources.getResourceEntryName(res)} ink ends at cover right",
                    (left(sleeve) + sleeve.width).toFloat(), inkRight(trayIcon), 0.75f)
            }
            // Small fixed gap under the title row; a real gap under the cover.
            val titleRowBottom = top(tray) + tray.height
            assertTrue("title->cover gap small: ${top(sleeve) - titleRowBottom}", top(sleeve) - titleRowBottom in 8..16)
            assertTrue("cover bottom gap: ${321 - top(sleeve) - sleeve.height}", 321 - top(sleeve) - sleeve.height >= 20)
            // Cover half is just cover + outer inset; the other half gets the rest.
            assertTrue("other half wider than cover half", list.width > sleeve.width)
            // Top line: the album-title row's visible top (title glyphs / icons) is level with
            // the play button's top, both on the body's top edge, so the cover rises with it.
            val settingsIcon = (settings as ViewGroup).getChildAt(0) as android.widget.ImageView
            val nowTitle = root.findViewById<android.widget.TextView>(R.id.now_title)
            val line = top(play).toFloat()
            // One visible top line: every glyph in the row starts exactly where the play button does.
            for ((name, inkTop) in listOf(
                "album title" to top(title) + InkAlign.textInkTop(title as android.widget.TextView),
                "settings" to top(settingsIcon) + InkAlign.topMargin(settingsIcon),
                "tray" to top(trayIcon) + InkAlign.topMargin(trayIcon),
                "now title" to top(nowTitle) + InkAlign.textInkTop(nowTitle)))
                assertEquals("$name ink top vs play top at $rotation", line, inkTop, 1f)
            // Title and artist scale together; artist baseline on the play button's bottom, and
            // title->artist gap equals artist->seek-track gap.
            val by = root.findViewById<android.widget.TextView>(R.id.now_by)
            val seek = root.findViewById<View>(R.id.seek_bar)
            val density = root.resources.displayMetrics.density
            assertTrue("title grown: ${nowTitle.textSize / density}", nowTitle.textSize / density >= 30f)
            val playBottom = (top(play) + play.height).toFloat()
            // Body ink (top .. baseline, descenders excluded) of the text actually shown.
            fun ref(v: android.widget.TextView) = InkAlign.bodyInk(v, v.textSize, v.text.ifBlank { "国lH" })
            val byBase = top(by) + by.baseline.toFloat()
            val (byInkTop, byInkBottom) = ref(by).let { byBase + it.first to byBase + it.second }
            assertEquals("artist ink bottom on play bottom (${by.text}) t=${nowTitle.textSize} a=${by.textSize} " +
                "titleInk=${ref(nowTitle)} byInk=${ref(by)} playTop=${top(play)} seek=${top(seek)}+${seek.height} d=$density",
                playBottom, byInkBottom, 2f)
            val titleInkBottom = top(play) + (ref(nowTitle).second - ref(nowTitle).first)
            val seekTop = top(seek) + seek.height / 2f - 1.5f * density
            assertEquals("title->artist gap == artist->seek gap sb=$statusBar rot=$rotation '${nowTitle.text}'/'${by.text}' " +
                "t=${nowTitle.textSize} a=${by.textSize} titleInk=${ref(nowTitle)} byInk=${ref(by)} titleTop=${top(nowTitle) + nowTitle.baseline + ref(nowTitle).first} play=${top(play)}",
                seekTop - byInkBottom, byInkTop - titleInkBottom, 1f)
            assertEquals("play button 40dp below the screen top (status bar $statusBar)",
                top(root.findViewById(R.id.screen_body)) + clearance, top(play))
            assertTrue("tracks below transport", top(list) >= top(next) + next.height)
            // Short height: tight vertical rhythm on the other half and at the top.
            val bodyView = root.findViewById<View>(R.id.screen_body)
            assertTrue("title near top: ${glyphTop(title) - top(bodyView)}", glyphTop(title) - top(bodyView) - clearance <= 15f)
            val elapsed = root.findViewById<View>(R.id.elapsed)
            val ripIcon = root.findViewById<View>(R.id.rip_icon)
            val tocTitle = root.findViewById<View>(R.id.toc_title)
            val timeToIcons = top(ripIcon) - (top(elapsed) + elapsed.height)
            val iconsToToc = top(tocTitle) - (top(ripIcon) + ripIcon.height)
            assertTrue("transport icons -> TOC: $iconsToToc", iconsToToc in 8..18)
            assertTrue("rip touch target kept", root.findViewById<View>(R.id.btn_rip).height >= 48)
            // Visible gaps: digit baseline -> icon box, icon box -> TOC cap top.
            val digitsBottom = top(elapsed) + (elapsed as android.widget.TextView).baseline
            val tocText = tocTitle as android.widget.TextView
            val tocBounds = android.graphics.Rect().also {
                tocText.paint.getTextBounds(tocText.text.toString(), 0, tocText.text.length, it) }
            val tocCapTop = top(tocText) + tocText.baseline + tocBounds.top.toFloat()
            val inkAbove = top(ripIcon) - digitsBottom
            val inkBelow = tocCapTop - (top(ripIcon) + ripIcon.height)
            assertEquals("transport centred (ink): $inkAbove vs $inkBelow", inkAbove.toFloat(), inkBelow, 1f)
            // Equalised to the larger gap: the TOC side is not pulled up into the icons' air.
            assertTrue("gaps take the larger value: $inkBelow", inkBelow >= 14f)
            assertTrue("tracks reach bottom", top(list) + list.height <= 321 && list.height >= 45)
            assertSame(play, root.findViewById(R.id.btn_play))
        }
        // Back to portrait restores the legacy phone layout and sleeve.
        setRotation(root, android.view.Surface.ROTATION_0)
        relayout(root, 400, 800)
        assertEquals(org.open2352.player.ui.layout.AdaptiveLayoutPolicy.Mode.COMPACT, body.paneLayout.mode)
        assertEquals(245, sleeve.width)
        assertTrue(top(list) > top(next) + next.height)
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
        val root = screen(600, 439)
        val play = root.findViewById<View>(R.id.btn_play)
        val list = root.findViewById<android.widget.ListView>(R.id.track_list)
        list.adapter = android.widget.ArrayAdapter(root.context, android.R.layout.simple_list_item_1, (1..60).map { "Track $it" })
        for ((width, height) in listOf(600 to 439, 400 to 180, 400 to 800, 600 to 439)) {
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
            for ((width, height) in listOf(600 to 439, 400 to 800)) {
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
