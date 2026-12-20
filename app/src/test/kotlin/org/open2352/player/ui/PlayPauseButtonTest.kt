package org.open2352.player.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.open2352.player.R
import org.robolectric.*
import org.robolectric.annotation.Config
import java.time.Duration
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PlayPauseButtonTest {
    @Before fun theme() { RuntimeEnvironment.getApplication().setTheme(R.style.Theme_Open2352) }
    private fun field(obj: Any, name: String): Any? = obj.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(obj)

    private fun assertFace(button: PlayPauseButton, background: Int, foreground: Int) {
        val w = if (button.isRipMode()) 240 else 110
        button.layout(0, 0, w, 110)
        val image = Bitmap.createBitmap(w, 110, Bitmap.Config.ARGB_8888)
        button.draw(Canvas(image))
        assertEquals("Button fill", background, image.getPixel(w / 2, 10))
        val pixels = IntArray(w * 110)
        image.getPixels(pixels, 0, w, 0, 0, w, 110)
        image.recycle()
        assertTrue("Missing icon or label ink ${foreground.toUInt().toString(16)}", foreground in pixels)
    }

    @Test fun playAndPausePaintTheSuppliedInkOverTheSuppliedFill() {
        val button = PlayPauseButton(RuntimeEnvironment.getApplication())
        val fill = 0xff196744.toInt()
        val ink = 0xfff5f7fa.toInt()
        button.setPlayColors(fill, ink)
        assertFace(button, fill, ink)
        button.setPlayingImmediately(true)
        assertFace(button, fill, ink)
    }

    @Test fun ripLabelAndFillFollowColorsExceptDuringHold() {
        val app = RuntimeEnvironment.getApplication()
        Fonts.init(app)
        val button = PlayPauseButton(app)
        val fill = 0xff92ef81.toInt()
        val ink = 0xff0b0f14.toInt()
        button.setRipModeImmediately(true)
        button.setPlayColors(fill, ink)
        assertFace(button, fill, ink)
        button.setHold(true)
        assertFace(button, app.getColor(R.color.c_hold_bg), app.getColor(R.color.c_hold_fg))
        button.setRipModeImmediately(false)
        assertFace(button, fill, ink)
    }

    @Test fun xmlConstructorRestoresImmediatelyAndCancelsOldAnimator() {
        val root = LayoutInflater.from(RuntimeEnvironment.getApplication()).inflate(R.layout.activity_main, null)
        val found = find(root); assertNotNull(found); val button = requireNotNull(found)
        button.setPlaying(true); val animator = field(button, "morphAnim") as ValueAnimator
        var cancelled = 0
        animator.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationCancel(animation: Animator) { cancelled++ }
        })
        animator.setCurrentFraction(.5f); assertEquals(.5f, field(button, "morphT") as Float, .001f)
        button.setPlayingImmediately(false); assertEquals(1, cancelled)
        assertEquals(0f, field(button, "morphT") as Float, 0f); assertNull(field(button, "morphAnim"))
    }

    @Test fun partialMorphDurationTruncatesAndRipModeRecordsWithoutNewAnimation() {
        val button = PlayPauseButton(RuntimeEnvironment.getApplication())
        button.layoutParams = FrameLayout.LayoutParams(55, 55)
        button.setPlaying(true); val animator = field(button, "morphAnim") as ValueAnimator
        animator.setCurrentFraction(.333f); val from = field(button, "morphT") as Float
        button.setPlaying(false); val reverse = field(button, "morphAnim") as ValueAnimator
        assertEquals((400 * abs(from)).toLong(), reverse.duration)
        reverse.end(); assertEquals(0f, field(button, "morphT") as Float, 0f)
        button.setRipMode(true); assertTrue(button.isRipMode())
        button.setPlaying(true); assertSame(reverse, field(button, "morphAnim")); assertEquals(1f, field(button, "morphT") as Float, 0f)
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(600))
        assertEquals(Math.round(120 * button.resources.displayMetrics.density), button.layoutParams.width)
        assertEquals(0f, field(button, "iconAlpha") as Float, 0f); assertEquals(1f, field(button, "labelAlpha") as Float, 0f)
        button.setRipping(true); assertFalse(button.isEnabled); assertEquals("写入中", field(button, "ripLabel"))
        button.setRipping(false); assertTrue(button.isEnabled)
    }

    private fun find(view: View): PlayPauseButton? {
        if (view is PlayPauseButton) return view
        if (view is ViewGroup) for (index in 0 until view.childCount) {
            val button = find(view.getChildAt(index)); if (button != null) return button
        }
        return null
    }
}
