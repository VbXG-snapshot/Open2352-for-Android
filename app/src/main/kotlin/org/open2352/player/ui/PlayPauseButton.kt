package org.open2352.player.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.view.animation.PathInterpolator
import org.open2352.player.R

/** Circular play/pause morph; ripping expands to a labelled pill. */
open class PlayPauseButton @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val rect = RectF()
    private var playColor = resources.getColor(R.color.c_play_default)
    private var inkColor = resources.getColor(R.color.c_play_ink_default)
    private val ripColor = ThemeUtils.themeColor(context, android.R.attr.colorAccent)
    private var holdBg = resources.getColor(R.color.c_hold_bg)
    private var holdFg = resources.getColor(R.color.c_hold_fg)
    private var iconColor = 0xFF000000.toInt()
    private var morphT = 0f
    private var morphAnim: ValueAnimator? = null
    private var ripMode = false
    private var ripping = false
    private var hold = false
    private var ripLabel = "抓轨"
    private var iconAlpha = 1f
    private var labelAlpha = 0f
    private val circleW = Math.round(55 * resources.displayMetrics.density)
    private val pillW = Math.round(120 * resources.displayMetrics.density)

    init {
        textPaint.textSize = 15 * resources.displayMetrics.scaledDensity
        textPaint.isFakeBoldText = true
        textPaint.letterSpacing = 0.08f
    }

    open fun setPlayColors(play: Int, ink: Int) {
        playColor = play
        inkColor = ink
        invalidate()
    }

    open fun setIconColor(color: Int) {
        iconColor = color
        invalidate()
    }

    open fun setObjectShadow(on: Boolean) {
        if (on) {
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(v: View, outline: Outline) {
                    val w = v.width
                    val h = v.height
                    if (w > 0 && h > 0) outline.setRoundRect(0, 0, w, h, h / 2f)
                }
            }
            elevation = 5 * resources.displayMetrics.density
        } else {
            outlineProvider = ViewOutlineProvider.BACKGROUND
            elevation = 0f
        }
    }

    open fun getInkColor(): Int = inkColor
    open fun getPlayColor(): Int = playColor

    open fun setPlayingImmediately(playing: Boolean) {
        if (morphAnim != null) {
            morphAnim!!.cancel()
            morphAnim = null
        }
        morphT = if (playing) 1f else 0f
        invalidate()
    }

    open fun setPlaying(playing: Boolean) {
        val target = if (playing) 1f else 0f
        if (ripMode) {
            morphT = target
            return
        }
        morphAnim?.cancel()
        if (Math.abs(morphT - target) < 0.001f) {
            morphT = target
            invalidate()
            return
        }
        val from = morphT
        morphAnim = ValueAnimator.ofFloat(0f, 1f)
        morphAnim!!.duration = Math.max(1L, (MORPH_MS * Math.abs(target - from)).toLong())
        morphAnim!!.addUpdateListener { a ->
            morphT = from + (target - from) * (a.animatedValue as Float)
            invalidate()
        }
        morphAnim!!.start()
    }

    open fun setRipMode(on: Boolean) {
        if (ripMode == on) return
        ripMode = on
        val from = if (width > 0) layoutParams.width else circleW
        val to = if (on) pillW else circleW
        val w = ValueAnimator.ofInt(from, to)
        w.duration = PILL_MS
        w.interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
        w.addUpdateListener { a ->
            val lp = layoutParams
            lp.width = a.animatedValue as Int
            layoutParams = lp
        }
        w.start()
        animateAlpha(true, if (on) 0f else 1f, if (on) 90 else 210, if (on) 0 else 80)
        animateAlpha(false, if (on) 1f else 0f, if (on) 210 else 90, if (on) 80 else 0)
    }

    /** Restore an existing rip face (e.g. after recreation) without replaying the entry morph. */
    open fun setRipModeImmediately(on: Boolean) {
        ripMode = on
        val lp = layoutParams
        if (lp != null) { lp.width = if (on) pillW else circleW; layoutParams = lp }
        iconAlpha = if (on) 0f else 1f
        labelAlpha = if (on) 1f else 0f
        invalidate()
    }

    open fun setRipping(on: Boolean) {
        ripping = on
        ripLabel = if (on) "写入中" else "抓轨"
        isEnabled = !on
        invalidate()
    }

    open fun isRipMode(): Boolean = ripMode

    open fun setHold(on: Boolean) {
        hold = on
        invalidate()
    }

    private fun animateAlpha(icon: Boolean, to: Float, ms: Long, delay: Long) {
        val a = ValueAnimator.ofFloat(if (icon) iconAlpha else labelAlpha, to)
        a.duration = ms
        a.startDelay = delay
        a.addUpdateListener { anim ->
            if (icon) iconAlpha = anim.animatedValue as Float else labelAlpha = anim.animatedValue as Float
            invalidate()
        }
        a.start()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width
        val h = height
        rect.set(0f, 0f, w.toFloat(), h.toFloat())
        paint.color = when {
            hold -> holdBg
            ripMode -> ripColor
            else -> playColor
        }
        canvas.drawRoundRect(rect, h / 2f, h / 2f, paint)
        if (labelAlpha > 0.001f) {
            // Inflation precedes Fonts.init; resolve the cached face when it is actually drawn.
            textPaint.typeface = Fonts.cjk(700)
            textPaint.isFakeBoldText = textPaint.typeface == null || android.os.Build.VERSION.SDK_INT < 26
            textPaint.color = if (hold) holdFg else iconColor
            textPaint.alpha = Math.round(labelAlpha * 255)
            val fm = textPaint.fontMetrics
            val ty = h / 2f - (fm.ascent + fm.descent) / 2f
            canvas.drawText(ripLabel, (w - textPaint.measureText(ripLabel)) / 2f, ty, textPaint)
        }
        if (iconAlpha > 0.001f) {
            val size = h * 0.46f
            val scale = size / 48f
            canvas.save()
            canvas.translate((w - size) / 2f, (h - size) / 2f)
            canvas.scale(scale, scale)
            drawMorph(canvas, MorphData.V0, MorphData.OP0)
            drawMorph(canvas, MorphData.V1, MorphData.OP1)
            drawMorph(canvas, MorphData.V2, MorphData.OP2)
            canvas.restore()
        }
    }

    private fun drawMorph(canvas: Canvas, v: FloatArray, op: FloatArray) {
        val x = Math.min(MorphData.FRAMES.toFloat(), Math.max(0f, morphT * MorphData.FRAMES))
        val i = Math.floor(x.toDouble()).toInt()
        val f = if (i >= MorphData.FRAMES) 0f else x - i
        val j = Math.min(MorphData.FRAMES, i + 1)
        val base = (if (i >= MorphData.FRAMES) MorphData.FRAMES else i) * 8
        val next = j * 8
        path.reset()
        for (k in 0 until 4) {
            val px = v[base + k * 2] + (v[next + k * 2] - v[base + k * 2]) * f
            val py = v[base + k * 2 + 1] + (v[next + k * 2 + 1] - v[base + k * 2 + 1]) * f
            if (k == 0) path.moveTo(px, py) else path.lineTo(px, py)
        }
        path.close()
        val bi = base / 8
        val opacity = op[bi] + (op[j] - op[bi]) * f
        paint.color = iconColor
        paint.alpha = Math.round(Math.max(0f, Math.min(1f, opacity)) * iconAlpha * 255)
        canvas.drawPath(path, paint)
        paint.alpha = 255
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> animate().scaleX(0.96f).scaleY(0.96f).setDuration(200).start()
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> animate().scaleX(1f).scaleY(1f).setDuration(200).start()
        }
        return super.onTouchEvent(event)
    }

    private companion object {
        private const val MORPH_MS = 400L
        private const val PILL_MS = 500L
    }
}
