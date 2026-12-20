package org.open2352.player.ui

import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.open2352.player.R
import org.robolectric.*
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class TrackAdapterTest {
    @Before fun theme() { RuntimeEnvironment.getApplication().setTheme(R.style.Theme_Open2352) }

    @Test fun progressWithoutACoverUsesTheActiveTheme() {
        val app = RuntimeEnvironment.getApplication()
        val adapter = TrackAdapter(app, listOf(TrackAdapter.Row().apply { frac = .5f }), null)
        val row = adapter.getView(0, null, null)
        assertEquals(ThemeUtils.themeColor(app, android.R.attr.colorAccent),
            row.findViewById<TextView>(R.id.track_dur).currentTextColor)
    }

    @Test fun mixedFontsSurviveRowRecyclingAndCurrentWeightChanges() {
        val app = RuntimeEnvironment.getApplication()
        Fonts.init(app)
        val adapter = TrackAdapter(app, listOf(
            TrackAdapter.Row().apply { title = "中文 Track" },
            TrackAdapter.Row().apply { title = "另一曲 Song" }
        ), null)
        adapter.setCurrentIndex(0)
        val view = adapter.getView(0, null, null)
        val name = view.findViewById<TextView>(R.id.track_name)
        assertSame(Fonts.sans(700), name.typeface)
        assertTrue(name.text is android.text.Spanned)
        assertTrue((name.text as android.text.Spanned).getSpans(0, name.length(), android.text.style.MetricAffectingSpan::class.java).isNotEmpty())
        adapter.getView(1, view, null)
        assertSame(Fonts.sans(400), name.typeface)
        assertEquals("另一曲 Song", name.text.toString())
        assertSame(Fonts.sans(400), view.findViewById<TextView>(R.id.track_idx).typeface)
        assertSame(Fonts.sans(400), view.findViewById<TextView>(R.id.track_dur).typeface)
    }

    // Missing node semantics or stale bind captures must fail on real recycled rows.
    @Test @Config(sdk = [21, 28]) fun recycledRowsExposeTrackActionsAndCurrentCheckedState() {
        val first = TrackAdapter.Row().apply { title = "first" }
        val second = TrackAdapter.Row().apply { title = "second"; pick = true }
        val adapter = TrackAdapter(RuntimeEnvironment.getApplication(), listOf(first, second), null)
        adapter.setRipMode(true)
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        val controller = Robolectric.buildActivity(android.app.Activity::class.java).setup()
        val row = adapter.getView(0, null, null)
        controller.get().setContentView(row)
        val edit = row.findViewById<View>(R.id.track_edit)
        val pick = row.findViewById<View>(R.id.track_pick)
        assertEquals("编辑音轨 1：first", edit.createAccessibilityNodeInfo().contentDescription.toString())
        var node = pick.createAccessibilityNodeInfo()
        assertEquals("选择音轨 1：first", node.contentDescription.toString())
        assertTrue(node.isCheckable); assertFalse(node.isChecked)
        adapter.getView(1, row, null)
        node = pick.createAccessibilityNodeInfo()
        assertEquals("选择音轨 2：second", node.contentDescription.toString())
        assertTrue(node.isChecked)
        assertEquals("编辑音轨 2：second", edit.contentDescription.toString())
        second.pick = false
        adapter.getView(1, row, null)
        assertFalse(pick.createAccessibilityNodeInfo().isChecked)
        adapter.setRipMode(false)
        adapter.getView(1, row, null)
        assertFalse(pick.isEnabled)
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS, pick.importantForAccessibility)
    }

    @Test fun publicRowFieldsAndNullInputsRetainRuntimeContract() {
        val row = TrackAdapter.Row()
        assertEquals("", row.title); assertNull(row.savedCodec); assertEquals(-1f, row.frac, 0f)
        assertEquals(0L, row.seconds); assertFalse(row.pick)
        row.title = null; row.savedCodec = null
        val adapter = TrackAdapter(RuntimeEnvironment.getApplication(), listOf(row), null)
        val view = adapter.getView(0, null, null)
        assertEquals("", view.findViewById<TextView>(R.id.track_name).text.toString())
        val nullList = TrackAdapter(RuntimeEnvironment.getApplication(), null, null)
        try { nullList.count; fail() } catch (expected: NullPointerException) { }
        assertEquals("0:00", TrackAdapter.formatSeconds(-10)); assertEquals("61:01", TrackAdapter.formatSeconds(3661))
        assertEquals("09", TrackAdapter.pad2(9)); assertEquals("10", TrackAdapter.pad2(10))
    }

    @Test fun recycledViewRebindsIdentityClicksHighlightAndProgress() {
        val first = TrackAdapter.Row().apply { title = "first"; seconds = 65; savedCodec = "WAV" }
        val second = TrackAdapter.Row().apply { title = "second"; frac = .4f; pick = true }
        val clicks = mutableListOf<String>()
        val listener = object : TrackAdapter.Listener {
            override fun onRow(index: Int) { clicks.add("row$index") }
            override fun onPick(index: Int) { clicks.add("pick$index") }
            override fun onEdit(index: Int, anchor: View?) { clicks.add("edit$index") }
        }
        val adapter = TrackAdapter(RuntimeEnvironment.getApplication(), listOf(first, second), listener)
        adapter.setCurrentIndex(0); adapter.setPlaying(true)
        assertSame(first, adapter.getItem(0)); assertEquals(2, adapter.count); assertEquals(1L, adapter.getItemId(1))
        val view = adapter.getView(0, null, FrameLayout(RuntimeEnvironment.getApplication()))
        val name = view.findViewById<TextView>(R.id.track_name)
        assertSame(first, name.tag); assertNotNull(view.findViewById<View>(R.id.row_content).background)
        assertEquals("1:05", view.findViewById<TextView>(R.id.track_dur).text.toString())
        assertEquals(1f, view.findViewById<BarView>(R.id.track_bar).getFraction(), 0f)
        view.findViewById<View>(R.id.row_content).performClick()
        assertSame(view, adapter.getView(1, view, null)); assertSame(second, name.tag)
        assertEquals("second", name.text.toString()); assertNull(view.findViewById<View>(R.id.row_content).background)
        assertEquals(.4f, view.findViewById<BarView>(R.id.track_bar).getFraction(), 0f)
        view.findViewById<View>(R.id.row_content).performClick(); view.findViewById<View>(R.id.track_edit).performClick()
        adapter.setEditsEnabled(false); adapter.getView(1, view, null); view.findViewById<View>(R.id.track_edit).performClick()
        assertEquals(.38f, view.findViewById<View>(R.id.track_edit).alpha, 0f)
        adapter.setRipMode(true); Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500)); adapter.getView(1, view, null)
        assertEquals(View.VISIBLE, view.findViewById<View>(R.id.track_pick).visibility); view.findViewById<View>(R.id.track_pick).performClick()
        assertEquals(listOf("row0", "row1", "edit1", "pick1"), clicks)
        assertSame(view, adapter.getView(1, view, null)); assertSame(second, name.tag)
    }
}
