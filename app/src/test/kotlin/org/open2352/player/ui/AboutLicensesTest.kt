package org.open2352.player.ui

import android.view.View
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.open2352.player.R
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [MainActivityFixture.Engine::class, MainActivityFixture.Metadata::class, MainActivityFixture.Devices::class])
@LooperMode(LooperMode.Mode.PAUSED)
class AboutLicensesTest : MainActivityFixture() {
    private fun openSettings() {
        val scrim = activity.findViewById<View>(R.id.about_scrim)
        assertEquals(View.GONE, scrim.visibility)
        assertTrue(activity.findViewById<View>(R.id.btn_settings).performClick())
        assertEquals(View.VISIBLE, scrim.visibility)
        // Page navigation below is outside the opening animation's wall-clock guard.
        val about = MainActivity::class.java.getDeclaredField("about").apply { isAccessible = true }.get(activity)
        about.javaClass.getDeclaredField("openedAt").apply { isAccessible = true }.setLong(about, 0)
    }
    @Test fun titleTapAndLongHoldNeverOpenSettingsOrDimTitle() {
        launch(true)
        bind()
        val title = activity.findViewById<View>(R.id.app_title)
        val start = android.os.SystemClock.uptimeMillis()
        for ((action, delay) in listOf(android.view.MotionEvent.ACTION_DOWN to 50L,
            android.view.MotionEvent.ACTION_UP to 500L, android.view.MotionEvent.ACTION_DOWN to 800L,
            android.view.MotionEvent.ACTION_UP to 500L)) {
            val event = android.view.MotionEvent.obtain(start, android.os.SystemClock.uptimeMillis(), action, 4f, 4f, 0)
            try {
                title.dispatchTouchEvent(event)
            } finally {
                event.recycle()
            }
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(delay, java.util.concurrent.TimeUnit.MILLISECONDS)
            assertEquals(View.GONE, activity.findViewById<View>(R.id.about_scrim).visibility)
            assertEquals(1f, title.alpha, 0f)
        }
        assertEquals(View.GONE, activity.findViewById<View>(R.id.about_scrim).visibility)
        assertEquals(1f, title.alpha, 0f)
    }

    @Test fun audioErrorDialogUsesBundledMixedFonts() {
        launch(true)
        bind()
        val actions = MainActivity::class.java.getDeclaredField("actions").apply { isAccessible = true }
            .get(activity) as org.open2352.player.ui.playback.PlaybackActions
        actions.audioErrorSummary(2, 1)
        val dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
        try {
            for (view in listOf(dialog.findViewById<android.widget.TextView>(android.R.id.message),
                dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE))) {
                assertSame(Fonts.sans(400), view.typeface)
                val text = view.text as android.text.Spanned
                val i = text.indexOfFirst { it in '\u4e00'..'\u9fff' }
                if (i < 0) continue
                val paint = android.text.TextPaint().apply { typeface = view.typeface }
                text.getSpans(i, i + 1, android.text.style.MetricAffectingSpan::class.java)
                    .forEach { it.updateDrawState(paint) }
                assertSame(Fonts.cjk(400), paint.typeface)
            }
        } finally { dialog.dismiss() }
    }

    @Test fun sourceLinkAndMaintainerUsePublishedIdentity() {
        launch(true)
        bind()
        openSettings()
        click(R.id.about_btn_source)
        val body = activity.findViewById<android.widget.TextView>(R.id.about_detail_body)
        val url = "https://github.com/VbXG-snapshot/Open2352-for-Android"
        assertEquals(url, body.text.toString())
        val spans = (body.text as android.text.Spanned).getSpans(0, body.text.length, android.text.style.URLSpan::class.java)
        assertEquals(1, spans.size)
        assertEquals(url, spans[0].url)
        assertTrue(body.movementMethod is android.text.method.LinkMovementMethod)
        spans[0].onClick(body)
        val intent = org.robolectric.Shadows.shadowOf(activity).nextStartedActivity
        assertEquals(android.content.Intent.ACTION_VIEW, intent.action)
        assertEquals(url, intent.dataString)
        click(R.id.about_back)
        click(R.id.about_btn_maintainer)
        assertEquals("VbXG", body.text.toString())
        assertFalse(body.movementMethod is android.text.method.LinkMovementMethod)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.about_detail_legal).visibility)
    }

    @Test fun privacyAndBundledNoticesDistinguishOfflineCtdbFromMetadata() {
        launch(true); bind(); openSettings()
        click(R.id.about_btn_privacy)
        val privacy = text(R.id.about_detail_body)
        for (key in listOf("元数据", "CTDB", "自建", "不上传", "不提交", "24 小时", "50 份"))
            assertTrue(privacy, privacy.contains(key))
        click(R.id.about_back); click(R.id.about_btn_third)
        val legal = text(R.id.about_detail_legal)
        assertTrue(legal.contains("CTDB") && legal.contains("CUETools"))
        assertFalse(legal.contains("AccurateRip"))
    }

    @Test fun thirdPartyPageShowsCorrectFontLicensesAndFullTerms() {
        launch(true)
        bind()
        openSettings()
        click(R.id.about_btn_third)
        val body = text(R.id.about_detail_body)
        assertTrue(body.contains("Roboto：SIL OFL 1.1"))
        assertTrue(body.contains("Roboto Condensed：Apache-2.0"))
        assertTrue(body.contains("Source Han Sans：SIL OFL 1.1"))
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.about_detail_legal).visibility)
        val legal = text(R.id.about_detail_legal)
        assertTrue(legal.contains("Copyright 2011 The Roboto Project Authors"))
        assertTrue(legal.contains("Copyright 2011 Google Inc."))
        assertTrue(legal.contains("2014-2025 Adobe"))
        assertTrue(legal.contains("SIL OPEN FONT LICENSE Version 1.1"))
        assertTrue(legal.contains("TERMINATION"))
        assertTrue(legal.contains("END OF TERMS AND CONDITIONS"))
        click(R.id.about_back)
        click(R.id.about_btn_license)
        assertTrue(text(R.id.about_detail_body).contains("Apache"))
        assertTrue(text(R.id.about_detail_legal).contains("Apache License"))
    }
}
