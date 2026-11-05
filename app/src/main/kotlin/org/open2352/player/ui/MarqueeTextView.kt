package org.open2352.player.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Shader
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import android.widget.TextView
import org.open2352.player.R

/** Single-line overflow scrolling with 72dp continuous-loop spacing. */
open class MarqueeTextView : TextView {
    // TextView invokes overrides before these initializers run: retain JVM defaults.
    private var mSpeed = 0f
    private var mHalo = false
    private var mRunning = false
    private var mPlaybackAllowsScroll = false
    private var mPhase = PHASE_HOLD_START
    private var mPhaseUntil = 0L
    private var mLastTick = 0L
    private var mOffset = 0f
    private var mMaxOffset = 0f
    private var mLoopDistance = 0f
    private var mFadePaint: Paint? = null
    private var mFadeLen = 0f
    private val mTicker: Runnable? = object : Runnable {
        override fun run() {
            if (!mRunning) return
            step()
            if (mRunning) postOnAnimation(this)
        }
    }

    constructor(context: Context) : super(context) {
        init()
    }

    constructor(context: Context, attrs: AttributeSet?) : super(context, attrs) {
        init()
    }

    constructor(context: Context, attrs: AttributeSet?, style: Int) : super(context, attrs, style) {
        init()
    }

    private fun init() {
        mSpeed = SPEED_DP_S * resources.displayMetrics.density
        mFadeLen = 24 * resources.displayMetrics.density
        setSingleLine(true)
        ellipsize = null
        setHorizontallyScrolling(true)
    }

    private fun usesContinuousLoop(): Boolean =
        id == R.id.now_title || id == R.id.now_by || id == R.id.app_title || id == R.id.track_name

    private fun holdDuration(): Long = if (usesContinuousLoop()) 3000L else HOLD_MS

    open fun setPlaybackAllowsScroll(allowed: Boolean) {
        if (mPlaybackAllowsScroll == allowed) return
        mPlaybackAllowsScroll = allowed
        resetScroll()
        invalidate()
    }

    open fun setHaloEnabled(enabled: Boolean) {
        if (mHalo != enabled) {
            mHalo = enabled
            if (!enabled) paint.clearShadowLayer()
            invalidate()
        }
    }

    open fun isHaloEnabled(): Boolean = mHalo

    private fun drawNextCopy(canvas: Canvas, bleed: Int) {
        val layout = layout
        if (!usesContinuousLoop() || mMaxOffset <= 0f || layout == null) return
        val save = canvas.save()
        canvas.clipRect(scrollX - bleed, -bleed, scrollX + width, height + bleed)
        canvas.translate(mLoopDistance + compoundPaddingLeft, extendedPaddingTop.toFloat())
        if (mHalo) {
            val density = resources.displayMetrics.density
            for (i in HALO_RADIUS_DP.indices) {
                paint.setShadowLayer(
                    Math.max(1f, HALO_RADIUS_DP[i] * density),
                    0f, HALO_DY_DP[i] * density, withAlpha(HALO_ALPHA[i])
                )
                layout.draw(canvas)
            }
            paint.clearShadowLayer()
        }
        layout.draw(canvas)
        canvas.restoreToCount(save)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        measureOverflow()
        updateTicker()
    }

    override fun onDraw(canvas: Canvas) {
        if (id == R.id.track_name) {
            val save = canvas.save()
            canvas.clipRect(scrollX, 0, scrollX + width, height)
            super.onDraw(canvas)
            drawNextCopy(canvas, 0)
            canvas.restoreToCount(save)
            return
        }
        val bleed = if (mHalo) Math.round(HALO_RADIUS_DP[0] * resources.displayMetrics.density) else 0
        val composite = canvas.saveLayer(
            (scrollX - bleed).toFloat(), -bleed.toFloat(),
            (scrollX + width).toFloat(), (height + bleed).toFloat(), null
        )
        if (mHalo) {
            val layout = layout
            if (layout != null) {
                val density = resources.displayMetrics.density
                val save = canvas.save()
                canvas.clipRect(scrollX - bleed, -bleed, scrollX + width, height + bleed)
                canvas.translate(compoundPaddingLeft.toFloat(), extendedPaddingTop.toFloat())
                for (i in HALO_RADIUS_DP.indices) {
                    paint.setShadowLayer(
                        Math.max(1f, HALO_RADIUS_DP[i] * density),
                        0f, HALO_DY_DP[i] * density, withAlpha(HALO_ALPHA[i])
                    )
                    layout.draw(canvas)
                }
                paint.clearShadowLayer()
                canvas.restoreToCount(save)
            }
        }
        val save = canvas.save()
        canvas.clipRect(scrollX, 0, scrollX + width, height)
        super.onDraw(canvas)
        canvas.restoreToCount(save)
        drawNextCopy(canvas, bleed)
        drawEdgeFades(canvas)
        canvas.restoreToCount(composite)
    }

