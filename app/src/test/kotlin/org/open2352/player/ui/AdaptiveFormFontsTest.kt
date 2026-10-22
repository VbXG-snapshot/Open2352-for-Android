package org.open2352.player.ui

import android.app.Activity
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.Spanned
import android.text.TextPaint
import android.text.style.MetricAffectingSpan
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.open2352.player.R
import org.open2352.player.ui.album.DiscAlbumSession
import org.open2352.player.ui.appearance.AccentColors
import org.open2352.player.ui.editor.AlbumEditor
import org.open2352.player.ui.playback.PlaybackScreen
import org.open2352.player.ui.ripping.RipOptions
import org.open2352.player.ui.ripping.RipSettingsCard
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class AdaptiveFormFontsTest {
    private lateinit var activity: Activity
    private lateinit var screen: PlaybackScreen
    private lateinit var editor: AlbumEditor

    @Before fun setup() {
        activity = Robolectric.buildActivity(Activity::class.java).setup().get().apply {
            setTheme(R.style.Theme_Open2352); setContentView(R.layout.activity_main)
        }
        Fonts.init(activity)
        screen = PlaybackScreen(activity, activity.findViewById(R.id.screen), false, Handler(Looper.getMainLooper())) { true }
        screen.rows.add(TrackAdapter.Row().apply { title = "Track 曲目" })
        val album = DiscAlbumSession().apply {
            onTrackList(MainActivityFixture.disc())
            updateAlbum("Album 专辑", "2001", "Jazz 爵士", "Artist 艺术家", "Comment 注释", "Composer 作曲", "2", null)
        }
        editor = AlbumEditor(activity, album, screen.rows, screen.cardHost,
            screen.editScrim, activity.findViewById(R.id.edit_card), Handler(Looper.getMainLooper()),
            { 0xff009688.toInt() }, { false }, {}, {}, {}, {}, {})
    }

    @Test fun albumAndTrackFormsUseMixedFontsIncludingChangedTitleAndAllFields() {
        editor.open(false, -1, null)
        val card = activity.findViewById<View>(R.id.edit_card)
        val fields = textViews(card).filterIsInstance<EditText>()
        assertEquals(setOf("title", "year", "genre", "comment", "artist", "composer", "disc"), fields.map { it.tag }.toSet())
        assertForm(card)
        assertTypography(activity.findViewById(R.id.edit_title), 500)
        for (field in fields) {
            field.setText("Latin 中文\uD840\uDC00あ한！")
            assertTypography(field, 400)
        }
        editor.open(true, 0, null)
        assertEquals(2, textViews(card).filterIsInstance<EditText>().size)
        assertForm(card)
        assertTypography(activity.findViewById(R.id.edit_title), 500)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.edit_cover).visibility)
    }

    @Test fun typingKeepsEditableSelectionCallerAndImeSpansWhileUpdatingCjkRuns() {
        editor.open(false, -1, null)
        val field = activity.findViewById<View>(R.id.edit_card).findViewWithTag<EditText>("title")
        field.setText("A 中 B")
        val editable = field.text
        field.setSelection(3)
        val composing = Any()
        val caller = Any()
        editable.setSpan(composing, 2, 3, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE or Spanned.SPAN_COMPOSING)
        editable.setSpan(caller, 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        editable.insert(3, "文")
        assertSame(editable, field.text)
        assertEquals(4, field.selectionStart); assertEquals(4, field.selectionEnd)
        assertEquals(2, editable.getSpanStart(composing)); assertEquals(3, editable.getSpanEnd(composing))
        assertEquals(Spanned.SPAN_EXCLUSIVE_EXCLUSIVE or Spanned.SPAN_COMPOSING, editable.getSpanFlags(composing))
        assertEquals(0, editable.getSpanStart(caller)); assertEquals(1, editable.getSpanEnd(caller))
        assertTypography(field, 400)
        editable.replace(2, 4, "Latin")
        assertTypography(field, 400)
        editable.append(" 新\uD840\uDC00！")
        assertTypography(field, 400)
    }

    @Test fun ripSettingsAndEveryDropdownUseMixedFontsAfterValueChanges() {
        val card = activity.findViewById<View>(R.id.rip_card)
        val items = activity.findViewById<LinearLayout>(R.id.rip_menu_items)
        val settings = RipSettingsCard(activity, screen.cardHost, screen.ripScrim, card,
            activity.findViewById(R.id.rip_menu), items, { AccentColors(0xff009688.toInt(), -1) }, { false }, {}, {}, {}, {})
        settings.open(null)
        assertForm(card)
        assertTypography((card as ViewGroup).getChildAt(0) as TextView, 500)
        for (id in listOf(R.id.spin_format_btn, R.id.spin_speed_btn, R.id.spin_compress_btn, R.id.spin_mode_btn)) {
            card.findViewById<View>(id).performClick()
            assertTrue(items.childCount > 0)
            assertForm(items)
            items.getChildAt(if (id == R.id.spin_mode_btn) 1 else 0).performClick()
            assertForm(card)
        }
        settings.restoreDraft(RipOptions(format = "FLAC", speed = 0, compression = 8), null)
        assertForm(card)
        card.findViewById<View>(R.id.spin_compress_btn).performClick()
        assertEquals(9, items.childCount)
        assertForm(items)
        items.getChildAt(5).performClick()
        assertForm(card)
        settings.restoreDraft(RipOptions(format = "WAV", speed = 24), null)
        assertForm(card)
    }

    @Test @Config(sdk = [21, 23, 24, 25]) fun formFontsRespectLegacyAndNougatFallback() {
        editor.open(false, -1, null)
        val field = activity.findViewById<View>(R.id.edit_card).findViewWithTag<EditText>("title")
        field.setText("Latin 中文")
        val editable = field.text
        field.setSelection(2)
        editable.append(" 新")
        assertSame(editable, field.text); assertEquals(2, field.selectionStart)
        if (android.os.Build.VERSION.SDK_INT < 24) {
            assertTrue(editable.getSpans(0, editable.length, MetricAffectingSpan::class.java).isEmpty())
            assertNull(Fonts.sans(400))
        } else assertTypography(field, 400)
    }

    @Test @Config(sdk = [24, 25, 26, 27, 28, 36]) fun playbackAuxiliaryTextUsesBundledFonts() {
        screen.progress(0.5f, 12, 24)
        for (id in listOf(R.id.elapsed, R.id.duration, R.id.toc_meta)) {
            assertTypography(activity.findViewById(id), 400)
        }
        val heading = textViews(activity.findViewById(R.id.screen)).single {
            it.text.toString() == activity.getString(R.string.toc_title)
        }
        assertTypography(heading, 500)
        val empty = PlaybackScreen::class.java.getDeclaredField("tocEmpty").apply { isAccessible = true }
            .get(screen) as TextView
        empty.text = "无光盘 No disc"
        assertTypography(empty, 400)
    }

    @Test @Config(sdk = [24, 26, 28]) fun blockedStatusRestylesChineseAndRestoresArtist() {
        screen.paintNowPlaying(0, { true }, { "Artist 艺术家" })
        screen.blockedStatus("Drive 忙碌")
        assertTypography(activity.findViewById(R.id.now_by), 500)
        screen.blockedStatus(null)
        assertEquals("Artist 艺术家", activity.findViewById<TextView>(R.id.now_by).text.toString())
        assertTypography(activity.findViewById(R.id.now_by), 500)
    }

    @Test fun aboutPagesBindAllTextAndPreserveSourceLinks() {
        val card = activity.findViewById<View>(R.id.about_card)
        val about = org.open2352.player.ui.about.AboutCard(activity, screen.cardHost,
            activity.findViewById(R.id.about_scrim), card, Handler(Looper.getMainLooper()), { false },
            { screen.appearance.wordmark() })
        about.bindSettings(activity.findViewById(R.id.btn_settings)) {}
        assertEquals(1.15f, card.findViewById<TextView>(R.id.about_detail_body).lineSpacingMultiplier, 0.001f)
        assertEquals(1.1f, card.findViewById<TextView>(R.id.about_detail_legal).lineSpacingMultiplier, 0.001f)
        assertTrue(card.findViewById<TextView>(R.id.about_detail_legal).isTextSelectable)
        fun check() {
            for (view in textViews(card).filter { it.id != R.id.about_name }) {
                assertTypography(view, if (view.id == R.id.about_detail_title) 500 else 400)
            }
        }
        check()
        for (id in listOf(R.id.about_btn_license, R.id.about_btn_source, R.id.about_btn_privacy,
            R.id.about_btn_third, R.id.about_btn_maintainer)) {
            card.findViewById<View>(id).performClick()
            check()
            if (id == R.id.about_btn_source) {
                val text = card.findViewById<TextView>(R.id.about_detail_body).text as Spanned
                assertEquals(1, text.getSpans(0, text.length, android.text.style.URLSpan::class.java).size)
            }
        }
    }

    @Test @Config(sdk = [21, 23, 24, 25, 26, 28])
    fun ripCanvasUsesSourceHanAfterInflationBeforeFontInitialization() {
        // setup inflates activity_main before Fonts.init, just like MainActivity.
        val button = activity.findViewById<PlayPauseButton>(R.id.btn_play)
        button.layout(0, 0, 160, 60)
        button.setRipModeImmediately(true)
        for (ripping in listOf(false, true)) {
            button.setRipping(ripping)
            val bitmap = android.graphics.Bitmap.createBitmap(160, 60, android.graphics.Bitmap.Config.ARGB_8888)
            button.draw(android.graphics.Canvas(bitmap))
            val paint = PlayPauseButton::class.java.getDeclaredField("textPaint").apply { isAccessible = true }
                .get(button) as android.graphics.Paint
            assertSame(Fonts.cjk(700), paint.typeface)
            // Pre-O Robolectric Paint does not model the native fake-bold property.
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                assertFalse("variable weight must not be synthetically bolded", paint.isFakeBoldText)
            }
            bitmap.recycle()
        }
    }

    @Test @Config(sdk = [24, 26, 28]) fun metadataDialogBindsTitleMessageAndActions() {
        val session = DiscAlbumSession()
        session.pendingReport = org.open2352.player.meta.MetadataReport("disc", false).apply {
            failures.add(org.open2352.player.meta.MetadataFailure("HTTP", "专辑",
                org.open2352.player.meta.FailureKind.OTHER, "失败 Test"))
        }
        val feedback = org.open2352.player.ui.album.MetadataFeedback(activity, session, {}, {})
        feedback.resume()
        val dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
        try {
            val views = textViews(dialog.window!!.decorView).filter { it.text.isNotEmpty() }
            assertTrue(views.size >= 5)
            for (view in views) assertTypography(view, if (view.text.toString() == "元数据获取结果") 500 else 400)
        } finally { feedback.destroy() }
    }

    private fun assertForm(root: View) {
        for (view in textViews(root)) {
            val weight = if (view.id == R.id.edit_title || view.text.toString() == activity.getString(R.string.rip_dialog_title)) 500 else 400
            assertTypography(view, weight)
        }
    }

    private fun assertTypography(view: TextView, weight: Int) {
        assertSame("Roboto $weight for ${view.text}", Fonts.sans(weight), view.typeface)
        assertFalse(view.includeFontPadding)
        val text = view.text
        for (i in text.indices) {
            if (Character.isSurrogate(text[i])) continue
            val cjk = text[i] in '\u3000'..'\u303f' || text[i] in '\u4e00'..'\u9fff' || text[i] == 'あ' || text[i] == '한' || text[i] in '\uff01'..'\uff60'
            val paint = TextPaint().apply { typeface = view.typeface }
            if (text is Spanned) for (span in text.getSpans(i, i + 1, MetricAffectingSpan::class.java)) span.updateMeasureState(paint)
            assertSame("font at $i in $text", if (cjk) Fonts.cjk(weight) else Fonts.sans(weight), paint.typeface)
        }
        if (text.toString().contains("\uD840\uDC00")) {
            val i = text.toString().indexOf("\uD840\uDC00")
            val spans = (text as Spanned).getSpans(i, i + 2, MetricAffectingSpan::class.java)
            assertTrue("supplementary Han needs Source Han", spans.isNotEmpty())
            val paint = TextPaint(); spans.last().updateDrawState(paint)
            assertSame(Fonts.cjk(weight), paint.typeface)
        }
    }

    private fun textViews(view: View): List<TextView> = if (view is TextView) listOf(view)
        else if (view is ViewGroup) (0 until view.childCount).flatMap { textViews(view.getChildAt(it)) } else emptyList()
}
