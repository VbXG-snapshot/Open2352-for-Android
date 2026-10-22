package org.open2352.player.ui.layout

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import org.open2352.player.R
import kotlin.math.min
import kotlin.math.roundToInt

/** Reuses every inflated control, adapter and listener across live window resizes. */
class AdaptivePlaybackLayout @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    LinearLayout(context, attrs) {
    private lateinit var original: List<View>
    private var compactTrackHeaderTopMargin = 0
    private val playerRegion = region()
    private val playerViewport = android.widget.ScrollView(context).apply {
        isFillViewport = true
        clipChildren = true
        addView(playerRegion, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }
    /** Actual visible safe-content dp bounds, potentially shorter than the classification window. */
    var renderedPaneLayout = AdaptiveLayoutPolicy.calculate(0f, 0f, 1f)
        private set
    val trackRegion = region()
    val residentEditorHost = FrameLayout(context).apply {
        tag = "resident_editor_region"
        clipChildren = false
        clipToPadding = false
    }
    var windowLayoutController: WindowLayoutController? = null
        set(value) { field = value; requestLayout() }
    var paneLayout = AdaptiveLayoutPolicy.calculate(0f, 0f, 1f)
        private set
    /** Emitted rendered safe-content dp bounds, including IME viewport changes without mode changes.
     * [paneLayout] remains the unoccluded classification; task3 should place content using
     * [renderedPaneLayout] / [residentEditorHost], never the classification's preview coordinates.
     */
    var onPaneLayoutChanged: ((AdaptiveLayoutPolicy.Layout) -> Unit)? = null
    private var composedMode = AdaptiveLayoutPolicy.Mode.COMPACT
    private val density get() = resources.displayMetrics.density
    private fun px(dp: Float) = (dp * density).roundToInt()
    private fun region() = LinearLayout(context).apply {
        orientation = VERTICAL
        clipChildren = false
        clipToPadding = false
    }

    override fun onFinishInflate() {
        super.onFinishInflate()
        original = (0 until childCount).map(::getChildAt)
        compactTrackHeaderTopMargin = (original[6].layoutParams as MarginLayoutParams).topMargin
    }

    private var boundedCompact = false
    private var compactPlayerHeight = 0
    private fun compose(mode: AdaptiveLayoutPolicy.Mode, bounded: Boolean = false) {
        if (mode == composedMode && bounded == boundedCompact) return
        // Empty view is installed beside ListView by PlaybackScreen and must travel with it.
        val extras = if (composedMode == AdaptiveLayoutPolicy.Mode.COMPACT && !boundedCompact)
            (0 until childCount).map(::getChildAt).filter { it !in original }
        else (0 until trackRegion.childCount).map(trackRegion::getChildAt).filter { it !in original }
        for (view in original + extras) (view.parent as? ViewGroup)?.removeView(view)
        removeAllViews()
        playerRegion.removeAllViews()
        trackRegion.removeAllViews()
        if (mode == AdaptiveLayoutPolicy.Mode.COMPACT && !bounded) {
            original.forEach(::addView)
            extras.forEach(::addView)
        } else {
            original.take(6).forEach(playerRegion::addView)
            original.drop(6).forEach(trackRegion::addView)
            extras.forEach(trackRegion::addView)
            addView(playerViewport)
            addView(trackRegion)
            addView(residentEditorHost)
        }
        composedMode = mode
        boundedCompact = bounded
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = MeasureSpec.getSize(heightMeasureSpec)
        val size = windowLayoutController?.contentSizeDp() ?: (width / density to height / density)
        val layout = AdaptiveLayoutPolicy.calculate(size.first, size.second, resources.configuration.fontScale)
        paneLayout = layout
        // Classification is unoccluded. Rendering is bounded by this already-safe viewport;
        // do not subtract bars again, and do not let IME choose another mode.
        val visibleHeight = height / density
        val editor = layout.residentEditor?.let {
            val preview = min(it.height, visibleHeight * 0.4f)
            it.copy(top = visibleHeight - preview, bottom = visibleHeight)
        }
        val rendered = layout.copy(
            player = layout.player.copy(bottom = layout.residentEditor?.let {
                (visibleHeight - min(it.height, visibleHeight * 0.4f) - 16f).coerceAtLeast(0f)
            } ?: visibleHeight),
            tracks = layout.tracks?.copy(bottom = visibleHeight), residentEditor = editor)
        val changed = renderedPaneLayout != rendered
        renderedPaneLayout = rendered
        val wide = layout.mode == AdaptiveLayoutPolicy.Mode.WIDE
        val compact = layout.mode == AdaptiveLayoutPolicy.Mode.COMPACT
        val trackHeader = original[6] as LinearLayout
        val trackHeaderParams = trackHeader.layoutParams as MarginLayoutParams
        trackHeaderParams.topMargin = compactTrackHeaderTopMargin
        val fitCoverToViewport = wide || compact || (layout.tracks != null && height < px(layout.player.height))
        val playerWidth = if (layout.tracks == null) width else px(layout.player.right) - px(layout.player.left)
        val sleeve = findViewById<View>(R.id.sleeve)
        val well = original[1] as FrameLayout
        var side = ((playerWidth - px(32f)) * 2 / 3).coerceAtLeast(0)
        if (fitCoverToViewport) {
            // Measure actual font-scaled chrome, not just a width/aspect breakpoint.
            var chrome = 0
            for (view in original.take(6).filter { it !== well }) {
                measureChildWithMargins(view, exact(playerWidth), 0, exact(px(rendered.player.height)), 0)
                val margins = view.layoutParams as MarginLayoutParams
                chrome += view.measuredHeight + margins.topMargin + margins.bottomMargin
            }
            if (compact) {
                // Keep the legacy phone square when it fits. Reserve the measured TOC header
                // plus useful rows independently of player scrolling (never nest the ListView).
                val header = original[6]
                measureChildWithMargins(header, exact(playerWidth), 0, exact(height), 0)
                val margins = header.layoutParams as MarginLayoutParams
                val rows = min(px(96f), (height * .35f).toInt())
                val trackBudget = header.measuredHeight + margins.topMargin + margins.bottomMargin + rows
                compactPlayerHeight = (height - trackBudget).coerceAtLeast(0)
                side = min(side, compactPlayerHeight - chrome - px(30f)).coerceAtLeast(0)
                compose(layout.mode, chrome + px(30f) > compactPlayerHeight)
            } else {
                side = min(playerWidth - px(56f), px(rendered.player.height) - chrome - px(30f)).coerceAtLeast(0)
            }
        }
        if (!compact) compose(layout.mode)
        if (!compact) {
            // The phone TOC's spacing follows transport, not the top of an album title.
            // In both dual-pane designs these headings share a top edge. Derive the
            // inset from the actual centered children so font fitting/scaling and dpi
            // rounding cannot turn it into a device-specific offset.
            val playerHeader = original[0] as LinearLayout
            playerHeader.measure(exact(playerWidth), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            trackHeader.measure(exact(px(rendered.tracks!!.width)), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            val title = findViewById<View>(R.id.app_title)
            val heading = (0 until trackHeader.childCount).map(trackHeader::getChildAt)
                .filterIsInstance<android.widget.TextView>().first { it.id != R.id.toc_meta }
            fun centeredTop(parent: ViewGroup, child: View): Int = parent.paddingTop +
                (parent.measuredHeight - parent.paddingTop - parent.paddingBottom - child.measuredHeight) / 2
            trackHeaderParams.topMargin = centeredTop(playerHeader, title) - centeredTop(trackHeader, heading)
        }
        val sleeveParams = sleeve.layoutParams as FrameLayout.LayoutParams
        val gravity = if (wide) android.view.Gravity.CENTER else android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL
        if (sleeveParams.width != side || sleeveParams.height != side || sleeveParams.gravity != gravity) {
            sleeveParams.width = side
            sleeveParams.height = side
            sleeveParams.gravity = gravity
            sleeve.layoutParams = sleeveParams
        }
        val wellParams = well.layoutParams as LayoutParams
        val wellHeight = if (wide) 0 else LayoutParams.WRAP_CONTENT
        val wellWeight = if (wide) 1f else 0f
        if (wellParams.height != wellHeight || wellParams.weight != wellWeight) {
            wellParams.height = wellHeight
            wellParams.weight = wellWeight
            well.layoutParams = wellParams
        }
        if (compact && !boundedCompact) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        } else {
            playerViewport.measure(exact(playerWidth), exact(if (compact) compactPlayerHeight else px(rendered.player.height)))
            trackRegion.measure(exact(if (compact) width else px(rendered.tracks!!.width)), exact(if (compact) height - compactPlayerHeight else height))
            residentEditorHost.visibility = if (editor == null) View.GONE else View.VISIBLE
            editor?.let { residentEditorHost.measure(exact(px(it.width)), exact(height - px(it.top))) }
            setMeasuredDimension(width, height)
        }
        if (changed) onPaneLayoutChanged?.invoke(rendered)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        if (paneLayout.mode == AdaptiveLayoutPolicy.Mode.COMPACT) {
            if (boundedCompact) {
                playerViewport.layout(0, 0, measuredWidth, compactPlayerHeight)
                trackRegion.layout(0, compactPlayerHeight, measuredWidth, measuredHeight)
            } else super.onLayout(changed, left, top, right, bottom)
            return
        }
        val split = px(paneLayout.player.left)
        trackRegion.layout(0, 0, split, trackRegion.measuredHeight)
        playerViewport.layout(split, 0, split + playerViewport.measuredWidth, playerViewport.measuredHeight)
        renderedPaneLayout.residentEditor?.let {
            // Reference placeDock(): the actual transport bottom + 12, not a preview budget.
            val dockTop = playerViewport.top + original[5].bottom - playerViewport.scrollY + px(12f)
            // Keep the transparent hit-test host tall enough for the pulled-up card. Only the
            // natural child surface starts at dockTop; empty host space does not consume touches.
            for (index in 0 until residentEditorHost.childCount) {
                val params = residentEditorHost.getChildAt(index).layoutParams as FrameLayout.LayoutParams
                if (params.topMargin != dockTop) params.topMargin = dockTop
            }
            residentEditorHost.measure(exact(px(it.width)), exact(measuredHeight))
            residentEditorHost.layout(px(it.left), 0, px(it.right), measuredHeight)
        }
    }

    private fun exact(size: Int) = MeasureSpec.makeMeasureSpec(size.coerceAtLeast(0), MeasureSpec.EXACTLY)
}