    private fun drawEdgeFades(canvas: Canvas) {
        if (mMaxOffset <= 0f) return
        if (mFadePaint == null) mFadePaint = Paint(Paint.ANTI_ALIAS_FLAG)
        val left = scrollX
        val right = left + width
        val fadeLen = Math.min(mFadeLen, width / 2f)
        if (fadeLen <= 0f) return
        val bleed = if (mHalo) Math.round(HALO_RADIUS_DP[0] * resources.displayMetrics.density) else 0
        val fadePaint = mFadePaint!!
        fadePaint.alpha = 255
        fadePaint.xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
        if (left > 0) {
            var strength = Math.min(1f, mOffset / (mSpeed * 0.24f))
            val layout = layout
            if (usesContinuousLoop() && layout != null) {
                val previousRight = compoundPaddingLeft + layout.getLineRight(0)
                val shadowTail = if (mHalo) bleed.toFloat() else 0f
                if (mOffset >= previousRight + shadowTail + bleed) strength = 0f
            }
            val edgeAlpha = Math.round(255f * (1f - strength))
            fadePaint.shader = LinearGradient(
                left.toFloat(), 0f, left + fadeLen, 0f,
                Color.argb(edgeAlpha, 0, 0, 0), Color.BLACK, Shader.TileMode.CLAMP
            )
            canvas.drawRect(
                (left - bleed).toFloat(), -bleed.toFloat(),
                right.toFloat(), (height + bleed).toFloat(), fadePaint
            )
        }
        fadePaint.shader = LinearGradient(
            right - fadeLen, 0f, right.toFloat(), 0f,
            Color.BLACK, Color.TRANSPARENT, Shader.TileMode.CLAMP
        )
        canvas.drawRect(
            (left - bleed).toFloat(), -bleed.toFloat(),
            right.toFloat(), (height + bleed).toFloat(), fadePaint
        )
        fadePaint.xfermode = null
    }

    /**
     * The marquee owns horizontal scroll. TextView's pre-draw bringTextIntoView() calls
     * scrollTo(0, 0) whenever it rebuilds its layout (any re-measure at another width, e.g.
     * once per elapsed-time tick in landscape), which snapped a scrolling title back to the
     * start for one frame. Keep the marquee's own offset instead.
     */
    override fun scrollTo(x: Int, y: Int) {
        val owned = if (mMaxOffset > 0f) Math.round(mOffset) else x
        super.scrollTo(owned, y)
    }

    override fun onTextChanged(text: CharSequence?, start: Int, before: Int, after: Int) {
        super.onTextChanged(text, start, before, after)
        resetScroll()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        resetScroll()
    }

    private fun resetScroll() {
        mOffset = 0f
        scrollTo(0, 0)
        measureOverflow()
        mPhase = PHASE_HOLD_START
        mPhaseUntil = SystemClock.uptimeMillis() + holdDuration()
        updateTicker()
    }

    private fun measureOverflow() {
        val layout = layout
        val textWidth = if (layout != null && layout.lineCount > 0) {
            layout.getLineWidth(0)
        } else {
            paint.measureText(text.toString())
        }
        val visible = width - compoundPaddingLeft - compoundPaddingRight
        mMaxOffset = if (visible > 0) Math.max(0f, textWidth - visible) else 0f
        mLoopDistance = Math.ceil((textWidth + 72f * resources.displayMetrics.density).toDouble()).toFloat()
    }

    private fun updateTicker() {
        val want = (!usesContinuousLoop() || mPlaybackAllowsScroll) &&
            mMaxOffset > 0f && isShown && windowVisibility == VISIBLE
        if (want && !mRunning) {
            mRunning = true
            mLastTick = SystemClock.uptimeMillis()
            postOnAnimation(mTicker)
        } else if (!want && mRunning) {
            stopTicker()
            if (mMaxOffset <= 0f && mOffset != 0f) {
                mOffset = 0f
                scrollTo(0, 0)
            }
        }
    }

    private fun step() {
        val now = SystemClock.uptimeMillis()
        when (mPhase) {
            PHASE_HOLD_START, PHASE_HOLD_END -> if (now >= mPhaseUntil) {
                if (mPhase == PHASE_HOLD_START) {
                    mPhase = PHASE_SCROLL
                } else {
                    mOffset = 0f
                    scrollTo(0, 0)
                    mPhase = PHASE_HOLD_START
                    mPhaseUntil = now + HOLD_MS
                }
            }
            PHASE_SCROLL -> {
                mOffset += mSpeed * ((now - mLastTick) / 1000f)
                if (usesContinuousLoop() && mOffset >= mLoopDistance) {
                    mOffset = 0f
                    mPhase = PHASE_HOLD_START
                    mPhaseUntil = now + holdDuration()
                } else if (!usesContinuousLoop() && mOffset >= mMaxOffset) {
                    mOffset = mMaxOffset
                    mPhase = PHASE_HOLD_END
                    mPhaseUntil = now + HOLD_MS
                }
                scrollTo(Math.round(mOffset), 0)
            }
        }
        mLastTick = now
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        resetScroll()
    }

    override fun onDetachedFromWindow() {
        stopTicker()
        super.onDetachedFromWindow()
    }

    public override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) mLastTick = SystemClock.uptimeMillis()
        updateTicker()
    }

    override fun onVisibilityChanged(view: View, visibility: Int) {
        super.onVisibilityChanged(view, visibility)
        if (visibility == VISIBLE) mLastTick = SystemClock.uptimeMillis()
        updateTicker()
    }

    private fun stopTicker() {
        if (mRunning) {
            mRunning = false
            removeCallbacks(mTicker)
        }
    }

    private companion object {
        private const val HOLD_MS = 2000L
        private const val SPEED_DP_S = 40f
        val HALO_COLOR = Color.rgb(0x05, 0x0E, 0x1A)
        val HALO_RADIUS_DP = floatArrayOf(26f, 13f, 6.5f)
        val HALO_DY_DP = floatArrayOf(0f, 0f, 2f)
        val HALO_ALPHA = intArrayOf(0x0F, 0x12, 0x14)
        private const val PHASE_HOLD_START = 0
        private const val PHASE_SCROLL = 1
        private const val PHASE_HOLD_END = 2
        fun withAlpha(alpha: Int): Int =
            Color.argb(alpha, Color.red(HALO_COLOR), Color.green(HALO_COLOR), Color.blue(HALO_COLOR))
    }
}
