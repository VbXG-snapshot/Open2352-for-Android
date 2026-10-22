package org.open2352.player.ui

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.open2352.player.R
import org.open2352.player.ui.album.DiscAlbumSession
import org.open2352.player.ui.editor.AlbumEditor
import org.open2352.player.ui.playback.PlaybackScreen
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@GraphicsMode(GraphicsMode.Mode.LEGACY)
class AdaptivePresentersTest {
    private class Fixture {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get().apply {
            setTheme(R.style.Theme_Open2352); setContentView(R.layout.activity_main)
        }
        val root = activity.findViewById<View>(R.id.screen)
        val screen = PlaybackScreen(activity, root, false, Handler(Looper.getMainLooper())) { true }
        val album = DiscAlbumSession().apply { onTrackList(MainActivityFixture.disc()); updateAlbum("Original", "2001", "Jazz", "Artist", "Comment", "Composer", "2", null) }
        var saves = 0
        val editor = AlbumEditor(activity, album, screen.rows, screen.cardHost,
            screen.editScrim, activity.findViewById(R.id.edit_card), Handler(Looper.getMainLooper()),
            { 0xff009688.toInt() }, { false }, {}, {}, {}, {}, { saves++ })
        fun resize(width: Int, height: Int) {
            fun force(view: View) {
                view.forceLayout()
                if (view is android.view.ViewGroup) for (i in 0 until view.childCount) force(view.getChildAt(i))
            }
            repeat(3) {
                force(root)
                root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                root.layout(0, 0, width, height)
            }
        }
    }

