package org.open2352.player.ui.layout

import android.content.Context
import android.hardware.display.DisplayManager
import android.util.AttributeSet
import android.view.Surface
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
    /** Top system inset (status bar / cutout) in px, already applied as padding above this view. */
    var topSystemInset: () -> Int = {
        @Suppress("DEPRECATION")
        if (android.os.Build.VERSION.SDK_INT >= 23) rootWindowInsets?.systemWindowInsetTop ?: 0 else 0
    }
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

    /** LANDSCAPE only: album title row + cover, on the device's physical top side. */
    private val coverRegion = region()
    private var wellPaddingTop = 0
    private var wellPaddingBottom = 0

    override fun onFinishInflate() {
        super.onFinishInflate()
        original = (0 until childCount).map(::getChildAt)
        compactTrackHeaderTopMargin = (original[6].layoutParams as MarginLayoutParams).topMargin
        wellPaddingTop = original[1].paddingTop
        wellPaddingBottom = original[1].paddingBottom
    }

    /**
     * Physical top of a bar phone (front camera / cutout side) in landscape: rotated left
     * (ROTATION_90) puts it on the left, rotated right (ROTATION_270) on the right.
     */
    private fun coverSide(): AdaptiveLayoutPolicy.CoverSide {
        lastRotation = display?.rotation ?: Surface.ROTATION_0
        return if (lastRotation == Surface.ROTATION_270) AdaptiveLayoutPolicy.CoverSide.RIGHT
        else AdaptiveLayoutPolicy.CoverSide.LEFT
    }

    // A direct 90 <-> 270 flip keeps the same size and configuration, so the Activity is not
    // recreated and no configuration callback arrives. Re-layout when the rotation changes.
    private var lastRotation = Surface.ROTATION_0
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            val current = display ?: return
            if (current.displayId == displayId && current.rotation != lastRotation) requestLayout()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        (context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)
            ?.registerDisplayListener(displayListener, handler)
    }

    override fun onDetachedFromWindow() {
        (context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)
            ?.unregisterDisplayListener(displayListener)
        super.onDetachedFromWindow()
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
        coverRegion.removeAllViews()
        if (mode == AdaptiveLayoutPolicy.Mode.COMPACT && !bounded) {
            original.forEach(::addView)
            extras.forEach(::addView)
        } else if (mode == AdaptiveLayoutPolicy.Mode.LANDSCAPE) {
            // Title row + cover well in one half; now playing, seek, transport, TOC in the other.
            original.take(2).forEach(coverRegion::addView)
            original.drop(2).forEach(trackRegion::addView)
            extras.forEach(trackRegion::addView)
            addView(coverRegion)
            addView(trackRegion)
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
        val layout = AdaptiveLayoutPolicy.calculate(size.first, size.second,
            resources.configuration.fontScale, coverSide())
        paneLayout = layout
        if (layout.mode == AdaptiveLayoutPolicy.Mode.LANDSCAPE) {
            measureLandscape(layout, width, height)
            return
        }
        restorePortableGeometry()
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

    private fun measureLandscape(layout: AdaptiveLayoutPolicy.Layout, width: Int, height: Int) {
        compose(AdaptiveLayoutPolicy.Mode.LANDSCAPE)
        val header = original[0] as LinearLayout
        val nowRow = original[2] as LinearLayout
        val well = original[1] as FrameLayout
        val sleeve = findViewById<View>(R.id.sleeve)
        val inset = px(28f)
        (original[6].layoutParams as MarginLayoutParams).topMargin = compactTrackHeaderTopMargin
        tightenLandscape()

        // 1. Shared top line: the play button (tallest on the other half) sits on the body's top
        //    edge, and the album-title row's visible ink top is moved onto the same line.
        val unspecified = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        fitNowPlaying()
        header.measure(exact(px(layout.cover!!.width)), unspecified)
        nowRow.measure(exact(px(layout.player.width)), unspecified)
        val title = findViewById<android.widget.TextView>(R.id.app_title)
        // Offsets from measured sizes only (no probe layout(), which would leave stale child
        // frames behind). header: gravity=center_vertical. nowRow: gravity=bottom.
        val titleTop = header.paddingTop + (header.measuredHeight - header.paddingTop -
            header.paddingBottom - title.measuredHeight) / 2f
        val titleGlyph = titleTop + title.translationY + glyphOffset(title)
        // Visible top of the title row: title glyphs or the (centred) settings / tray icons.
        var rowInkTop = titleGlyph
        for (id in intArrayOf(R.id.btn_settings, R.id.btn_tray)) {
            val button = findViewById<ViewGroup>(id)
            val icon = button.getChildAt(0)
            val buttonTop = header.paddingTop + (header.measuredHeight - header.paddingTop -
                header.paddingBottom - button.measuredHeight) / 2f
            val iconTop = buttonTop + (button.measuredHeight - icon.measuredHeight) / 2f
            val ink = (icon as? android.widget.ImageView)?.let { org.open2352.player.ui.InkAlign.topMargin(it) } ?: 0f
            rowInkTop = minOf(rowInkTop, iconTop + ink)
        }
        // Top of the play button (the tallest thing on the other half; nowRow gravity=bottom).
        val playGroup = findViewById<View>(R.id.btn_play).parent as View
        val playTop = nowRow.measuredHeight - nowRow.paddingBottom - playGroup.measuredHeight.toFloat()
        // Align the two tops on the body's top edge. The title row may rise above it (its
        // empty touch-target air goes under the status bar), which lifts the cover too.
        // The play button stays flush with the top edge; the title row moves (up or down) to it.
        // The top line sits at least LANDSCAPE_TOP_LINE_DP below the screen top. Tall punch-hole
        // status bars already give that; a standard 24dp bar (16:9 / 18:9 phones) would leave the
        // glyphs touching it, so drop both halves by the shortfall.
        val clearance = (px(LANDSCAPE_TOP_LINE_DP) - topSystemInset()).coerceAtLeast(0)
        val coverPad = (playTop - rowInkTop).roundToInt() + clearance
        val otherPad = clearance
        // Offset goes on the header's margin (padding cannot be negative).
        val headerParams = header.layoutParams as MarginLayoutParams
        if (headerParams.topMargin != coverPad) { headerParams.topMargin = coverPad; header.layoutParams = headerParams }

        // 2. Square cover: a fixed small gap under the title row (the row's own 12dp bottom
        //    padding, no extra), a real gap below it, and never wider than leaves the other
        //    half its readable minimum. Never hidden.
        val headerHeight = coverPad + header.measuredHeight
        val bottomGap = px(LANDSCAPE_COVER_BOTTOM_DP)
        val maxByWidth = width - px(LANDSCAPE_MIN_OTHER_DP) - 2 * inset
        val side = min(height - headerHeight - bottomGap, maxByWidth).coerceAtLeast(0)

        // 3. Cover half = cover + side insets, so title / settings / tray span exactly the
        //    cover width. The other half takes the rest.
        val coverWidth = side + 2 * inset
        val otherWidth = width - coverWidth
        val coverOnLeft = layout.cover.left == 0f
        val splitDp = (if (coverOnLeft) coverWidth else otherWidth) / density
        val visible = height / density
        val rendered = if (coverOnLeft) layout.copy(
            cover = AdaptiveLayoutPolicy.PaneBounds(0f, 0f, splitDp, visible),
            player = AdaptiveLayoutPolicy.PaneBounds(splitDp, 0f, width / density, visible))
        else layout.copy(
            player = AdaptiveLayoutPolicy.PaneBounds(0f, 0f, splitDp, visible),
            cover = AdaptiveLayoutPolicy.PaneBounds(splitDp, 0f, width / density, visible))
        val changed = renderedPaneLayout != rendered
        renderedPaneLayout = rendered

        val sleeveParams = sleeve.layoutParams as FrameLayout.LayoutParams
        val gravity = android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL
        if (sleeveParams.width != side || sleeveParams.height != side || sleeveParams.gravity != gravity) {
            sleeveParams.width = side
            sleeveParams.height = side
            sleeveParams.gravity = gravity
            sleeve.layoutParams = sleeveParams
        }
        val wellParams = well.layoutParams as LayoutParams
        if (wellParams.height != 0 || wellParams.weight != 1f) {
            wellParams.height = 0
            wellParams.weight = 1f
            well.layoutParams = wellParams
        }
        if (well.paddingTop != 0 || well.paddingBottom != 0)
            well.setPadding(well.paddingLeft, 0, well.paddingRight, 0)
        if (coverRegion.paddingTop != 0) coverRegion.setPadding(0, 0, 0, 0)
        if (trackRegion.paddingTop != otherPad) trackRegion.setPadding(0, otherPad, 0, 0)
        // The probe left the rows measured at the policy's half width with no pending layout
        // request, so the regions' measure may reuse that cache. Invalidate it explicitly.
        header.forceLayout(); nowRow.forceLayout()
        for (row in listOf(header, nowRow)) for (i in 0 until row.childCount) row.getChildAt(i).forceLayout()
        coverRegion.forceLayout(); trackRegion.forceLayout()
        coverRegion.measure(exact(coverWidth), exact(height))
        trackRegion.measure(exact(otherWidth), exact(height))
        if (equaliseTransportGaps()) trackRegion.measure(exact(otherWidth), exact(height))
        setMeasuredDimension(width, height)
        if (changed) onPaneLayoutChanged?.invoke(rendered)
    }

    /** Distance from a TextView's top to its cap-height glyph top (includeFontPadding=false). */
    private fun glyphOffset(view: android.widget.TextView): Float {
        val bounds = android.graphics.Rect()
        val ascent = view.paint.fontMetrics.ascent
        // Ascender top ("l" rises above cap height), from a fixed sample so the geometry never
        // depends on the title's content (a resize would restart its marquee).
        view.paint.getTextBounds("lH", 0, 2, bounds)
        return view.paddingTop - ascent + bounds.top
    }

    /** Portrait geometry of the views LANDSCAPE tightens: view -> (padTop, padBottom, minH, marginTop). */
    private val portable = HashMap<View, IntArray>()

    private fun tighten(view: View, padTop: Int, padBottom: Int, minHeight: Int?, marginTop: Int?) {
        val params = view.layoutParams as MarginLayoutParams
        portable.getOrPut(view) { intArrayOf(view.paddingTop, view.paddingBottom, view.minimumHeight, params.topMargin) }
        if (view.paddingTop != padTop || view.paddingBottom != padBottom)
            view.setPadding(view.paddingLeft, padTop, view.paddingRight, padBottom)
        if (minHeight != null && view.minimumHeight != minHeight) view.minimumHeight = minHeight
        if (marginTop != null && params.topMargin != marginTop) { params.topMargin = marginTop; view.layoutParams = params }
    }

    /** Short landscape height: trim the vertical gaps, never the 48dp touch targets. */
    private fun tightenLandscape() {
        tighten(original[0], 0, px(8f), null, null)                    // title row
        tighten(original[3], original[3].paddingTop, original[3].paddingBottom, null, px(2f)) // seek bar
        // Transport row: 48dp targets; its top margin is solved by equaliseTransportGaps().
        tighten(original[5], 0, 0, px(48f), null)
        // TOC header: no extra margin; the gap below the icons is the reference (larger) gap.
        tighten(original[6], 0, px(4f), null, 0)
    }

    /**
     * Visible gaps, not view boxes: time-digit baseline -> transport icons equals transport
     * icons -> TOC title cap top, both taking the larger (lower) gap. Icons are centred in
     * their 48dp row, so their own air cancels out; the transport row's top margin is solved
     * from the text metrics. Returns true if it changed.
     */
    private fun equaliseTransportGaps(): Boolean {
        val timesRow = original[4]
        val elapsed = findViewById<android.widget.TextView>(R.id.elapsed)
        val tocRow = original[6]
        val toc = findViewById<android.widget.TextView>(R.id.toc_title)
        if (elapsed.baseline < 0 || toc.baseline < 0) return false
        // Ink of the actual strings: CJK "曲目表" sits lower than a Latin cap height.
        val bounds = android.graphics.Rect()
        val label = toc.text.toString().ifEmpty { "H" }
        toc.paint.getTextBounds(label, 0, label.length, bounds)
        val belowDigits = timesRow.paddingBottom + elapsed.measuredHeight - elapsed.baseline
        // toc row is gravity=center_vertical; a taller sibling (meta / pick-all) offsets the title.
        val tocInRow = if (tocRow.measuredHeight > 0) (tocRow.measuredHeight - tocRow.paddingTop -
            tocRow.paddingBottom - toc.measuredHeight) / 2 else 0
        val aboveCap = tocRow.paddingTop + tocInRow + toc.baseline + bounds.top
        val tocTop = (tocRow.layoutParams as MarginLayoutParams).topMargin
        val target = tocTop + aboveCap - belowDigits
        val transport = original[5]
        val params = transport.layoutParams as MarginLayoutParams
        if (params.topMargin == target) return false
        params.topMargin = target
        transport.layoutParams = params
        return true
    }

    /** Undo LANDSCAPE-only geometry before the portrait / fold paths measure. */
    private fun restorePortableGeometry() {
        for ((view, g) in portable) {
            if (view.paddingTop != g[0] || view.paddingBottom != g[1])
                view.setPadding(view.paddingLeft, g[0], view.paddingRight, g[1])
            if (view.minimumHeight != g[2]) view.minimumHeight = g[2]
            val params = view.layoutParams as MarginLayoutParams
            if (view !== original[6] && params.topMargin != g[3]) { params.topMargin = g[3]; view.layoutParams = params }
        }
        val well = original[1]
        if (well.paddingTop != wellPaddingTop || well.paddingBottom != wellPaddingBottom)
            well.setPadding(well.paddingLeft, wellPaddingTop, well.paddingRight, wellPaddingBottom)
        if (trackRegion.paddingTop != 0) trackRegion.setPadding(0, 0, 0, 0)
        if (coverRegion.paddingTop != 0) coverRegion.setPadding(0, 0, 0, 0)
        val headerParams = original[0].layoutParams as MarginLayoutParams
        if (headerParams.topMargin != 0) { headerParams.topMargin = 0; original[0].layoutParams = headerParams }
        for (view in topLineViews()) org.open2352.player.ui.InkAlign.unpinTop(view)
        val by = findViewById<android.widget.TextView>(R.id.now_by)
        val nowTitle = findViewById<android.widget.TextView>(R.id.now_title)
        if (artistPortraitPx > 0f && by.textSize != artistPortraitPx) by.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, artistPortraitPx)
        if (titlePortraitPx > 0f && nowTitle.textSize != titlePortraitPx) nowTitle.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, titlePortraitPx)
        if (!artistPortraitTy.isNaN()) by.translationY = artistPortraitTy
        val nowTitleParams = nowTitle.layoutParams as MarginLayoutParams
        if (nowTitleParams.bottomMargin != 0) { nowTitleParams.bottomMargin = 0; nowTitle.layoutParams = nowTitleParams }
        val column = nowTitle.parent as View
        if (column.layoutParams.height != LayoutParams.WRAP_CONTENT) {
            column.layoutParams = column.layoutParams.apply { height = LayoutParams.WRAP_CONTENT }
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        if (paneLayout.mode == AdaptiveLayoutPolicy.Mode.LANDSCAPE) {
            val coverOnLeft = paneLayout.cover!!.left == 0f
            val coverLeft = if (coverOnLeft) 0 else measuredWidth - coverRegion.measuredWidth
            val otherLeft = if (coverOnLeft) coverRegion.measuredWidth else 0
            coverRegion.layout(coverLeft, 0, coverLeft + coverRegion.measuredWidth, coverRegion.measuredHeight)
            trackRegion.layout(otherLeft, 0, otherLeft + trackRegion.measuredWidth, trackRegion.measuredHeight)
            pinTopLine()
            pinArtistBaseline()
            return
        }
        if (paneLayout.mode == AdaptiveLayoutPolicy.Mode.COMPACT) {
            if (boundedCompact) {
                playerViewport.layout(0, 0, measuredWidth, compactPlayerHeight)
                trackRegion.layout(0, compactPlayerHeight, measuredWidth, measuredHeight)
            } else super.onLayout(changed, left, top, right, bottom)
            return
        }
        val split = px(paneLayout.player.left)
        trackRegion.layout(0, 0, split, trackRegion.measuredHeight)
        // (dual-pane fold modes only; LANDSCAPE returned above)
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

    /** Portrait sizes (px) / artist translation, restored when leaving LANDSCAPE. */
    private var titlePortraitPx = 0f
    private var artistPortraitPx = 0f
    private var artistPortraitTy = Float.NaN
    /** Song-independent landscape title size (before per-song optical correction). */
    private var titleBasePx = 0f

    /** Ink height above the baseline of [view]'s current text, at text size [size]. */
    private fun inkHeight(view: android.widget.TextView, size: Float): Float {
        // Fixed sample (CJK + ascender + descender), never the song: the size must not jump
        // between songs (an all-caps title has little ink and used to blow up to the max scale).
        val (top, bottom) = org.open2352.player.ui.InkAlign.bodyInk(view, size, INK_SAMPLE)
        return bottom - top
    }

    /** Natural single-line height of [view] for its current text (fallback fonts included). */
    private fun lineBox(view: android.widget.TextView): Int {
        val any = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        view.measure(any, any)
        return view.measuredHeight
    }

    /** Visible gap from the play button's bottom (artist baseline) to the seek track's top. */
    private fun seekGap(): Float {
        val seek = original[3]
        val params = seek.layoutParams as MarginLayoutParams
        val h = if (seek.measuredHeight > 0) seek.measuredHeight else seek.layoutParams.height
        return params.topMargin + h / 2f - 1.5f * density
    }

    /**
     * LANDSCAPE: scale the now-playing title and artist together (same factor) so that, between
     * the play button's top and bottom, title ink top = play top, artist baseline = play bottom,
     * and the title->artist gap equals the artist->seek-track gap below.
     */
    private fun fitNowPlaying() {
        val title = findViewById<android.widget.TextView>(R.id.now_title)
        val by = findViewById<android.widget.TextView>(R.id.now_by)
        if (titlePortraitPx == 0f) titlePortraitPx = title.textSize
        if (artistPortraitPx == 0f) artistPortraitPx = by.textSize
        if (artistPortraitTy.isNaN()) artistPortraitTy = by.translationY
        val playH = resources.getDimension(R.dimen.play_size)
        val gap = seekGap()
        // Title ink top on the play top, artist ink bottom on the play bottom:
        // title ink + gap + artist ink = play height, gap = artist -> seek track gap.
        val ink = inkHeight(title, titlePortraitPx) + inkHeight(by, artistPortraitPx)
        if (ink <= 0f) return
        val scale = ((playH - gap) / ink).coerceIn(1f, LANDSCAPE_NOW_MAX_SCALE)
        // The column box is fixed to the play height; glyphs are placed by translation (top
        // line / artist baseline), so line-box air never pushes the row taller.
        val column = title.parent as View
        val params = column.layoutParams
        if (params.height != playH.roundToInt()) { params.height = playH.roundToInt(); column.layoutParams = params }
        // Per text: match each line's body ink (top .. baseline, descenders excluded) to the
        // reference ink, so Latin caps get the same visible height as CJK (not the same em).
        fun matched(view: android.widget.TextView, base: Float): Float {
            val ref = inkHeight(view, base)
            val text = view.text?.takeIf { it.isNotBlank() } ?: return base
            val body = org.open2352.player.ui.InkAlign.bodyInk(view, base, text).let { it.second - it.first }
            if (body <= 0f) return base
            // Only a light optical correction: full matching blows Latin caps up ~1.3x (they
            // look far bigger than CJK at equal ink height); none leaves them looking small.
            return base * (ref / body).coerceIn(LATIN_MIN_CORRECTION, LATIN_MAX_CORRECTION)
        }
        titleBasePx = titlePortraitPx * scale
        val t = matched(title, titleBasePx)
        // The artist line is fixed: one size per screen, never re-sized per song.
        val a = artistPortraitPx * scale
        if (kotlin.math.abs(title.textSize - t) > 0.5f) title.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, t)
        if (kotlin.math.abs(by.textSize - a) > 0.5f) by.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, a)
        // The column is fixed to the play height; a vertical LinearLayout would hand the artist
        // only the leftover height and clip its glyphs. Let the title overlap by the shortfall
        // (glyphs are placed by translation anyway) so the artist always keeps its full box.
        val byParams = by.layoutParams as MarginLayoutParams
        val overflow = lineBox(title) + byParams.topMargin + lineBox(by) - playH.roundToInt()
        val titleParams = title.layoutParams as MarginLayoutParams
        val bottom = -overflow.coerceAtLeast(0)
        if (titleParams.bottomMargin != bottom) { titleParams.bottomMargin = bottom; title.layoutParams = titleParams }
    }

    private var artistWatched = false

    /**
     * Place the artist line (translation only) so the visible gap title-ink-bottom -> artist
     * ink top equals artist ink bottom -> seek track top, for the text actually shown. With
     * the screen-fixed scale this also puts the artist's bottom on the play button's bottom.
     */
    private fun pinArtistBaseline() {
        val title = findViewById<android.widget.TextView>(R.id.now_title)
        val by = findViewById<android.widget.TextView>(R.id.now_by)
        if (!artistWatched) {
            artistWatched = true
            val watcher = object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) {
                    if (paneLayout.mode != AdaptiveLayoutPolicy.Mode.LANDSCAPE) return
                    // Refit right away (the text change restarts the marquee anyway), so the
                    // next layout already has the final size and nothing resizes afterwards.
                    fitNowPlaying()
                    positionArtist()
                }
            }
            title.addTextChangedListener(watcher)
            by.addTextChangedListener(watcher)
            by.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                if (paneLayout.mode == AdaptiveLayoutPolicy.Mode.LANDSCAPE) positionArtist()
            }
        }
        positionArtist()
    }

    private fun positionArtist() {
        val title = findViewById<android.widget.TextView>(R.id.now_title)
        val by = findViewById<android.widget.TextView>(R.id.now_by)
        val play = findViewById<View>(R.id.btn_play)
        val seek = original[3]
        // Fixed reference ink only (never the song's own glyphs), so the artist line sits at the
        // same place for every track.
        val titleSize = if (titleBasePx > 0f) titleBasePx else title.textSize
        val (tTop, tBottom) = org.open2352.player.ui.InkAlign.bodyInk(title, titleSize, INK_SAMPLE)
        val titleInkBottom = layoutTop(play) + (tBottom - tTop)   // title ink top is on play top
        val seekTop = layoutTop(seek) + seek.height / 2f - 1.5f * density
        val (sTop, sBottom) = org.open2352.player.ui.InkAlign.bodyInk(by, by.textSize, INK_SAMPLE)
        val byBaseline = if (by.layout != null) by.baseline.toFloat()
            else by.extendedPaddingTop - by.paint.fontMetrics.ascent
        val bTop = byBaseline + sTop
        val bBottom = byBaseline + sBottom
        // Equal gaps; if the text is too tall for that, keep the bottom edge on the play bottom.
        val playBottom = layoutTop(play) + play.height.toFloat()
        val inkTop = minOf((titleInkBottom + seekTop - (bBottom - bTop)) / 2f, playBottom - (bBottom - bTop))
        val ty = inkTop - layoutTop(by) - bTop
        if (by.translationY != ty) by.translationY = ty
    }

    /** Views whose visible ink top sits on the landscape top line (the play button's top). */
    private fun topLineViews(): List<View> = listOf(
        findViewById(R.id.app_title),
        (findViewById<ViewGroup>(R.id.btn_settings)).getChildAt(0),
        findViewById(R.id.tray_icon),
        findViewById(R.id.now_title))

    /**
     * One visible top line across both halves: album title glyphs, settings / tray glyphs and
     * the now-playing title glyphs all start where the play button starts. Translation only,
     * so it never triggers a relayout (marquee offsets survive); re-applied on text / icon
     * changes by [org.open2352.player.ui.InkAlign].
     */
    private fun pinTopLine() {
        val play = findViewById<View>(R.id.btn_play)
        val line = layoutTop(play).toFloat()
        for (view in topLineViews()) org.open2352.player.ui.InkAlign.pinTop(view, line - layoutTop(view))
    }

    /** View's layout top in this layout's coordinates, ignoring translations. */
    private fun layoutTop(view: View): Int {
        var y = 0
        var v: View = view
        while (v !== this) {
            y += v.top
            v = v.parent as? View ?: break
        }
        return y
    }

    private fun exact(size: Int) = MeasureSpec.makeMeasureSpec(size.coerceAtLeast(0), MeasureSpec.EXACTLY)

    private companion object {
        /** Breathing room under the cover, same as the side inset. */
        const val LANDSCAPE_COVER_BOTTOM_DP = 28f
        /** Readable minimum for the other half (now playing, transport, TOC). */
        const val LANDSCAPE_MIN_OTHER_DP = 360f
        /** Upper bound for the shared now-playing title / artist scale. */
        const val LANDSCAPE_NOW_MAX_SCALE = 1.35f
        /** Minimum distance from the screen top to the landscape top line. */
        const val LANDSCAPE_TOP_LINE_DP = 40f
        /** Song-independent ink reference: CJK body + Latin ascender, sitting on the baseline
         *  (descenders may hang into the gap below, like any typeset line). */
        const val INK_SAMPLE = "国lH"
        /** Bounds of the per-text optical size correction against [INK_SAMPLE]. */
        const val LATIN_MIN_CORRECTION = 0.95f
        const val LATIN_MAX_CORRECTION = 1.10f
    }
}
