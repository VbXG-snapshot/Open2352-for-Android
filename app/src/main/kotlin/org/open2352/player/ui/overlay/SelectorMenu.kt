package org.open2352.player.ui.overlay

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.open2352.player.R
import org.open2352.player.ui.Fonts
import org.open2352.player.ui.ThemeUtils

/** RIP's root-overlay selector, shared without changing its rows, placement or reveal. */
class SelectorMenu(
    private val context: Context,
    private val host: CardHost,
    private val card: View,
    private val menu: ScrollView,
    private val menuItems: LinearLayout,
    private val accent: () -> Int,
    private val actions: () -> View?,
    private val highlight: (String?) -> Unit
) {
    class Item {
        var label: String? = null
        var rate: String? = null
        var on = false
        var value = 0
        var selectable = true
    }
    private var selectedLabel: TextView? = null
    private var animator: ValueAnimator? = null
    private var generation = 0
    private var closing = false
    private var opensUp = false
    var anchor: View? = null
        private set
    var key: String? = null
        private set
    val visible get() = menu.visibility == View.VISIBLE
    private var geometry: List<Int>? = null
    private val outside = View(context).apply {
        visibility = View.GONE
        elevation = menu.elevation
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        setOnTouchListener { _, event ->
            if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN) close()
            true
        }
    }
    init {
        (menu.parent as ViewGroup).let { overlay ->
            overlay.addView(outside, overlay.indexOfChild(menu), FrameLayout.LayoutParams(-1, -1))
        }
        card.viewTreeObserver.addOnPreDrawListener {
            if (visible) {
                val current = currentGeometry()
                if (geometry == null) {
                    anchor?.let { opensUp = host.placeMenu(menu, menuItems, it, actions()) }
                    geometry = current
                } else if (geometry != current) reset()
            }
            true
        }
    }
    private fun currentGeometry(): List<Int>? {
        val target = anchor ?: return null
        val location = IntArray(2)
        target.getLocationOnScreen(location)
        val visible = Rect()
        target.getGlobalVisibleRect(visible)
        return listOf(location[0], location[1], target.width, target.height,
            visible.left, visible.top, visible.right, visible.bottom,
            card.rootView.width, card.rootView.height)
    }
    fun open(key: String, anchor: View, items: List<Item>, selected: (Item) -> Unit) {
        if (!closing && visible && key == this.key) { close(); return }
        reset()
        val fg = ThemeUtils.themeColor(context, R.attr.cFg)
        val muted = ThemeUtils.themeColor(context, R.attr.cMuted)
        for (item in items) {
            val row = LinearLayout(context)
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = android.view.Gravity.CENTER_VERTICAL
            row.minimumHeight = ThemeUtils.dp(context, 48f)
            val pad = ThemeUtils.dp(context, 16f)
            row.setPadding(pad, 0, pad, 0)
            row.setBackgroundResource(android.R.color.transparent)
            val label = TextView(context)
            label.text = item.label
            label.textSize = 16f
            if (item.on) selectedLabel = label
            label.setTextColor(if (item.on) accent() else fg)
            Fonts.bindMixed(label, 400)
            row.addView(label, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (item.rate != null) {
                val rate = TextView(context)
                rate.text = item.rate
                rate.textSize = 14f
                rate.setTextColor(muted)
                Fonts.bindMixed(rate, 400)
                row.addView(rate)
            }
            if (item.selectable) row.setOnClickListener { selected(item); close() }
            menuItems.addView(row)
        }
        this.key = key
        this.anchor = anchor
        highlight(key)
        opensUp = host.placeMenu(menu, menuItems, anchor, actions())
        geometry = null
        menu.scrollTo(0, 0)
        menu.alpha = 0f
        outside.visibility = View.VISIBLE
        menu.visibility = View.VISIBLE
        scheduleReveal()
    }

    private fun scheduleReveal() {
        val current = ++generation
        menu.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                menu.viewTreeObserver.removeOnPreDrawListener(this)
                if (current == generation && !closing) animate(true)
                return true
            }
        })
    }

    fun refreshAccent() {
        if (!visible || closing) return
        selectedLabel?.setTextColor(accent())
        highlight(key)
        // Invalidate only a pending first frame. Never restart an active reveal or rebuild rows.
        if (menu.alpha == 0f && animator == null) scheduleReveal()
    }

    fun close() {
        if (visible && !closing) {
            closing = true
            menuItems.isEnabled = false
            for (i in 0 until menuItems.childCount) menuItems.getChildAt(i).isEnabled = false
            animate(false)
        }
    }
    private fun animate(opening: Boolean) {
        animator?.let { it.removeAllListeners(); it.cancel() }
        val current = generation
        animator = ValueAnimator.ofFloat(menu.alpha, if (opening) 1f else 0f).apply {
            duration = if (opening) 200 else 150
            interpolator = if (opening) PathInterpolator(0f, 0f, 0.2f, 1f)
                else PathInterpolator(0.4f, 0f, 1f, 1f)
            addUpdateListener { animation ->
                val progress = animation.animatedValue as Float
                menu.alpha = progress
                val visible = Math.round(menu.height * progress)
                val top = if (opensUp) menu.height - visible else 0
                menu.clipBounds = Rect(0, top, menu.width, top + visible)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (current != generation) return
                    animator = null
                    if (opening) menu.clipBounds = null else reset()
                }
            })
            start()
        }
    }
    fun reset() {
        generation++
        animator?.let { it.removeAllListeners(); it.cancel() }
        animator = null
        closing = false
        outside.visibility = View.GONE
        menu.visibility = View.GONE
        menu.clipBounds = null
        menu.alpha = 1f
        menuItems.isEnabled = true
        selectedLabel = null
        menuItems.removeAllViews()
        key = null
        anchor = null
        highlight(null)
    }
}
