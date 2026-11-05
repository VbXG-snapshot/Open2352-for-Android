package org.open2352.player.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import android.widget.ImageView
import android.widget.TextView

/**
 * Optical end alignment: icons differ in how much transparent margin their glyph leaves
 * inside the viewport (read ≈ 0.6dp, eject ≈ 4dp). Shift the view by that margin so the
 * visible ink, not the box, ends on the layout edge.
 */
object InkAlign {
    /** Install once: realigns after every size change; call [alignEnd] after changing the drawable. */
    fun install(view: ImageView) {
        view.addOnLayoutChangeListener { v, l, t, r, b, ol, ot, or, ob ->
            if (r - l != or - ol || b - t != ob - ot) alignEnd(v as ImageView)
        }
        alignEnd(view)
    }

    fun alignEnd(view: ImageView) {
        val sign = if (view.layoutDirection == View.LAYOUT_DIRECTION_RTL) -1f else 1f
        view.translationX = endMargin(view) * sign
        applyTop(view) // a new drawable has a different ink top
    }

    // ---- Optical top line: pin a view's visible ink top to a y in its own layout box. ----

    /** view -> desired ink top, px from the view's layout top (translation excluded). */
    private val pins = java.util.WeakHashMap<View, Float>()
    /** Views pinned by their ink bottom instead of their ink top. */
    private val bottomPinned = java.util.WeakHashMap<View, Boolean>()

    /** Like [pinTop], but the visible ink bottom lands on [line]. */
    fun pinBottom(view: TextView, line: Float) {
        bottomPinned[view] = true
        pinTop(view, line)
    }
    /** view -> translationY before the first pin, restored by [unpinTop]. */
    private val restTranslation = java.util.WeakHashMap<View, Float>()
    private val watched = java.util.WeakHashMap<TextView, Boolean>()

