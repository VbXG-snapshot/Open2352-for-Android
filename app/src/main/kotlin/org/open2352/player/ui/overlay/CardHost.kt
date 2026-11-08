package org.open2352.player.ui.overlay

import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ScrollView
import org.open2352.player.R
import org.open2352.player.ui.Reveals
import org.open2352.player.ui.ThemeUtils
import org.open2352.player.ui.layout.AdaptiveLayoutPolicy
import org.open2352.player.ui.layout.AdaptivePlaybackLayout

/** Shared surfaces and geometry. Reparenting never calls form open/save/cancel. */
class CardHost(private val root: FrameLayout, private val fallbackAnchor: View) {
    val height: Int get() = root.height
    fun paneHeight(anchor: View?): Int = bounds(anchor ?: fallbackAnchor).height()
    private val adaptive = root.rootView.findViewById<AdaptivePlaybackLayout>(R.id.screen_body)
    private data class Form(val scrim: ViewGroup, val card: View, val scroll: ScrollView)
    private data class FieldViewport(val parent: ViewGroup, val index: Int, val scroll: ScrollView, val content: View, val params: ViewGroup.LayoutParams)
    private val residentFields = mutableMapOf<View, List<FieldViewport>>()
    private val forms = mutableMapOf<View, Form>()
    private val anchors = mutableMapOf<View, View>()
    private val menus = mutableSetOf<View>()
    private val requestedHeights = mutableMapOf<View, Int>()
    private val transitions = mutableMapOf<View, Int>()
    private var nextTransition = 0
    private val sessions = mutableMapOf<View, Int>()
    private var nextSession = 0
    private var active: Form? = null
    private var explicit = false
    private var defaultAlbum: (() -> Unit)? = null
    private var refreshAlbum: (() -> Boolean)? = null
    private var updating = false
    private var disposed = false
    /** Destruction, not onStop: live replacement sessions still receive their completions. */
    fun dispose() {
        disposed = true
        transitions.clear()
        sessions.clear()
        adaptive?.onPaneLayoutChanged = null
        defaultAlbum = null
        refreshAlbum = null
    }
    private val panel = ResidentPanelHost(root.context) { }
    private val book get() = adaptive?.renderedPaneLayout?.mode == AdaptiveLayoutPolicy.Mode.BOOK

    /** Task4 seam: presentation state only; form owners expose their own draft snapshots. */
    data class PresentationState(val cardId: Int?, val explicit: Boolean, val expanded: Boolean, val offsetFraction: Float? = null)
    fun capturePresentation() = PresentationState(active?.card?.id, explicit, panel.expanded, panel.offsetFraction)
    fun restoreExpansion(expanded: Boolean) = panel.restorePosition(expanded)
    fun restorePresentation(state: PresentationState) = panel.restorePosition(state.expanded, state.offsetFraction)

