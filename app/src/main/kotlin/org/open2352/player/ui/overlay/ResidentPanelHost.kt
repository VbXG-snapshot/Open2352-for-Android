package org.open2352.player.ui.overlay

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.*
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.PathInterpolator
import android.widget.EditText
import android.widget.LinearLayout
import org.open2352.player.R
import org.open2352.player.ui.ThemeUtils
import kotlin.math.abs

/** One natural-height card, translated as a unit. No extra handle or nested scrolling form. */
class ResidentPanelHost(context: Context, private val expansionChanged: (Boolean) -> Unit) : LinearLayout(context) {
    val expanded get() = offset > 0f || pendingExpanded == true
    val offsetFraction get() = pendingFraction ?: if (pendingExpanded == true) 1f else if (maximumOffset > 0f) offset / maximumOffset else 0f
    private var offset = 0f
    private var downY = 0f
    private var base = 0f
    private var inputGesture = false
    private var dragging = false
    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var velocityTracker: VelocityTracker? = null
    private val viewConfiguration = ViewConfiguration.get(context)
    private var animator: ValueAnimator? = null
    private var pendingExpanded: Boolean? = null
    private var pendingFraction: Float? = null
    private val maximumOffset get() = (top + height - ((parent as? View)?.height ?: 0) + dp(8f)).coerceAtLeast(0).toFloat()
    private fun dp(value: Float) = ThemeUtils.dp(context, value)