    /**
     * Shift [view] vertically (translation only, no relayout) so its visible ink top lands
     * [line] px below its layout top. Re-applied automatically when a TextView's text changes
     * or an ImageView's drawable is swapped through [alignEnd].
     */
    fun pinTop(view: View, line: Float) {
        if (!restTranslation.containsKey(view)) restTranslation[view] = view.translationY
        pins[view] = line
        if (view is TextView && watched[view] != true) {
            watched[view] = true
            view.addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) { applyTop(view) }
            })
            // setText(CharSequence) on a non-editable TextView does not reach afterTextChanged
            // with the final spans in every path; also re-check on each layout.
            view.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ -> applyTop(v) }
        }
        applyTop(view)
    }

    fun unpinTop(view: View) {
        bottomPinned.remove(view)
        if (pins.remove(view) == null) return
        restTranslation.remove(view)?.let { view.translationY = it }
    }

    private fun applyTop(view: View) {
        val line = pins[view] ?: return
        val ink = when {
            view is TextView && bottomPinned[view] == true -> textInk(view).second
            view is TextView -> textInkTop(view)
            view is ImageView -> topMargin(view)
            else -> 0f
        }
        val ty = line - ink
        if (view.translationY != ty) view.translationY = ty
    }

    /** Ink extent of the shown text relative to the baseline (top < 0, bottom >= 0), px. */
    fun inkExtent(view: TextView, size: Float = view.textSize, sample: CharSequence? = null): Pair<Float, Float> {
        val text: CharSequence = sample ?: view.text?.takeIf { it.isNotEmpty() } ?: "lH"
        val spanned = text as? android.text.Spanned
        val bounds = android.graphics.Rect()
        var top = Int.MAX_VALUE
        var bottom = Int.MIN_VALUE
        var i = 0
        while (i < text.length) {
            val next = spanned?.nextSpanTransition(i, text.length,
                android.text.style.MetricAffectingSpan::class.java) ?: text.length
            val paint = android.text.TextPaint(view.paint)
            paint.textSize = size
            spanned?.getSpans(i, next, android.text.style.MetricAffectingSpan::class.java)
                ?.forEach { it.updateMeasureState(paint) }
            val run = text.subSequence(i, next).toString()
            paint.getTextBounds(run, 0, run.length, bounds)
            if (bounds.height() > 0) { top = minOf(top, bounds.top); bottom = maxOf(bottom, bounds.bottom) }
            i = next
        }
        if (top == Int.MAX_VALUE) {
            val paint = android.text.TextPaint(view.paint); paint.textSize = size
            paint.getTextBounds("lH", 0, 2, bounds); top = bounds.top; bottom = bounds.bottom
        }
        return top.toFloat() to bottom.toFloat()
    }

    /**
     * "Body" ink of [text] at [size], relative to the baseline: top is the highest glyph (at
     * least cap height, so x-height-only text is not blown up); bottom ignores descenders
     * (g / p / y hang into the gap below like in any typeset line) but keeps the small drop of
     * CJK ideographs. Chinese and Latin titles with equal body ink look the same size.
     */
    fun bodyInk(view: TextView, size: Float, text: CharSequence): Pair<Float, Float> {
        val paint = android.text.TextPaint(view.paint)
        paint.textSize = size
        val bounds = android.graphics.Rect()
        paint.getTextBounds("H", 0, 1, bounds)
        var top = bounds.top.toFloat()
        var bottom = 0f
        // CJK ideographs drop ~0.12em below the baseline; descenders (g p y) drop ~0.2em.
        val limit = size * 0.16f
        val s = text.toString()
        var i = 0
        while (i < s.length) {
            val n = Character.charCount(s.codePointAt(i))
            if (!Character.isWhitespace(s.codePointAt(i))) {
                paint.getTextBounds(s, i, i + n, bounds)
                if (bounds.height() > 0) {
                    top = minOf(top, bounds.top.toFloat())
                    if (bounds.bottom <= limit) bottom = maxOf(bottom, bounds.bottom.toFloat())
                }
            }
            i += n
        }
        return top to bottom
    }

    /** Ink top / bottom of the shown text in the view's own coordinates (no translation). */
    fun textInk(view: TextView): Pair<Float, Float> {
        val (top, bottom) = inkExtent(view)
        val baseline = if (view.layout != null) view.baseline.toFloat()
            else view.extendedPaddingTop - view.paint.fontMetrics.ascent
        return baseline + top to baseline + bottom
    }

    /** Topmost ink of the text actually shown (per span run, so CJK / bold faces count). */
    fun textInkTop(view: TextView): Float = textInk(view).first

    /** Transparent px above the drawable's topmost ink, at the view's measured content size. */
    fun topMargin(view: ImageView): Float {
        val drawable = view.drawable?.constantState?.newDrawable(view.resources)?.mutate() ?: return 0f
        val w = (if (view.width > 0) view.width else view.measuredWidth) - view.paddingLeft - view.paddingRight
        val h = (if (view.height > 0) view.height else view.measuredHeight) - view.paddingTop - view.paddingBottom
        if (w <= 0 || h <= 0) return 0f
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        drawable.setBounds(0, 0, w, h)
        drawable.draw(Canvas(bitmap))
        try {
            for (y in 0 until h) for (x in 0 until w)
                if (Color.alpha(bitmap.getPixel(x, y)) > 40) return (view.paddingTop + y).toFloat()
            return 0f
        } finally {
            bitmap.recycle()
        }
    }

    /** Transparent px between the drawable's rightmost ink and the view's content right edge. */
    fun endMargin(view: ImageView): Float {
        val drawable = view.drawable?.constantState?.newDrawable(view.resources)?.mutate() ?: return 0f
        val w = view.width - view.paddingLeft - view.paddingRight
        val h = view.height - view.paddingTop - view.paddingBottom
        if (w <= 0 || h <= 0) return 0f
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        drawable.setBounds(0, 0, w, h)
        drawable.draw(Canvas(bitmap))
        try {
            for (x in w - 1 downTo 0) for (y in 0 until h)
                if (Color.alpha(bitmap.getPixel(x, y)) > 40) return (w - 1 - x).toFloat()
            return 0f
        } finally {
            bitmap.recycle()
        }
    }
}
