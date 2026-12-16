package org.open2352.player.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import org.open2352.player.R

/** 3dp track shared by interactive overall progress and read-only track progress. */
open class BarView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    fun interface OnSeekListener {
        fun onSeek(ratio: Float, down: Boolean, up: Boolean)
    }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val barH = 3 * resources.displayMetrics.density
    private var trackColor = ThemeUtils.themeColor(context, R.attr.cBorder)
    private var fillColor = ThemeUtils.themeColor(context, android.R.attr.colorAccent)
    private var fraction = 0f
    private var interactive = false
    private var listener: OnSeekListener? = null

    open fun setTrackColor(color: Int) {
        trackColor = color
        invalidate()
    }

    open fun setFillColor(color: Int) {
        fillColor = color
        invalidate()
    }

    open fun setFraction(f: Float) {
        fraction = Math.max(0f, Math.min(1f, f))
        invalidate()
    }
    open fun getFraction(): Float = fraction
    open fun setInteractive(on: Boolean) { interactive = on }
    open fun setOnSeekListener(l: OnSeekListener?) { listener = l }

    override fun onDraw(canvas: Canvas) {
        val l = paddingLeft
        val r = width - paddingRight
        val cy = height / 2f
        paint.color = trackColor
        canvas.drawRoundRect(l.toFloat(), cy - barH / 2, r.toFloat(), cy + barH / 2, barH / 2, barH / 2, paint)
        if (fraction > 0f) {
            paint.color = fillColor
            val fr = l + (r - l) * fraction
            canvas.drawRoundRect(l.toFloat(), cy - barH / 2, Math.max(fr, l + barH), cy + barH / 2, barH / 2, barH / 2, paint)
        }
    }
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!interactive || listener == null) return super.onTouchEvent(event)
        val l = paddingLeft
        val w = width - paddingLeft - paddingRight
        val ratio = if (w <= 0) 0f else Math.max(0f, Math.min(1f, (event.x - l) / w))
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent.requestDisallowInterceptTouchEvent(true)
                setFraction(ratio)
                listener!!.onSeek(ratio, true, false)
            }
            MotionEvent.ACTION_MOVE -> {
                setFraction(ratio)
                listener!!.onSeek(ratio, false, false)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> listener!!.onSeek(ratio, false, true)
        }
        return true
    }
}