    init {
        orientation = VERTICAL
        clipChildren = false
        clipToPadding = false
        background = ResidentSurface(context)
        // Native elevation depends on the window light source and is not CSS's three layers.
        // Draw the offset layers explicitly, including on API 21 and software screenshot canvases.
        elevation = 0f
        visibility = View.GONE
        isFocusable = true
        isClickable = true
    }
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
    }
    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        val fraction = pendingFraction
        val expand = pendingExpanded
        pendingFraction = null
        pendingExpanded = null
        setOffset(when {
            fraction != null -> maximumOffset * fraction
            expand == true -> maximumOffset
            expand == false -> 0f
            else -> offset
        })
        // Layout is not a new editing request. Re-revealing a focused field here would
        // undo the user's offset (and push a tall card below the safe bottom).
    }
    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.addAction(if (expanded) AccessibilityNodeInfo.AccessibilityAction.ACTION_COLLAPSE else AccessibilityNodeInfo.AccessibilityAction.ACTION_EXPAND)
    }
    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        if (action == AccessibilityNodeInfo.ACTION_EXPAND || action == AccessibilityNodeInfo.ACTION_COLLAPSE) {
            setExpanded(action == AccessibilityNodeInfo.ACTION_EXPAND)
            return true
        }
        return super.performAccessibilityAction(action, arguments)
    }
    private fun hitsInput(view: View, x: Float, y: Float): Boolean {
        // A field only owns selection/IME gestures once editing has actually begun.
        // Unfocused fields still receive taps, but must not swallow whole-card swipes.
        if (view is EditText) return view.isFocused
        if (view is android.widget.Spinner) return true
        if (view is ViewGroup) for (index in view.childCount - 1 downTo 0) {
            val child = view.getChildAt(index)
            val cx = x + view.scrollX - child.x
            val cy = y + view.scrollY - child.y
            if (child.visibility == View.VISIBLE && cx >= 0 && cy >= 0 && cx < child.width && cy < child.height && hitsInput(child, cx, cy)) return true
        }
        return false
    }
    private var dispatchingTouch = false
    private fun finishGesture() {
        velocityTracker?.recycle()
        velocityTracker = null
        activePointerId = MotionEvent.INVALID_POINTER_ID
        dragging = false
    }
    private fun rawY(event: MotionEvent, index: Int) = event.rawY + event.getY(index) - event.y
    private fun trackGesture(event: MotionEvent) {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            finishGesture()
            animator?.cancel()
            downY = event.rawY
            base = offset
            activePointerId = event.getPointerId(0)
            inputGesture = hitsInput(this, event.x, event.y)
            if (!inputGesture) velocityTracker = VelocityTracker.obtain()
        }
        if (event.actionMasked == MotionEvent.ACTION_POINTER_UP &&
            event.getPointerId(event.actionIndex) == activePointerId) {
            val next = if (event.actionIndex == 0) 1 else 0
            activePointerId = event.getPointerId(next)
            downY = rawY(event, next)
            base = offset
            // The replacement finger starts a fresh velocity history, without moving the card.
            velocityTracker?.clear()
        }
        velocityTracker?.let { tracker ->
            // Local coordinates move with this translated card. Track in device coordinates
            // instead; offsetLocation also transforms historical samples, and works on API 21.
            val raw = MotionEvent.obtain(event)
            raw.offsetLocation(event.rawX - event.x, event.rawY - event.y)
            tracker.addMovement(raw)
            raw.recycle()
        }
    }
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        trackGesture(event)
        dispatchingTouch = true
        return try {
            super.dispatchTouchEvent(event)
        } finally {
            dispatchingTouch = false
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) finishGesture()
        }
    }
    override fun requestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {
        // TextView may disallow interception on DOWN even before an unfocused field
        // starts editing. Keep our vertical-drag arbitration alive for that gesture.
        if (!disallowIntercept || inputGesture) super.requestDisallowInterceptTouchEvent(disallowIntercept)
    }
    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        if (!dispatchingTouch) trackGesture(event)
        val index = event.findPointerIndex(activePointerId)
        if (!inputGesture && index >= 0 && event.actionMasked == MotionEvent.ACTION_MOVE && abs(rawY(event, index) - downY) >= dp(6f)) {
            dragging = true
            parent?.requestDisallowInterceptTouchEvent(true)
            setOffset(base + downY - rawY(event, index))
            return true
        }
        return false
    }
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!dispatchingTouch) trackGesture(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> return true
            MotionEvent.ACTION_MOVE -> {
                val index = event.findPointerIndex(activePointerId)
                if (!inputGesture && index >= 0 && (dragging || abs(rawY(event, index) - downY) >= dp(6f))) {
                    dragging = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                    setOffset(base + downY - rawY(event, index))
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (dragging && !inputGesture) {
                    velocityTracker?.let { tracker ->
                        tracker.computeCurrentVelocity(1000, viewConfiguration.scaledMaximumFlingVelocity.toFloat())
                        val velocity = tracker.getYVelocity(activePointerId)
                        if (abs(velocity) >= viewConfiguration.scaledMinimumFlingVelocity) setExpanded(velocity < 0f, releaseVelocity = velocity)
                    }
                } else if (!inputGesture) performClick()
                // Slow release deliberately keeps its exact intermediate offset: no snapping.
                finishGesture()
                return true
            }
            MotionEvent.ACTION_CANCEL -> { finishGesture(); return true }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> return true
        }
        return super.onTouchEvent(event)
    }
    override fun requestChildRectangleOnScreen(child: View, rectangle: Rect, immediate: Boolean): Boolean {
        val area = Rect(rectangle)
        offsetDescendantRectToMyCoords(child, area)
        val viewport = (parent as? View)?.height ?: return false
        val bottom = area.bottom + y
        val top = area.top + y
        val correction = when {
            bottom > viewport - dp(8f) -> bottom - viewport + dp(8f)
            top < 0 -> top
            else -> return false
        }
        animator?.cancel()
        setOffset(offset + correction)
        return true
    }
    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_SCROLL) {
            val next = (offset - event.getAxisValue(MotionEvent.AXIS_VSCROLL) * dp(48f)).coerceIn(0f, maximumOffset)
            if (next != offset) { animator?.cancel(); setOffset(next); return true }
        }
        return super.onGenericMotionEvent(event)
    }
    private fun setOffset(value: Float) {
        val wasExpanded = expanded
        offset = value.coerceIn(0f, maximumOffset)
        translationY = -offset
        isSelected = expanded
        if (wasExpanded != expanded) expansionChanged(expanded)
        invalidate()
    }
    /**
     * Both endpoints remain on-screen: MD1 standard easing, not enter/exit or reveal easing.
     * https://m1.material.io/motion/duration-easing.html
     * Full travel uses the nominal 300ms mobile reference (390ms on sw600dp tablets).
     * Our distance adaptation scales this by remaining/full distance: half travel = 150ms
     * on mobile. A release toward the target can shorten it to distance/speed; a 48ms
     * floor keeps even tiny/fast settles visible. This duration policy is app-specific,
     * not an MD1-prescribed formula. Pointer travel itself remains strictly one-to-one.
     * releaseVelocity is screen Y pixels/second, matching VelocityTracker's direction.
     */
    fun setExpanded(value: Boolean, animate: Boolean = true, releaseVelocity: Float = 0f) {
        animator?.cancel()
        // A newer navigation request supersedes any deferred restored position.
        pendingExpanded = null
        pendingFraction = null
        if (height == 0 || (parent as? View)?.height == 0) { pendingExpanded = value; requestLayout(); return }
        val target = if (value) maximumOffset else 0f
        if (!animate) { setOffset(target); return }
        if (target == offset) return
        val distance = abs(target - offset)
        val fullDuration = if (resources.configuration.smallestScreenWidthDp >= 600) 390f else 300f
        val distanceDuration = fullDuration * (distance / maximumOffset)
        val towardTarget = releaseVelocity.isFinite() && (target - offset) * releaseVelocity < 0f
        val settleDuration = if (towardTarget) {
            minOf(distanceDuration, distance * 1000f / abs(releaseVelocity))
        } else distanceDuration
        animator = ValueAnimator.ofFloat(offset, target).apply {
            duration = settleDuration.toLong().coerceAtLeast(48L)
            interpolator = PathInterpolator(.4f, 0f, .2f, 1f)
            addUpdateListener { setOffset(it.animatedValue as Float) }
            start()
        }
    }
    fun restorePosition(expanded: Boolean, fraction: Float? = null) {
        animator?.cancel()
        pendingExpanded = expanded
        pendingFraction = fraction?.coerceIn(0f, 1f)
        requestLayout()
    }
    fun show(card: View) {
        // An emptied panel can still carry the outgoing card's offset/animator.
        setExpanded(false, animate = false)
        (card.parent as? ViewGroup)?.removeView(card)
        removeAllViews()
        addView(card, LayoutParams(-1, -2))
        visibility = View.VISIBLE
    }
    override fun onDetachedFromWindow() {
        animator?.cancel()
        finishGesture()
        super.onDetachedFromWindow()
    }

    /** CSS MD1 elevation-2: (dy, blur, spread, alpha) = (3,1,-2,.20),(2,2,0,.14),(1,5,0,.12).
     * Rasterized once per size on a software canvas so blur/offset do not depend on Android's
     * window light source. CSS blur diameter is converted to a half-radius Android shadow blur.
     */
    private class ResidentSurface(context: Context) : Drawable() {
        private val density = context.resources.displayMetrics.density
        private val surface = ThemeUtils.themeColor(context, R.attr.cSurface2)
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val pad = kotlin.math.ceil(8 * density).toInt()
        private var image: Bitmap? = null
        override fun onBoundsChange(bounds: Rect) {
            image?.recycle(); image = null
            if (bounds.isEmpty) return
            image = Bitmap.createBitmap(bounds.width() + pad * 2, bounds.height() + pad * 2, Bitmap.Config.ARGB_8888).also { bitmap ->
                val canvas = Canvas(bitmap)
                val rect = RectF(pad.toFloat(), pad.toFloat(), (pad + bounds.width()).toFloat(), (pad + bounds.height()).toFloat())
                for ((dy, blur, spread, alpha) in listOf(floatArrayOf(3f, 1f, -2f, .20f), floatArrayOf(2f, 2f, 0f, .14f), floatArrayOf(1f, 5f, 0f, .12f))) {
                    val layer = RectF(rect).apply { inset(-spread * density, -spread * density) }
                    paint.color = Color.BLACK
                    paint.setShadowLayer(blur * density / 2f, 0f, dy * density, Color.argb((alpha * 255).toInt(), 0, 0, 0))
                    canvas.drawRoundRect(layer, (2f + spread).coerceAtLeast(0f) * density, (2f + spread).coerceAtLeast(0f) * density, paint)
                }
                paint.clearShadowLayer()
                paint.color = surface
                canvas.drawRoundRect(rect, 2 * density, 2 * density, paint)
            }
        }
        override fun draw(canvas: Canvas) { image?.let { canvas.drawBitmap(it, bounds.left - pad.toFloat(), bounds.top - pad.toFloat(), null) } }
        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(colorFilter: ColorFilter?) {}
        @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
        override fun getOutline(outline: Outline) { outline.setRoundRect(bounds, 2 * density) }
    }
}