    @Test fun residentCancelNeverRebindsAlbumAtOutgoingRaisedOffset() {
        for (rip in listOf(false, true)) {
            val f = Fixture(); f.resize(873, 903)
            val settings = ripSettings(f)
            if (rip) settings.open(f.activity.findViewById(R.id.btn_rip))
            else {
                f.editor.open(false, -1, null)
                f.root.findViewWithTag<EditText>("title").setText("Discard me")
            }
            f.resize(873, 903)
            val panel = f.screen.adaptiveLayout.residentEditorHost.getChildAt(0) as org.open2352.player.ui.overlay.ResidentPanelHost
            panel.setExpanded(true, false)
            assertTrue(panel.translationY < 0f)
            panel.restorePosition(true, .8f) // A queued geometry restore must not revive cancelled travel.
            f.activity.findViewById<View>(if (rip) R.id.rip_back else R.id.edit_cancel).performClick()
            f.screen.cardHost.refreshPresentation() // Same rebind that a root layout/post can trigger before the next animator frame.
            assertEquals("replacement must already be collapsed before its first layout; rip=$rip", 0f, panel.translationY, .01f)
            repeat(4) {
                f.resize(873, 903)
                org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(16))
                assertEquals("no stale animation/restore on frame $it; rip=$rip", 0f, panel.translationY, .01f)
            }
            assertEquals("Original", f.root.findViewWithTag<EditText>("title").text.toString())
            assertFalse(f.screen.cardHost.capturePresentation().explicit)
            assertEquals(0, f.saves)
            assertNull(settings.captureDraft())
        }
    }

    @Test fun bookDefaultsToFullAlbumContentWithoutModalAndUntouchedDefaultDoesNotFloat() {
        val f = Fixture(); f.resize(873, 903)
        val resident = f.screen.adaptiveLayout.residentEditorHost
        assertNotNull("book must host the existing album editor", resident.findViewById<View>(R.id.edit_fields))
        assertEquals("Original", resident.findViewWithTag<EditText>("title").text.toString())
        assertNotNull(resident.findViewWithTag<EditText>("composer"))
        assertNotNull(resident.findViewById<View>(R.id.edit_cover))
        assertEquals(View.GONE, f.screen.editScrim.visibility)
        f.resize(990, 640)
        assertEquals("untouched default is not an explicit modal session", View.GONE, f.screen.editScrim.visibility)
        assertEquals(0, f.saves)
    }

    @Test fun explicitDraftSurvivesBookWideCompactWithoutSaving() {
        val f = Fixture(); f.resize(873, 903)
        f.editor.open(false, -1, f.activity.findViewById(R.id.btn_edit_album))
        val input = f.root.findViewWithTag<EditText>("composer")
        input.setText("Unsaved composer")
        for ((w, h) in listOf(990 to 640, 400 to 800, 873 to 903)) {
            f.resize(w, h)
            assertSame(input, f.root.findViewWithTag<EditText>("composer"))
            assertEquals("Unsaved composer", input.text.toString())
        }
        assertEquals("Composer", f.album.composer)
        assertEquals(0, f.saves)
    }

    @Test fun expandedResidentMovesWholeNaturalFormAndKeepsTracksAccessible() {
        val f = Fixture(); f.resize(873, 903)
        val resident = f.screen.adaptiveLayout.residentEditorHost
        val initialTop = resident.top
        val panel = resident.getChildAt(0) as org.open2352.player.ui.overlay.ResidentPanelHost
        panel.setExpanded(true, animate = false); f.resize(873, 903)
        assertEquals("host does not jump or resize during card travel", initialTop, resident.top)
        assertTrue(panel.translationY < 0f)
        assertEquals(0, f.screen.adaptiveLayout.trackRegion.top)
        assertEquals(903, f.screen.adaptiveLayout.trackRegion.bottom)
        assertTrue(panel.isFocusable)
        assertEquals("no invented header above the original form", 1, panel.childCount)
        val card = panel.getChildAt(0)
        assertFalse(card is android.widget.ScrollView)
        assertEquals(0, card.top)
        assertEquals("natural surface ends with original form", card.height, panel.height)
        assertFalse("fields do not retain a nested scrolling viewport", f.root.findViewById<View>(R.id.edit_fields).parent is android.widget.ScrollView)
        val save = resident.findViewById<View>(R.id.edit_save)
        val pos = IntArray(2); save.getLocationInWindow(pos)
        assertTrue("save reachable in resident: ${pos[1]}", pos[1] >= 0 && pos[1] + save.height <= 895)
        panel.performAccessibilityAction(if (panel.expanded) android.view.accessibility.AccessibilityNodeInfo.ACTION_COLLAPSE else android.view.accessibility.AccessibilityNodeInfo.ACTION_EXPAND, null); f.resize(873, 903)
        assertEquals(initialTop, resident.top)
    }

    @Test fun originalCardDragExpandsWhileTextSelectionDoesNot() {
        val f = Fixture(); f.resize(873, 903)
        val panel = f.screen.adaptiveLayout.residentEditorHost.getChildAt(0) as org.open2352.player.ui.overlay.ResidentPanelHost
        fun event(action: Int, x: Float, y: Float) = android.view.MotionEvent.obtain(0, 10, action, x, y, 0)
        val down = event(android.view.MotionEvent.ACTION_DOWN, 8f, 16f)
        assertFalse(panel.onInterceptTouchEvent(down)); down.recycle()
        val move = event(android.view.MotionEvent.ACTION_MOVE, 8f, -40f)
        assertTrue(panel.onInterceptTouchEvent(move)); panel.onTouchEvent(move); move.recycle()
        assertTrue(panel.expanded)
        panel.setExpanded(false, animate = false); f.resize(873, 903)
        val input = f.root.findViewWithTag<EditText>("title")
        val rect = android.graphics.Rect(); input.getDrawingRect(rect); panel.offsetDescendantRectToMyCoords(input, rect)
        val textDown = event(android.view.MotionEvent.ACTION_DOWN, rect.centerX().toFloat(), rect.centerY().toFloat())
        panel.onInterceptTouchEvent(textDown); textDown.recycle()
        val textMove = event(android.view.MotionEvent.ACTION_MOVE, rect.centerX().toFloat(), rect.centerY() - 40f)
        assertFalse("input selection must not become a card drag", panel.onInterceptTouchEvent(textMove)); textMove.recycle()
        assertFalse(panel.expanded)
    }

    @Test @Config(sdk = [35]) @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun residentRootDispatchCanDragDownFromRaisedAreaAndKeepOffset() {
        val f = Fixture(); f.resize(873, 903)
        val panel = f.screen.adaptiveLayout.residentEditorHost.getChildAt(0) as org.open2352.player.ui.overlay.ResidentPanelHost
        panel.setExpanded(true, animate = false)
        val start = panel.translationY
        val position = IntArray(2); panel.getLocationInWindow(position)
        val rootPosition = IntArray(2); f.root.getLocationInWindow(rootPosition)
        val x = (position[0] - rootPosition[0] + 4).toFloat()
        val y = (position[1] - rootPosition[1] + 20).toFloat().coerceAtLeast(20f)
        assertTrue("gesture starts above resting card hit rectangle", y < panel.top)
        fun dispatch(action: Int, at: Float) {
            val event = android.view.MotionEvent.obtain(0, 10, action, x, at, 0)
            f.root.dispatchTouchEvent(event); event.recycle()
        }
        dispatch(android.view.MotionEvent.ACTION_DOWN, y)
        dispatch(android.view.MotionEvent.ACTION_MOVE, y + 40)
        dispatch(android.view.MotionEvent.ACTION_UP, y + 40)
        assertEquals("root-dispatched downward drag moves whole card", start + 40, panel.translationY, .01f)
        f.resize(873, 903)
        assertEquals("layout must retain released offset", start + 40, panel.translationY, .01f)
    }

    @Test fun residentRaisedBottomClearsSafeRootBottomAfterRelayout() {
        val f = Fixture()
        f.root.setPadding(0, 24, 0, 32)
        f.resize(873, 963)
        val panel = f.screen.adaptiveLayout.residentEditorHost.getChildAt(0) as org.open2352.player.ui.overlay.ResidentPanelHost
        panel.setExpanded(true, animate = false)
        f.resize(873, 963)
        val position = IntArray(2); panel.getLocationInWindow(position)
        val rootPosition = IntArray(2); f.root.getLocationInWindow(rootPosition)
        assertTrue("card bottom must clear safe bottom by 8dp: ${position[1] + panel.height}",
            position[1] + panel.height <= rootPosition[1] + 963 - 32 - 8)
    }

    @Test fun wideTrackInvocationStaysInTrackPaneAfterResizeAndIme() {
        val f = Fixture(); f.resize(990, 640)
        val anchor = f.activity.findViewById<View>(R.id.track_list)
        f.editor.open(false, -1, anchor)
        f.resize(1000, 640)
        val scrim = f.screen.editScrim
        assertEquals(0, scrim.left)
        assertEquals(450, scrim.width)
        val card = f.activity.findViewById<View>(R.id.edit_card)
        val pos = IntArray(2); card.getLocationInWindow(pos)
        assertTrue(pos[0] + card.width <= 450)
        assertEquals(View.VISIBLE, scrim.visibility)
    }

    @Test fun ripFullDraftMovesBetweenSurfacesWithoutCommitOrStart() {
        val f = Fixture(); f.resize(873, 903)
        var commits = 0; var starts = 0; var cancels = 0
        val settings = org.open2352.player.ui.ripping.RipSettingsCard(f.activity, f.screen.cardHost,
            f.screen.ripScrim, f.activity.findViewById(R.id.rip_card), f.activity.findViewById(R.id.rip_menu),
            f.activity.findViewById(R.id.rip_menu_items),
            { org.open2352.player.ui.appearance.AccentColors(0xff009688.toInt(), -1) }, { false },
            { commits++ }, {}, { starts++ }, { cancels++ })
        settings.open(f.activity.findViewById(R.id.btn_rip))
        f.resize(873, 903)
        f.activity.findViewById<View>(R.id.spin_format_btn).performClick()
        f.activity.findViewById<android.widget.LinearLayout>(R.id.rip_menu_items).getChildAt(0).performClick()
        val format = f.activity.findViewById<android.widget.TextView>(R.id.spin_format_value)
        assertEquals("FLAC", format.text.toString())
        for ((w, h) in listOf(990 to 640, 400 to 800, 873 to 903)) {
            f.resize(w, h)
            assertSame(format, f.activity.findViewById(R.id.spin_format_value))
            assertEquals("FLAC", format.text.toString())
            assertNotNull(f.activity.findViewById<View>(R.id.spin_mode_btn))
        }
        assertEquals(0, commits); assertEquals(0, starts); assertEquals(0, cancels)
        f.activity.findViewById<View>(R.id.rip_apply).performClick()
        assertEquals(1, commits); assertEquals(0, starts)
    }

    @Test fun passiveAlbumRefreshesMetadataAndDisappearsWhenDiscLeaves() {
        val f = Fixture(); f.resize(873, 903)
        f.album.updateAlbum("Updated", "2002", "Rock", "New artist", "New comment", "New composer", "3", null)
        f.screen.cardHost.refreshPresentation()
        assertEquals("Updated", f.root.findViewWithTag<EditText>("title").text.toString())
        f.album.clearDisc(); f.screen.cardHost.refreshPresentation()
        assertNull(f.editor.captureDraft())
    }

    @Test fun noDiscLeavesNoVisibleResidentSurfaceAndNewDiscRestoresFullForm() {
        val f = Fixture(); f.resize(873, 903)
        val host = f.screen.adaptiveLayout.residentEditorHost
        val panel = host.getChildAt(0)
        f.album.clearDisc(); f.screen.cardHost.refreshPresentation(); f.resize(873, 903)
        assertEquals("empty panel must not paint a giant blank surface", View.GONE, panel.visibility)
        assertEquals(0, (panel as android.view.ViewGroup).childCount)
        f.album.onTrackList(MainActivityFixture.disc())
        f.screen.cardHost.refreshPresentation(); f.resize(873, 903)
        assertEquals(View.VISIBLE, panel.visibility)
        assertNotNull(host.findViewById<View>(R.id.edit_cover))
        assertNotNull(host.findViewWithTag<EditText>("composer"))
        assertEquals(host.findViewById<View>(R.id.edit_card).height, panel.height)
        val transport = f.activity.findViewById<View>(R.id.btn_rip).parent.parent as View
        val loc = IntArray(2); transport.getLocationInWindow(loc)
        assertEquals("dock follows actual transport + 12", loc[1] + transport.height + 12, panel.top)
    }

    @Test fun presentationRestoresIntermediateDragInsteadOfBooleanEndpoint() {
        val f = Fixture(); f.resize(873, 903)
        val panel = f.screen.adaptiveLayout.residentEditorHost.getChildAt(0) as org.open2352.player.ui.overlay.ResidentPanelHost
        for ((action, y) in listOf(android.view.MotionEvent.ACTION_DOWN to 100f, android.view.MotionEvent.ACTION_MOVE to 45f)) {
            val event = android.view.MotionEvent.obtain(0, 10, action, 8f, y, 0)
            panel.onTouchEvent(event); event.recycle()
        }
        val snapshot = f.screen.cardHost.capturePresentation()
        panel.setExpanded(false, animate = false)
        f.screen.cardHost.restorePresentation(snapshot); f.resize(873, 903)
        assertEquals(-55f, panel.translationY, .01f)
    }

    @Test fun fullAlbumSnapshotRestoresUncommittedFieldsWithoutPublishing() {
        val f = Fixture(); f.resize(873, 903)
        f.root.findViewWithTag<EditText>("comment").setText("draft comment")
        f.root.findViewWithTag<EditText>("disc").setText("4")
        val draft = f.editor.captureDraft()!!
        f.editor.close(null)
        f.editor.restoreDraft(draft, f.activity.findViewById(R.id.btn_edit_album))
        assertEquals("draft comment", f.root.findViewWithTag<EditText>("comment").text.toString())
        assertEquals("4", f.root.findViewWithTag<EditText>("disc").text.toString())
        assertEquals("Comment", f.album.comment)
        assertEquals(0, f.saves)
        f.resize(990, 640)
        assertEquals(View.VISIBLE, f.screen.editScrim.visibility)
    }

    @Test fun passiveSnapshotRestoreDoesNotBecomeExplicitAndUserTypingDoes() {
        val f = Fixture(); f.resize(873, 903)
        val draft = f.editor.captureDraft()!!
        assertFalse(draft.explicit)
        f.editor.restoreDraft(draft, null)
        assertFalse(f.editor.captureDraft()!!.explicit)
        f.resize(990, 640)
        assertEquals(View.GONE, f.screen.editScrim.visibility)
        f.resize(873, 903)
        f.root.findViewWithTag<EditText>("title").setText("Actually edited")
        f.resize(990, 640)
        assertEquals(View.VISIBLE, f.screen.editScrim.visibility)
    }

    @Test fun focusedEditorAndSaveStayReachableInShortWideImeViewport() {
        val f = Fixture(); f.resize(990, 640)
        @Suppress("DEPRECATION")
        f.activity.resources.updateConfiguration(android.content.res.Configuration(f.activity.resources.configuration).apply {
            screenWidthDp = 990; screenHeightDp = 640
        }, f.activity.resources.displayMetrics)
        f.screen.adaptiveLayout.windowLayoutController = org.open2352.player.ui.layout.WindowLayoutController(f.activity)
        f.editor.open(false, -1, f.activity.findViewById(R.id.btn_edit_album))
        val input = f.root.findViewWithTag<EditText>("disc")
        input.requestFocus()
        f.resize(990, 180)
        val card = f.activity.findViewById<View>(R.id.edit_card)
        val scroll = card.parent as android.widget.ScrollView
        assertTrue("resizing must retain field focus", input.hasFocus())
        // ScrollView.fullScroll may intentionally move focus to the last focusable child.
        scroll.fullScroll(View.FOCUS_DOWN)
        val save = f.activity.findViewById<View>(R.id.edit_save)
        val location = IntArray(2); save.getLocationInWindow(location)
        assertTrue("save above keyboard: ${location[1]}", location[1] >= 0 && location[1] + save.height <= 180)
    }

    @Test fun residentFocusedInputAndActionsRemainReachableAboveIme() {
        val f = Fixture(); f.resize(873, 903)
        @Suppress("DEPRECATION")
        f.activity.resources.updateConfiguration(android.content.res.Configuration(f.activity.resources.configuration).apply {
            screenWidthDp = 873; screenHeightDp = 903
        }, f.activity.resources.displayMetrics)
        f.screen.adaptiveLayout.windowLayoutController = org.open2352.player.ui.layout.WindowLayoutController(f.activity)
        val input = f.root.findViewWithTag<EditText>("disc")
        input.requestFocus(); input.setText("draft disc")
        f.resize(873, 500)
        org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()
        f.resize(873, 500)
        val pos = IntArray(2); input.getLocationInWindow(pos)
        assertTrue("focused input above IME: ${pos[1]}..${pos[1] + input.height}", pos[1] >= f.screen.adaptiveLayout.residentEditorHost.top && pos[1] + input.height <= 500)
        assertEquals("draft disc", input.text.toString())
    }

    @Test fun wideOriginalPlayerAnchorAndPaneSurviveImeViewportChange() {
        val f = Fixture(); f.resize(990, 640)
        @Suppress("DEPRECATION")
        f.activity.resources.updateConfiguration(android.content.res.Configuration(f.activity.resources.configuration).apply {
            screenWidthDp = 990; screenHeightDp = 640
        }, f.activity.resources.displayMetrics)
        f.screen.adaptiveLayout.windowLayoutController = org.open2352.player.ui.layout.WindowLayoutController(f.activity)
        f.editor.open(false, -1, f.activity.findViewById(R.id.btn_edit_album))
        for (height in listOf(400, 180, 640)) {
            f.resize(990, height)
            val scrim = f.screen.editScrim
            assertEquals(446, scrim.left)
            assertEquals(544, scrim.width)
            val cardScroll = (f.activity.findViewById<View>(R.id.edit_card).parent as View)
            assertTrue("float bounded above IME", cardScroll.top >= 0 && cardScroll.bottom <= height)
        }
    }

    private fun ripSettings(f: Fixture) = org.open2352.player.ui.ripping.RipSettingsCard(f.activity, f.screen.cardHost,
        f.screen.ripScrim, f.activity.findViewById(R.id.rip_card), f.activity.findViewById(R.id.rip_menu),
        f.activity.findViewById(R.id.rip_menu_items),
        { org.open2352.player.ui.appearance.AccentColors(0xff009688.toInt(), -1) }, { false }, {}, {}, {}, {})

    private fun openFormatMenu(f: Fixture) {
        f.activity.findViewById<View>(R.id.spin_format_btn).performClick()
        f.root.viewTreeObserver.dispatchOnPreDraw()
        assertEquals(View.VISIBLE, f.activity.findViewById<View>(R.id.rip_menu).visibility)
    }

    @Test @Config(sdk = [35]) @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun dropdownOutsideRootTouchesDismissOnlyMenuAndItemsStillSelect() {
        val f = Fixture(); f.resize(873, 903)
        val settings = ripSettings(f)
        settings.open(f.activity.findViewById(R.id.btn_rip)); f.resize(873, 903)
        val menu = f.activity.findViewById<View>(R.id.rip_menu)
        var underlyingClicks = 0
        f.activity.findViewById<View>(R.id.rip_confirm).setOnClickListener { underlyingClicks++ }
        f.activity.findViewById<View>(R.id.btn_rip).setOnClickListener { underlyingClicks++ }
        fun tap(view: View, blank: Boolean = false) {
            val location = IntArray(2); view.getLocationInWindow(location)
            val origin = IntArray(2); f.root.getLocationInWindow(origin)
            val x = location[0] - origin[0] + if (blank) 2f else view.width / 2f
            val y = location[1] - origin[1] + if (blank) 2f else view.height / 2f
            val time = android.os.SystemClock.uptimeMillis()
            for (action in listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_UP)) {
                val event = android.view.MotionEvent.obtain(time, time + 10, action, x, y, 0)
                f.root.dispatchTouchEvent(event); event.recycle()
            }
        }
        fun settle() {
            val selector = settings.javaClass.getDeclaredField("selectorMenu").apply { isAccessible = true }.get(settings)
            (selector.javaClass.getDeclaredField("animator").apply { isAccessible = true }
                .get(selector) as? android.animation.ValueAnimator)?.end()
        }
        for ((width, height) in listOf(873 to 903, 990 to 640, 400 to 800)) {
            f.resize(width, height); settle(); f.resize(width, height)
            if (width == 873) {
                (f.activity.findViewById<View>(R.id.rip_card).parent as org.open2352.player.ui.overlay.ResidentPanelHost)
                    .setExpanded(true, animate = false)
                f.resize(width, height)
            }
            for (id in listOf(R.id.spin_format_btn, R.id.spin_speed_btn, R.id.spin_compress_btn, R.id.spin_mode_btn)) {
                for (target in listOf(R.id.rip_card, R.id.track_list, R.id.rip_confirm, R.id.btn_rip)) {
                    f.activity.findViewById<View>(id).performClick()
                    f.resize(width, height); f.root.viewTreeObserver.dispatchOnPreDraw(); settle(); f.resize(width, height)
                    assertEquals(View.VISIBLE, menu.visibility)
                    val targetView = f.activity.findViewById<View>(target)
                    val point = IntArray(2); targetView.getLocationInWindow(point)
                    val blank = target == R.id.rip_card || target == R.id.track_list
                    val popup = android.graphics.Rect(); menu.getGlobalVisibleRect(popup)
                    if (popup.contains(point[0] + if (blank) 2 else targetView.width / 2,
                            point[1] + if (blank) 2 else targetView.height / 2)) {
                        // A covered control is a menu-item tap, not an outside tap.
                        settings.handleBack(); settle(); continue
                    }
                    tap(targetView, blank)
                    settle()
                    assertEquals("outside target $target must dismiss dropdown at $width", View.GONE, menu.visibility)
                    assertNotNull("outside touch must retain form", settings.captureDraft())
                    assertEquals("dismissal must not activate underlying controls", 0, underlyingClicks)
                }
            }
            openFormatMenu(f); f.resize(width, height); settle(); f.resize(width, height)
            f.activity.findViewById<android.widget.LinearLayout>(R.id.rip_menu_items).getChildAt(0).performClick()
            settle()
            assertEquals("FLAC", settings.captureDraft()!!.format)
            assertEquals(View.GONE, menu.visibility)
            openFormatMenu(f); assertTrue(settings.handleBack()); settle()
            assertEquals(View.GONE, menu.visibility)
            assertNotNull(settings.captureDraft())
        }
    }

    @Test fun dropdownKeepsButtonBoundsAfterRootLayoutInsteadOfBecomingPaneScrim() {
        val f = Fixture(); f.resize(873, 903)
        ripSettings(f).open(f.activity.findViewById(R.id.btn_rip)); f.resize(873, 903)
        openFormatMenu(f)
        val anchor = f.activity.findViewById<View>(R.id.spin_format_btn)
        val menu = f.activity.findViewById<View>(R.id.rip_menu)
        val before = menu.layoutParams as FrameLayout.LayoutParams
        val width = before.width; val left = before.leftMargin
        // A real root bounds change invokes CardHost's fallback overlay placement loop.
        f.resize(873, 904)
        val after = menu.layoutParams as FrameLayout.LayoutParams
        assertEquals("dropdown must not become a pane-sized scrim", width, after.width)
        assertEquals(anchor.width, after.width)
        assertEquals(left, after.leftMargin)
        assertEquals("two 48dp rows plus 8dp top/bottom padding", 112, after.height)
    }

    @Test fun dropdownUsesViewportBottomFallbackWithoutShrinkingItsRows() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val root = FrameLayout(activity)
        activity.setContentView(root)
        val anchor = View(activity)
        root.addView(anchor, FrameLayout.LayoutParams(120, 48).apply { leftMargin = 40; topMargin = 150 })
        val menu = android.widget.ScrollView(activity)
        val items = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(0, 8, 0, 8)
            repeat(5) { addView(View(activity), android.widget.LinearLayout.LayoutParams(-1, 48)) }
        }
        menu.addView(items); root.addView(menu)
        root.measure(View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(300, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, 400, 300)
        val host = org.open2352.player.ui.overlay.CardHost(root, anchor)
        host.placeMenu(menu, items, anchor)
        val params = menu.layoutParams as FrameLayout.LayoutParams
        assertEquals(120, params.width)
        assertEquals(40, params.leftMargin)
        assertEquals(240, params.height)
        assertEquals("reference viewport bottom minus height minus 8", 52, params.topMargin)
    }

    @Test fun openRipMenuDismissesWhenItsAnchorMigratesAcrossModes() {
        val f = Fixture(); f.resize(873, 903)
        ripSettings(f).open(f.activity.findViewById(R.id.btn_rip)); f.resize(873, 903)
        for ((w, h) in listOf(990 to 640, 400 to 800, 873 to 903)) {
            openFormatMenu(f)
            f.resize(w, h); f.root.viewTreeObserver.dispatchOnPreDraw()
            assertEquals("stale dropdown after migration to $w x $h", View.GONE, f.activity.findViewById<View>(R.id.rip_menu).visibility)
            openFormatMenu(f)
            val menu = f.activity.findViewById<View>(R.id.rip_menu)
            val params = menu.layoutParams as FrameLayout.LayoutParams
            val paneLeft = if (w == 990) 445 else 0
            assertTrue("reopened menu stays inside invoking pane", params.leftMargin >= paneLeft && params.leftMargin + params.width <= w)
            assertTrue("reopened menu stays inside viewport", params.topMargin >= 0 && params.topMargin + params.height <= h)
            // Close without waiting for its animation before the next iteration opens it again.
            f.activity.findViewById<View>(R.id.spin_format_btn).performClick()
        }
    }

    @Test fun openRipMenuDismissesWhenResidentExpansionMovesAnchor() {
        val f = Fixture(); f.resize(873, 903)
        ripSettings(f).open(f.activity.findViewById(R.id.btn_rip)); f.resize(873, 903)
        openFormatMenu(f)
        val panel = f.screen.adaptiveLayout.residentEditorHost.getChildAt(0) as org.open2352.player.ui.overlay.ResidentPanelHost
        panel.setExpanded(true, animate = false); f.resize(873, 903); f.root.viewTreeObserver.dispatchOnPreDraw()
        assertEquals(View.GONE, f.activity.findViewById<View>(R.id.rip_menu).visibility)
    }

    @Test fun openRipMenuDismissesWhenContinuousCardDragMovesAnchor() {
        val f = Fixture(); f.resize(873, 903)
        ripSettings(f).open(f.activity.findViewById(R.id.btn_rip)); f.resize(873, 903)
        openFormatMenu(f)
        val panel = f.activity.findViewById<View>(R.id.rip_card).parent as org.open2352.player.ui.overlay.ResidentPanelHost
        for ((action, y) in listOf(android.view.MotionEvent.ACTION_DOWN to 100f, android.view.MotionEvent.ACTION_MOVE to 50f)) {
            val event = android.view.MotionEvent.obtain(0, 10, action, 8f, y, 0)
            panel.onTouchEvent(event); event.recycle()
        }
        assertEquals(-50f, panel.translationY, .01f)
        f.root.viewTreeObserver.dispatchOnPreDraw()
        assertEquals(View.GONE, f.activity.findViewById<View>(R.id.rip_menu).visibility)
    }

    @Test fun aboutRetainsRequestedHeightAndWeightedPagesWithinPane() {
        val f = Fixture(); f.resize(990, 640)
        val card = f.activity.findViewById<View>(R.id.about_card)
        val scrim = f.activity.findViewById<View>(R.id.about_scrim)
        val about = org.open2352.player.ui.about.AboutCard(f.activity, f.screen.cardHost, scrim, card,
            Handler(Looper.getMainLooper()), { false }, { "Open2352" })
        val title = f.activity.findViewById<android.widget.TextView>(R.id.app_title)
        // Invoke the private title-hold continuation without advancing unrelated window traversals.
        about.javaClass.getDeclaredMethod("open", View::class.java).apply { isAccessible = true }.invoke(about, title)
        f.screen.cardHost.javaClass.getDeclaredMethod("place", View::class.java, View::class.java, View::class.java)
            .apply { isAccessible = true }.invoke(f.screen.cardHost, card, scrim, title)
        f.resize(990, 640)
        assertEquals("About's explicit two-thirds height", 395, card.height)
        assertEquals(395, card.findViewById<View>(R.id.about_home).height)
        card.findViewById<View>(R.id.about_btn_license).performClick(); f.resize(990, 640)
        val detail = card.findViewById<View>(R.id.about_detail)
        val actions = card.findViewById<View>(R.id.about_actions)
        assertTrue(detail.height > 0)
        assertEquals(card.height, detail.height + actions.height)
        assertTrue(card.findViewById<android.widget.TextView>(R.id.about_detail_legal).text.isNotEmpty())
        f.resize(990, 180)
        // Apply the child layout requested at the end of the manually driven overlay layout.
        fun layoutScrim() {
            scrim.measure(View.MeasureSpec.makeMeasureSpec(scrim.layoutParams.width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(scrim.layoutParams.height, View.MeasureSpec.EXACTLY))
            scrim.layout(scrim.left, scrim.top, scrim.left + scrim.measuredWidth, scrim.top + scrim.measuredHeight)
        }
        layoutScrim()
        assertTrue("explicit height bounded above IME: ${card.height}", card.height <= 164)
        f.resize(990, 640)
        layoutScrim()
        assertEquals("resize must not replace requested height with last measured height", 395, card.height)
    }

    @Test @Config(shadows = [RevealsTest.RevealFactory::class])
    fun registeredFormsRetainRevealAndCompletionTimingInCompactAndWide() {
        for ((width, height) in listOf(400 to 800, 990 to 640)) {
            val f = Fixture(); f.resize(width, height)
            val card = f.activity.findViewById<View>(R.id.edit_card)
            var shown = 0; var closed = 0
            RevealsTest.RevealFactory.animation = null
            f.screen.cardHost.show(f.screen.editScrim, card, f.activity.findViewById(R.id.btn_edit_album), IntArray(2), Runnable { shown++ })
            assertEquals("shown waits for placement/pre-draw", 0, shown)
            org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()
            f.resize(width, height); f.root.viewTreeObserver.dispatchOnPreDraw()
            assertEquals(1, shown)
            assertNotNull("normal modal open uses circular reveal", RevealsTest.RevealFactory.animation)
            assertTrue(RevealsTest.RevealFactory.end > RevealsTest.RevealFactory.start)
            RevealsTest.RevealFactory.animation!!.end()
            f.screen.cardHost.close(f.screen.editScrim, card, IntArray(2), Runnable {
                assertEquals(View.GONE, f.screen.editScrim.visibility)
                closed++
            })
            assertEquals("completion waits for close reveal", 0, closed)
            assertEquals(View.VISIBLE, f.screen.editScrim.visibility)
            assertEquals(0f, RevealsTest.RevealFactory.end, 0f)
            RevealsTest.RevealFactory.animation!!.end()
            assertEquals(1, closed)
        }
    }

    @Test @Config(shadows = [RevealsTest.RevealFactory::class])
    fun oldEditorCloseCannotClearReplacementRipOwnershipAfterBookMigration() {
        val f = Fixture(); f.resize(990, 640)
        f.editor.open(false, -1, f.activity.findViewById(R.id.btn_edit_album))
        var completions = 0
        f.editor.close(Runnable { completions++ })
        val oldClose = RevealsTest.RevealFactory.animation!!
        oldClose.pause()
        val settings = ripSettings(f)
        settings.open(f.activity.findViewById(R.id.btn_rip))
        f.resize(873, 903)
        val panel = f.screen.adaptiveLayout.residentEditorHost.getChildAt(0) as org.open2352.player.ui.overlay.ResidentPanelHost
        panel.setExpanded(true, animate = false); f.resize(873, 903)
        oldClose.end()
        assertEquals(1, completions)
        assertEquals("replacement retains ownership", R.id.rip_card, f.screen.cardHost.capturePresentation().cardId)
        assertTrue(f.screen.cardHost.capturePresentation().explicit)
        assertTrue("old close must not collapse replacement", panel.expanded)
        assertEquals(View.VISIBLE, panel.visibility)
        f.resize(400, 800)
        assertEquals(View.VISIBLE, f.screen.ripScrim.visibility)
        f.resize(873, 903)
        assertNotNull(f.screen.adaptiveLayout.residentEditorHost.findViewById<View>(R.id.rip_card))
        var closed = 0
        settings.close(Runnable { closed++ })
        assertEquals(1, closed)
        assertNull(settings.captureDraft())
    }

    @Test @Config(shadows = [RevealsTest.RevealFactory::class])
    fun oldCloseCannotHideOrDisownSameFormReopenedSession() {
        val f = Fixture(); f.resize(400, 800)
        f.editor.open(false, -1, f.activity.findViewById(R.id.btn_edit_album))
        var completions = 0
        f.editor.close(Runnable { completions++ })
        val oldClose = RevealsTest.RevealFactory.animation!!
        oldClose.pause()
        f.editor.open(false, -1, f.activity.findViewById(R.id.btn_edit_album))
        f.root.findViewWithTag<EditText>("title").setText("Replacement draft")
        f.resize(873, 903)
        oldClose.end()
        assertEquals(1, completions)
        assertEquals(R.id.edit_card, f.screen.cardHost.capturePresentation().cardId)
        assertTrue(f.screen.cardHost.capturePresentation().explicit)
        val card = f.activity.findViewById<View>(R.id.edit_card)
        assertEquals(View.VISIBLE, card.visibility)
        assertEquals(View.VISIBLE, (card.parent as View).visibility)
        assertNotNull(f.screen.adaptiveLayout.residentEditorHost.findViewById<View>(R.id.edit_card))
        assertEquals("Replacement draft", f.root.findViewWithTag<EditText>("title").text.toString())
        f.resize(990, 640)
        assertEquals(View.VISIBLE, f.screen.editScrim.visibility)
        f.resize(873, 903)
        f.editor.close(null)
        assertFalse(f.screen.cardHost.capturePresentation().explicit)
    }

    @Test fun aboutGuardAllowsPassiveBookButBlocksExplicitResidentSessions() {
        val f = Fixture(); f.resize(873, 903)
        assertFalse(f.screen.cardHost.anyVisible(f.screen.ripScrim, f.screen.editScrim))
        f.editor.open(false, -1, f.activity.findViewById(R.id.btn_edit_album))
        assertEquals(View.GONE, f.screen.editScrim.visibility)
        assertTrue("explicit resident editor must guard About", f.screen.cardHost.anyVisible(f.screen.ripScrim, f.screen.editScrim))
        f.editor.close(null)
        ripSettings(f).open(f.activity.findViewById(R.id.btn_rip)); f.resize(873, 903)
        assertEquals(View.GONE, f.screen.ripScrim.visibility)
        assertTrue("resident ripping settings must guard About", f.screen.cardHost.anyVisible(f.screen.ripScrim, f.screen.editScrim))
    }

    @Test @Config(sdk = [35]) @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun residentSurfaceOwnsUnclippedOffsetShadowWithoutExtraHeader() {
        val f = Fixture(); f.resize(873, 903)
        val host = f.screen.adaptiveLayout.residentEditorHost
        val panel = host.getChildAt(0) as org.open2352.player.ui.overlay.ResidentPanelHost
        assertEquals("only the original form occupies the card", 1, panel.childCount)
        assertNotNull("raised surface needs an outline-producing background", panel.background)
        assertEquals("explicit CSS layers must not double with native shadow", 0f, panel.elevation, 0f)
        panel.background.setBounds(0, 0, panel.width, panel.height)
        val outline = android.graphics.Outline(); panel.background.getOutline(outline)
        assertFalse("outline for ${panel.width}x${panel.height}, background=${panel.background}", outline.isEmpty)
        assertEquals(2f, outline.radius, 0f)
        assertFalse(host.clipChildren); assertFalse(host.clipToPadding)
        assertFalse(panel.clipChildren); assertFalse(panel.clipToPadding)
        val card = f.activity.findViewById<View>(R.id.edit_card)
        assertEquals("shadow belongs outside the scroll viewport", 0f, card.elevation, 0f)
        assertSame(panel, card.parent)
        f.resize(990, 640)
        f.editor.open(false, -1, f.activity.findViewById(R.id.btn_edit_album))
        assertEquals("modal retains its own elevation", 24f, card.elevation, 0f)
    }

    @Test fun aboutUsesRightPaneAndItsHeightInBookAndWide() {
        for ((width, height, left, wantedHeight) in listOf(listOf(873, 903, 393, 427), listOf(990, 640, 446, 395), listOf(400, 800, 0, 427))) {
            val f = Fixture(); f.resize(width, height)
            val card = f.activity.findViewById<View>(R.id.about_card)
            val scrim = f.activity.findViewById<View>(R.id.about_scrim)
            val about = org.open2352.player.ui.about.AboutCard(f.activity, f.screen.cardHost, scrim, card,
                Handler(Looper.getMainLooper()), { false }, { "Open2352" })
            val title = f.activity.findViewById<View>(R.id.app_title)
            about.javaClass.getDeclaredMethod("open", View::class.java).apply { isAccessible = true }.invoke(about, title)
            f.screen.cardHost.javaClass.getDeclaredMethod("place", View::class.java, View::class.java, View::class.java)
                .apply { isAccessible = true }.invoke(f.screen.cardHost, card, scrim, title)
            f.resize(width, height)
            assertEquals("scrim excludes tracks", left, scrim.left)
            assertEquals(width - left, scrim.width)
            assertEquals("BOOK modal covers the whole player column, including dock", height, scrim.height)
            assertEquals(wantedHeight, card.height)
            assertEquals(width - left - 56, card.width)
            assertNotNull(card.findViewById<View>(R.id.about_btn_third))
        }
    }

    @Test fun aboutAlwaysRemainsFloatingAndNeverReparentsIntoBookResident() {
        val f = Fixture(); f.resize(873, 903)
        val about = f.activity.findViewById<View>(R.id.about_card)
        assertSame(f.activity.findViewById<FrameLayout>(R.id.about_scrim), about.parent)
        assertNull(f.screen.adaptiveLayout.residentEditorHost.findViewById<View>(R.id.about_card))
    }
}