    init {
        adaptive?.onPaneLayoutChanged = { refreshPresentation() }
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (disposed) return@addOnLayoutChangeListener
            refreshPresentation()
            for ((scrim, anchor) in anchors.toMap()) {
                if (scrim.visibility == View.VISIBLE) {
                    val form = forms[scrim]
                    val surface = form?.scroll ?: (scrim as? ViewGroup)?.getChildAt(0)
                    if (surface != null) place(surface, scrim, anchor)
                }
            }
            // Existing visible overlays may predate this host and never pass through show().
            for (index in 0 until root.childCount) {
                val scrim = root.getChildAt(index) as? ViewGroup ?: continue
                // A dropdown ScrollView also has one child, but is not a modal scrim.
                if (scrim in menus || scrim in anchors || scrim in forms || scrim.visibility != View.VISIBLE || scrim.childCount != 1) continue
                val surface = scrim.getChildAt(0)
                if (surface.visibility == View.VISIBLE) place(surface, scrim, fallbackAnchor)
            }
        }
    }

    fun registerForm(scrim: View, card: View) {
        if (forms.containsKey(scrim)) return
        val parent = scrim as ViewGroup
        parent.removeView(card)
        val scroll = ScrollView(root.context).apply {
            isFillViewport = false
            clipToPadding = false
            clipChildren = false
            addView(card, FrameLayout.LayoutParams(-1, -2))
            visibility = View.GONE
        }
        parent.addView(scroll, FrameLayout.LayoutParams(-1, -2))
        forms[scrim] = Form(parent, card, scroll)
    }
    fun defaultAlbum(refresh: () -> Boolean, provider: () -> Unit) {
        refreshAlbum = refresh
        defaultAlbum = provider
    }
    /** Read the current rendered presentation, including any rotation since the action began. */
    fun isResidentPresentation() = !disposed && book
    fun isPresented(scrim: View) = active?.scrim === scrim || scrim.visibility == View.VISIBLE
    fun isPassive(scrim: View) = active?.scrim === scrim && !explicit
    fun promote(scrim: View) { if (active?.scrim === scrim) explicit = true }
    /** Presentation-only Back: retain the current draft and its session. */
    fun collapseResident(scrim: View): Boolean {
        if (!book || active?.scrim !== scrim || !panel.expanded) return false
        panel.setExpanded(false)
        return true
    }

    /** Called after playback/disc/metadata effects as well as rendered viewport changes. */
    fun refreshPresentation() {
        if (disposed || updating) return
        updating = true
        try {
            if (active != null && !explicit && refreshAlbum?.invoke() == false) {
                active?.let { detachResident(it); it.scroll.visibility = View.GONE; it.card.visibility = View.GONE }
                active = null
            }
            val form = active
            if (form != null) {
                if (book) mountResident(form)
                else if (explicit) mountModal(form)
                else {
                    detachResident(form)
                    form.scroll.visibility = View.GONE
                    form.card.visibility = View.GONE
                    active = null
                }
            }
            if (book && active == null) defaultAlbum?.invoke()
        } finally { updating = false }
    }

    fun showPassive(scrim: View, card: View) {
        if (!book || (active != null && active?.scrim !== scrim)) return
        active = forms[scrim] ?: return
        sessions[scrim] = ++nextSession
        explicit = false
        mountResident(active!!)
    }

    private fun unwrapFields(card: View) {
        if (residentFields.containsKey(card)) return
        val fields = mutableListOf<FieldViewport>()
        fun visit(group: ViewGroup) {
            for (index in 0 until group.childCount) {
                val child = group.getChildAt(index)
                if (child is ScrollView && child.childCount == 1) {
                    val content = child.getChildAt(0)
                    fields += FieldViewport(group, index, child, content, child.layoutParams)
                } else if (child is ViewGroup) visit(child)
            }
        }
        if (card is ViewGroup) visit(card)
        fields.forEach {
            it.scroll.scrollTo(0, 0)
            it.scroll.removeView(it.content)
            it.parent.removeView(it.scroll)
            it.parent.addView(it.content, it.index, it.params)
        }
        residentFields[card] = fields
    }
    private fun restoreFields(card: View) {
        residentFields.remove(card)?.forEach {
            it.parent.removeView(it.content)
            it.scroll.addView(it.content, FrameLayout.LayoutParams(-1, -2))
            it.parent.addView(it.scroll, it.index, it.params)
        }
    }

    private fun mountResident(form: Form) {
        val container = adaptive?.residentEditorHost ?: return
        val focused = form.card.findFocus()
        // A pending modal open no longer owns visibility once mounted synchronously in BOOK.
        if ((transitions[form.scrim] ?: 0) > 0) transitions.remove(form.scrim)
        form.scrim.visibility = View.GONE
        form.scrim.alpha = 1f
        if (panel.parent !== container) {
            (panel.parent as? ViewGroup)?.removeView(panel)
            container.addView(panel, FrameLayout.LayoutParams(-1, -2))
        }
        if (form.card.parent !== panel) {
            form.scroll.scrollTo(0, 0)
            unwrapFields(form.card)
            panel.show(form.card)
        }
        panel.visibility = View.VISIBLE
        form.scroll.visibility = View.VISIBLE
        form.card.visibility = View.VISIBLE
        form.card.clipBounds = null
        form.card.elevation = 0f
        form.card.background = null
        focused?.requestFocus()
    }
    private fun detachResident(form: Form) {
        if (form.card.parent === panel) {
            panel.removeView(form.card)
            restoreFields(form.card)
            form.scroll.addView(form.card, FrameLayout.LayoutParams(-1, -2))
        }
        if (form.scroll.parent !== form.scrim) {
            (form.scroll.parent as? ViewGroup)?.removeView(form.scroll)
            form.scrim.addView(form.scroll, FrameLayout.LayoutParams(-1, -2))
        }
        // Another form may already own the shared resident panel when an old close ends.
        if (panel.childCount == 0) panel.visibility = View.GONE
    }
    private fun mountModal(form: Form) {
        detachResident(form)
        form.card.setBackgroundResource(R.drawable.bg_card)
        form.card.elevation = ThemeUtils.dp(root.context, 24f).toFloat()
        if (!transitions.containsKey(form.scrim)) {
            form.scrim.visibility = View.VISIBLE
            form.scrim.alpha = 1f
            form.scroll.visibility = View.VISIBLE
            form.card.visibility = View.VISIBLE
        }
        place(form.scroll, form.scrim, anchors[form.scrim] ?: fallbackAnchor)
    }

    /** Passive BOOK metadata is not a modal session; explicitly opened/edited forms are. */
    fun anyVisible(vararg scrims: View): Boolean = scrims.any {
        it.visibility == View.VISIBLE || (active?.scrim === it && explicit)
    }

    fun show(scrim: View, card: View, anchor: View?, origin: IntArray, shown: Runnable) {
        if (disposed) return
        val target = anchor ?: fallbackAnchor
        anchors[scrim] = target
        // Floating overlays (Settings) need the same close/reopen ownership as forms.
        sessions[scrim] = ++nextSession
        val form = forms[scrim]
        if (form != null) {
            transitions.remove(scrim)
            active?.takeIf { it !== form }?.let {
                detachResident(it); it.scrim.visibility = View.GONE; it.scroll.visibility = View.GONE
            }
            active = form
            explicit = true
            if (book) {
                mountResident(form)
                shown.run()
                return
            }
            mountModal(form)
        } else {
            requestedHeights[card] = card.layoutParams.height
        }
        val surface = form?.scroll ?: card
        val token = ++nextTransition
        transitions[scrim] = token
        scrim.visibility = View.VISIBLE
        scrim.alpha = 0f
        card.visibility = View.VISIBLE
        surface.visibility = View.INVISIBLE
        surface.post {
            if (transitions[scrim] != token) return@post
            val point = place(surface, scrim, target)
            origin[0] = point[0]; origin[1] = point[1]
            surface.viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    surface.viewTreeObserver.removeOnPreDrawListener(this)
                    if (transitions[scrim] != token) return true
                    transitions.remove(scrim)
                    if (form == null || !book) Reveals.open(scrim, surface, point[0], point[1])
                    shown.run()
                    return true
                }
            })
            // Registering a pre-draw listener does not schedule traversal. Placement may
            // already be unchanged, leaving an invisible surface waiting indefinitely.
            root.invalidate()
        }
    }

    /** Restore an existing overlay, not a user entry: no post, fade or reveal.
     * Called before draw once root/pane bounds are known. Layout synchronously so
     * this frame cannot expose the player underneath an unlaid-out surface. */
    fun restoreOverlay(scrim: View, card: View, anchor: View, origin: IntArray) {
        if (disposed) return
        anchors[scrim] = anchor
        sessions[scrim] = ++nextSession
        transitions.remove(scrim)
        requestedHeights[card] = card.layoutParams.height
        scrim.visibility = View.VISIBLE
        scrim.alpha = 1f
        card.visibility = View.VISIBLE
        card.alpha = 1f
        card.clipBounds = null
        val point = place(card, scrim, anchor)
        origin[0] = point[0]; origin[1] = point[1]
        val params = scrim.layoutParams as FrameLayout.LayoutParams
        scrim.measure(View.MeasureSpec.makeMeasureSpec(params.width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(params.height, View.MeasureSpec.EXACTLY))
        scrim.layout(params.leftMargin, params.topMargin,
            params.leftMargin + params.width, params.topMargin + params.height)
    }

    fun close(scrim: View, card: View, origin: IntArray, then: Runnable?) {
        if (disposed) return
        val form = forms[scrim]
        if (form != null && active === form) {
            transitions.remove(scrim)
            val session = sessions[scrim]
            val currentSession = { !disposed && sessions[scrim] == session }
            val finish = Runnable {
                if (disposed) return@Runnable
                if (currentSession()) {
                    transitions.remove(scrim)
                    if (active === form) {
                        active = null
                        explicit = false
                        // This surface is detached below, not animated in place. Reset before
                        // passive rebind so the new album never inherits an outgoing frame.
                        panel.setExpanded(false, animate = false)
                    }
                    detachResident(form)
                    form.scrim.visibility = View.GONE
                    form.scroll.visibility = View.GONE
                    form.card.visibility = View.GONE
                }
                then?.run()
                // Rebuild the passive album only after callbacks (save/cancel/start) settle.
                root.post { refreshPresentation() }
            }
            if (book) finish.run() else {
                transitions[scrim] = -1
                Reveals.closeIfCurrent(scrim, form.scroll, origin[0], origin[1], finish, currentSession)
            }
            return
        }
        if (scrim.visibility != View.VISIBLE) { then?.run(); return }
        transitions.remove(scrim)
        val session = sessions[scrim]
        Reveals.closeIfCurrent(scrim, card, origin[0], origin[1],
            Runnable { if (!disposed) then?.run() }, { !disposed && sessions[scrim] == session })
    }

    private fun bounds(anchor: View): Rect {
        val result = Rect(0, 0, root.width, root.height)
        val layout = adaptive?.renderedPaneLayout ?: return result
        // Bar-phone landscape halves are too narrow for cards; keep them full-screen like COMPACT.
        if (layout.mode == AdaptiveLayoutPolicy.Mode.COMPACT ||
            layout.mode == AdaptiveLayoutPolicy.Mode.LANDSCAPE) return result
        val rootLoc = IntArray(2); val anchorLoc = IntArray(2); val bodyLoc = IntArray(2)
        root.getLocationOnScreen(rootLoc); anchor.getLocationOnScreen(anchorLoc)
        adaptive.getLocationOnScreen(bodyLoc)
        val density = root.resources.displayMetrics.density
        val split = Math.round(layout.player.left * density) + bodyLoc[0] - rootLoc[0]
        if (anchorLoc[0] + anchor.width / 2 < split + rootLoc[0]) result.right = split else result.left = split
        result.top = (bodyLoc[1] - rootLoc[1]).coerceAtLeast(0)
        // BOOK's rendered player stack ends above the dock, but the modal pane includes it.
        result.bottom = (result.top + adaptive.measuredHeight).coerceAtMost(root.measuredHeight)
        return result
    }
    private fun place(surface: View, scrim: View, anchor: View): IntArray {
        val area = bounds(anchor)
        // Restrict both dimming/hit testing and card to the invoking pane, not just card width.
        val scrimParams = scrim.layoutParams as FrameLayout.LayoutParams
        if (scrimParams.width != area.width() || scrimParams.height != area.height() ||
            scrimParams.leftMargin != area.left || scrimParams.topMargin != area.top) {
            scrimParams.width = area.width(); scrimParams.height = area.height()
            scrimParams.leftMargin = area.left; scrimParams.topMargin = area.top
            scrim.layoutParams = scrimParams
        }
        val edge = ThemeUtils.dp(root.context, 28f).coerceAtMost(area.width() / 4)
        val gap = ThemeUtils.dp(root.context, 8f).coerceAtMost(area.height() / 4)
        val width = (area.width() - edge * 2).coerceAtLeast(1)
        val maxHeight = (area.height() - gap * 2).coerceAtLeast(1)
        val requestedHeight = requestedHeights.getOrPut(surface) { surface.layoutParams.height }
        surface.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            if (requestedHeight > 0) View.MeasureSpec.makeMeasureSpec(minOf(requestedHeight, maxHeight), View.MeasureSpec.EXACTLY)
            else View.MeasureSpec.makeMeasureSpec(maxHeight, View.MeasureSpec.AT_MOST))
        val rootLoc = IntArray(2); val anchorLoc = IntArray(2)
        root.getLocationOnScreen(rootLoc); anchor.getLocationOnScreen(anchorLoc)
        val anchorY = anchorLoc[1] - rootLoc[1] - area.top
        val desired = if (anchorY > area.height() / 2) anchorY - surface.measuredHeight - gap else anchorY + anchor.height + gap
        val top = desired.coerceIn(gap, (area.height() - gap - surface.measuredHeight).coerceAtLeast(gap))
        val previous = surface.layoutParams as FrameLayout.LayoutParams
        if (previous.width != width || previous.height != surface.measuredHeight ||
            previous.leftMargin != edge || previous.rightMargin != edge || previous.topMargin != top) {
            surface.layoutParams = FrameLayout.LayoutParams(width, surface.measuredHeight).apply {
                leftMargin = edge; rightMargin = edge; topMargin = top
            }
        }
        return intArrayOf(anchorLoc[0] - rootLoc[0] - area.left + anchor.width / 2 - edge, anchorY + anchor.height / 2 - top)
    }

    fun placeMenu(menu: View, items: View, anchor: View, actions: View? = null): Boolean {
        menus += menu
        val a = IntArray(2); val r = IntArray(2)
        anchor.getLocationOnScreen(a); root.getLocationOnScreen(r)
        val edge = ThemeUtils.dp(root.context, 8f)
        val anchorTop = a[1] - r[1]
        val anchorBottom = anchorTop + anchor.height
        val actionTop = actions?.let {
            val location = IntArray(2)
            it.getLocationOnScreen(location)
            location[1] - r[1]
        } ?: root.height
        val width = anchor.width.coerceAtLeast(1)
        val widthSpec = View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY)
        val count = (items as? ViewGroup)?.childCount ?: 0
        val height = minOf(ThemeUtils.dp(root.context, 240f),
            count * ThemeUtils.dp(root.context, 48f) + edge * 2)
        // Reference placeMenu: below until the action row; otherwise above, then viewport bottom.
        val top = if (actionTop - anchorBottom >= height) anchorBottom
            else if (anchorTop >= height) anchorTop - height
            else maxOf(edge, root.height - height - edge)
        menu.layoutParams = FrameLayout.LayoutParams(width, height).apply {
            leftMargin = a[0] - r[0]
            topMargin = top
        }
        menu.measure(widthSpec, View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        return top < anchorTop
    }
}
