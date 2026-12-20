package org.open2352.player.ui.playback

import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.view.*
import android.widget.*
import org.open2352.player.R
import org.open2352.player.engine.CdPlayer
import org.open2352.player.meta.AlbumMeta
import org.open2352.player.scsi.Toc
import org.open2352.player.ui.*
import org.open2352.player.ui.appearance.ScreenAppearance
import org.open2352.player.ui.appearance.setButtonAccent
import org.open2352.player.ui.appearance.setCheckedFill
import org.open2352.player.ui.overlay.CardHost

/**
 * Main-view owner. Render methods take narrow display data, not service/Drive/session objects.
 * Lazy display reads preserve legacy observer timing; fixed Display values support isolated rendering.
 * Rows are the single mutable adapter/selection projection shared with editor and rip owners.
 * Binding installs listeners once; no teardown gate is added to legacy queued view effects.
 */
class PlaybackScreen(
    private val context: Context,
    private val root: View,
    lightTheme: Boolean,
    handler: Handler,
    private val readyForFirstFrame: () -> Boolean
) {
    /** Narrow display reads evaluated at the original effect boundary, never engine access. */
    interface RenderData {
        val state: Int
        val connecting: Boolean
        val ejecting: Boolean
        val busy: Boolean
        val ripDriveOccupied: Boolean get() = false
        val discPresent: Boolean
        val hasDevice: Boolean
        val currentTrackIndex: Int
        val albumName: String
        val ripMode: Boolean
        val ripping: Boolean
        val pickedCount: Int
        val selectedSeconds: Long
    }

    data class Display(
        override val state: Int,
        override val connecting: Boolean,
        override val ejecting: Boolean,
        override val busy: Boolean,
        override val discPresent: Boolean,
        override val hasDevice: Boolean,
        override val currentTrackIndex: Int,
        override val albumName: String,
        override val ripMode: Boolean,
        override val ripping: Boolean,
        override val pickedCount: Int,
        override val selectedSeconds: Long
    ) : RenderData

    private fun <T : View> view(id: Int): T = root.findViewById(id)
    private val screen: FrameLayout = view(R.id.screen)
    val appTitle: TextView = view(R.id.app_title)
    private val btnTray: FrameLayout = view(R.id.btn_tray)
    private val trayIcon: ImageView = view(R.id.tray_icon)
    private val sleeve: FrameLayout = view(R.id.sleeve)
    private val cover: ImageView = view(R.id.cover)
    private val nowTitle: TextView = view(R.id.now_title)
    private val nowBy: TextView = view(R.id.now_by)
    private val btnStop: FrameLayout = view(R.id.btn_stop)
    private val btnPlay: PlayPauseButton = view(R.id.btn_play)
    private val seekBar: BarView = view(R.id.seek_bar)
    private val elapsed: TextView = view(R.id.elapsed)
    private val duration: TextView = view(R.id.duration)
    private val btnRip: FrameLayout = view(R.id.btn_rip)
    private val ripIcon: ImageView = view(R.id.rip_icon)
    private val btnEditAlbum: FrameLayout = view(R.id.btn_edit_album)
    private val btnPrev: FrameLayout = view(R.id.btn_prev)
    private val btnNext: FrameLayout = view(R.id.btn_next)
    private val pickAll: FrameLayout = view(R.id.pick_all)
    private val pickAllBox: FrameLayout = view(R.id.pick_all_box)
    private val pickAllCheck: ImageView = view(R.id.pick_all_check)
    private val pickAllDash: View = view(R.id.pick_all_dash)
    private val btnLoop: FrameLayout = view(R.id.btn_loop)
    private val loopIcon: ImageView = view(R.id.loop_icon)
    private val tocMeta: TextView = view(R.id.toc_meta)
    private val trackList: ListView = view(R.id.track_list)
    private val tocEmpty = TextView(context)
    val ripScrim: View = view(R.id.rip_scrim)
    val editScrim: View = view(R.id.edit_scrim)
    /** Task3 host: safe-content pane bounds/mode and a non-modal resident editor region. */
    val adaptiveLayout: org.open2352.player.ui.layout.AdaptivePlaybackLayout = view(R.id.screen_body)
    val cardHost = CardHost(view(R.id.overlay_root), btnRip)
    val appearance = ScreenAppearance(context, lightTheme, appTitle, nowTitle, nowBy, sleeve, cover, btnPlay)
    val rows: MutableList<TrackAdapter.Row> = ArrayList()
    private lateinit var adapter: TrackAdapter
    private var activeToast: android.widget.Toast? = null
    private var accentChanged: (Int) -> Unit = {}
    private var blockedMessage: String? = null
    private var positionUnverified = false
    private var ordinaryBy: CharSequence = nowBy.text
    private var displayedToc: Toc? = null
    // Never replace a dialog owner's dismiss/cancel callbacks or retain dismissed windows.
    private val dialogs = java.util.WeakHashMap<android.app.AlertDialog, Unit>()

    internal fun dialogShown(dialog: android.app.AlertDialog) {
        dialogs[dialog] = Unit
        dialog.setButtonAccent(appearance.colors.accent)
    }

    private fun renderBy(value: CharSequence) {
        ordinaryBy = value
        nowBy.text = blockedMessage ?: if (positionUnverified) "播放位置未验证" else value
    }

    init {
        for (label in listOf(elapsed, duration, tocMeta, tocEmpty)) Fonts.bindMixed(label, 400)
        Fonts.bindMixed(view<TextView>(R.id.toc_title), 500)
        screen.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (!readyForFirstFrame()) return false
                return true
            }
        })
    }

    /** Actions own decisions; these listeners only translate view events into named intents. */
    fun bind(actions: PlaybackActions, accentChanged: (Int) -> Unit) {
        this.accentChanged = accentChanged
        adapter = TrackAdapter(context, rows, object : TrackAdapter.Listener {
            override fun onRow(index: Int) = actions.rowPressed(index)
            override fun onPick(index: Int) = actions.pickPressed(index)
            override fun onEdit(index: Int, anchor: View?) = actions.editPressed(true, index, anchor)
        })
        trackList.adapter = adapter
        trackList.addOnLayoutChangeListener { v, left, top, right, bottom, _, _, _, _ ->
            v.clipBounds = android.graphics.Rect(0, 0, right - left, bottom - top)
        }
        tocEmpty.setTextColor(ThemeUtils.themeColor(context, R.attr.cMuted))
        tocEmpty.textSize = 14f
        tocEmpty.setPadding(0, ThemeUtils.dp(context, 16f), 0, 0)
        tocEmpty.setText(R.string.toc_empty_no_device)
        val layout = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        layout.leftMargin = ThemeUtils.dp(context, 28f)
        layout.rightMargin = ThemeUtils.dp(context, 20f)
        val parent = trackList.parent as ViewGroup
        parent.addView(tocEmpty, parent.indexOfChild(trackList) + 1, layout)
        trackList.emptyView = tocEmpty
        btnPlay.setOnClickListener { actions.playPressed() }
        btnStop.setOnClickListener { actions.stopPressed() }
        btnPrev.setOnClickListener { actions.previousPressed() }
        btnNext.setOnClickListener { actions.nextPressed() }
        btnTray.setOnClickListener { actions.trayPressed() }
        btnRip.setOnClickListener { anchor -> actions.ripPressed(anchor) }
        btnEditAlbum.setOnClickListener { anchor -> actions.editPressed(false, -1, anchor) }
        btnLoop.setOnClickListener { actions.cyclePlayMode() }
        pickAll.setOnClickListener { actions.pickAllPressed() }
        pickAll.isEnabled = false
        pickAll.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        syncPickAll(0)
        org.open2352.player.ui.InkAlign.install(trayIcon)
        seekBar.setInteractive(false) // enabled by applyState() only while a track is current
        showPlaceholderTime()
        seekBar.setOnSeekListener { ratio, down, up -> actions.seek(ratio, down, up) }
    }

    fun applyState(display: RenderData) {
        val state = display.state
        appearance.setNameScrolling(state == CdPlayer.STATE_PLAYING || state == CdPlayer.STATE_PAUSED)
        val reading = display.connecting || state == CdPlayer.STATE_CONNECTING || state == CdPlayer.STATE_READING_TOC
        val playing = state == CdPlayer.STATE_PLAYING
        adapter.setPlaying(playing)
        appearance.renderCover(display.ejecting, reading)
        val showEject = display.discPresent && !reading
        trayIcon.setImageResource(if (showEject) R.drawable.ic_tray_eject else R.drawable.ic_tray_read)
        org.open2352.player.ui.InkAlign.alignEnd(trayIcon)
        trayIcon.setColorFilter(if (reading || display.ejecting) context.resources.getColor(R.color.c_amber)
            else ThemeUtils.themeColor(context, R.attr.cFg))
        btnTray.isEnabled = !display.ripDriveOccupied && (!display.busy || !(reading || display.ejecting))
        btnTray.contentDescription = context.getString(when {
            display.ejecting -> R.string.desc_ejecting
            reading -> R.string.desc_reading
            showEject -> R.string.desc_eject
            else -> R.string.desc_read
        })
        btnPlay.setPlaying(playing)
        btnPlay.isEnabled = !reading && !display.ejecting && !display.ripping
        btnPlay.contentDescription = context.getString(when {
            display.ripMode && display.ripping -> R.string.desc_ripping
            display.ripMode -> R.string.desc_begin_rip
            playing -> R.string.desc_pause
            else -> R.string.desc_play
        })
        val driveLock = reading || display.ejecting || display.ripping
        btnStop.isEnabled = !reading && !display.ejecting
        btnPrev.isEnabled = !driveLock && !display.ripMode && display.discPresent
        btnNext.isEnabled = !driveLock && !display.ripMode && display.discPresent
        btnRip.isEnabled = !driveLock && display.discPresent
        btnLoop.isEnabled = !driveLock && !display.ripMode
        btnEditAlbum.isEnabled = !driveLock && display.discPresent
        adapter.setEditsEnabled(!driveLock)
        for (button in listOf(btnPrev, btnNext, btnRip, btnLoop, btnEditAlbum, btnStop)) {
            button.alpha = if (button.isEnabled) 1f else 0.38f
        }
        adapter.notifyDataSetChanged()
        if (display.discPresent && state == CdPlayer.STATE_READY && display.currentTrackIndex < 0) {
            nowTitle.setText(R.string.disc_ready_title)
            renderBy(context.getString(R.string.disc_ready_by))
            appearance.applyNowPlayingTypography()
        }
        // Only a real current track has a timeline to drag; otherwise show placeholder time.
        val hasTrack = display.discPresent && !display.ripMode &&
            display.currentTrackIndex >= 0 && display.currentTrackIndex < rows.size
        seekBar.setInteractive(hasTrack)
        if (!hasTrack && !display.ripMode) showPlaceholderTime()
        if (!display.discPresent) {
            blockedStatus(null)
            nowTitle.setText(if (!display.hasDevice) R.string.no_device_title else R.string.tray_empty_title)
            renderBy(context.getString(if (!display.hasDevice) R.string.no_device_by else R.string.tray_empty_by))
            appearance.applyNowPlayingTypography()
            paintWordmark(display.albumName)
            tocMeta.setText(R.string.toc_none)
            tocEmpty.setText(if (!display.hasDevice) R.string.toc_empty_no_device else R.string.toc_empty_no_disc)
        }
        renderRipFace(display)
    }

    fun progress(fraction: Float, elapsedSeconds: Long, totalSeconds: Long) {
        seekBar.setFraction(fraction)
        elapsed.text = TrackAdapter.formatSeconds(elapsedSeconds)
        duration.text = TrackAdapter.formatSeconds(totalSeconds)
    }

    private fun showPlaceholderTime() {
        elapsed.text = PLACEHOLDER_TIME
        duration.text = PLACEHOLDER_TIME
        seekBar.setFraction(0f)
    }

    fun showElapsed(seconds: Int) {
        elapsed.text = TrackAdapter.formatSeconds(seconds.toLong())
    }

    /** Disc identity and screen projection have independent lifetimes across recreation. */
    fun hasRowsFor(toc: Toc): Boolean = displayedToc === toc

    fun restoreCurrentIndex(index: Int) {
        adapter.setCurrentIndex(index)
        adapter.notifyDataSetChanged()
    }

    fun restorePlaying(playing: Boolean) {
        btnPlay.setPlayingImmediately(playing)
    }

    fun trackChanged(index: Int, discPresent: () -> Boolean, artist: () -> String?) {
        adapter.setCurrentIndex(index)
        adapter.notifyDataSetChanged()
        paintNowPlaying(index, discPresent, artist)
        if (index >= 0) trackList.smoothScrollToPosition(index)
    }

    /** Title observers run before the artist read, matching the original metadata timing. */
    fun paintNowPlaying(index: Int, discPresent: () -> Boolean, artist: () -> String?) {
        if (!discPresent() || index < 0 || index >= rows.size) return
        nowTitle.text = rows[index].title
        val currentArtist = artist()
        renderBy(if (!currentArtist.isNullOrEmpty()) currentArtist else context.getString(R.string.meta_artist_placeholder))
        appearance.applyNowPlayingTypography()
    }

    fun paintWordmark(albumName: String) {
        appearance.paintWordmark(albumName)
    }

    fun resetMetaViews() {
        appearance.showPlaceholder()
        syncAccentColors()
    }

    fun resetDiscViews() {
        playbackPositionStatus(false)
        blockedStatus(null)
        displayedToc = null
        rows.clear()
        adapter.setCurrentIndex(-1)
        adapter.notifyDataSetChanged()
        appearance.resetCoverMotion()
        resetMetaViews()
    }

    fun showCover(bitmap: Bitmap?) {
        appearance.showCover(bitmap)
        syncAccentColors()
    }

    fun syncAccentColors() {
        val colors = appearance.colors
        seekBar.setFillColor(colors.accent)
        adapter.setPlayColors(colors.accent, colors.ink)
        // Rip selection appearance is rendered from a fresh snapshot supplied by the composer.
        accentChanged(colors.accent)
        for (dialog in dialogs.keys) dialog.setButtonAccent(colors.accent)
        adapter.notifyDataSetChanged()
    }

    fun refreshSelectionAccent(display: RenderData) {
        if (display.ripMode) ripIcon.setColorFilter(appearance.colors.accent)
        syncPickAll(display.pickedCount)
    }

    /** Rebuild deliberately discards picks and saved markers, matching metadata delivery before extraction. */
    /** Metadata is a title projection, not a new rip selection/status owner. */
    fun updateMetadataRows(toc: Toc?, meta: AlbumMeta?) {
        if (toc == null || meta == null) return
        if (displayedToc !== toc || rows.size != toc.trackCount()) {
            rebuildRows(toc, meta)
            return
        }
        rows.forEachIndexed { index, row ->
            meta.trackTitles.getOrNull(index)?.takeIf { it.isNotEmpty() }?.let { row.title = it }
        }
        adapter.notifyDataSetChanged()
    }

    fun rebuildRows(toc: Toc?, meta: AlbumMeta?) {
        if (toc !== displayedToc) blockedStatus(null)
        displayedToc = toc
        rows.clear()
        if (toc == null) {
            adapter.notifyDataSetChanged()
            return
        }
        var total = 0L
        for (index in 0 until toc.trackCount()) {
            val track = toc.getTrack(index)
            val row = TrackAdapter.Row()
            val title = if (meta != null && index < meta.trackTitles.size) meta.trackTitles[index] else null
            row.title = if (!title.isNullOrEmpty()) {
                title
            } else {
                context.getString(R.string.track_fallback_fmt, track.number)
            }
            row.seconds = track.durationSeconds().toLong()
            rows.add(row)
            total += row.seconds
        }
        tocMeta.text = context.getString(R.string.toc_meta_fmt, rows.size, TrackAdapter.formatSeconds(total))
        adapter.notifyDataSetChanged()
    }

    fun modeLabel(mode: Int): String = context.getString(when (mode) {
        CdPlayer.MODE_REPEAT_ONE -> R.string.mode_one
        CdPlayer.MODE_REPEAT_ALL -> R.string.mode_all
        CdPlayer.MODE_SHUFFLE -> R.string.mode_shuffle
        else -> R.string.mode_order
    })

    fun paintLoopIcon(mode: Int) {
        loopIcon.setImageResource(when (mode) {
            CdPlayer.MODE_REPEAT_ONE -> R.drawable.ic_loop_one
            CdPlayer.MODE_REPEAT_ALL -> R.drawable.ic_loop_all
            CdPlayer.MODE_SHUFFLE -> R.drawable.ic_loop_shuffle
            else -> R.drawable.ic_loop_all
        })
        loopIcon.imageTintList = android.content.res.ColorStateList.valueOf(
            ThemeUtils.themeColor(context, R.attr.cFg))
        loopIcon.alpha = if (mode == CdPlayer.MODE_SEQUENCE) 0.38f else 1f
        btnLoop.contentDescription = modeLabel(mode)
    }

    fun stopNameScrolling() {
        appearance.setNameScrolling(false)
    }

    fun enteredRipMode(display: RenderData) {
        adapter.setRipMode(true)
        adapter.setCurrentIndex(-1)
        btnPlay.setRipMode(true)
        btnPlay.setRipping(false)
        animatePickAll(true)
        ripIcon.setColorFilter(appearance.colors.accent)
        syncPickAll(display.pickedCount)
        adapter.notifyDataSetChanged()
    }

    /** Recreation restore: final rip face/rows/pick-all width, no entry animations. */
    fun restoredRipMode(display: RenderData) {
        adapter.setRipModeImmediately(true)
        adapter.setCurrentIndex(-1)
        btnPlay.setRipModeImmediately(true)
        btnPlay.setRipping(false)
        // A delayed bind first rendered empty rows. Replay the restored picks, not progress.
        btnPlay.setHold(!display.ripping && display.pickedCount == 0)
        pickAll.isEnabled = true
        pickAll.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        val layout = pickAll.layoutParams
        layout.width = ThemeUtils.dp(context, 16f)
        pickAll.layoutParams = layout
        ripIcon.setColorFilter(appearance.colors.accent)
        syncPickAll(display.pickedCount)
        adapter.notifyDataSetChanged()
    }

    fun exitedRipMode(currentTrackIndex: () -> Int?, display: () -> RenderData) {
        adapter.setRipMode(false)
        btnPlay.setRipMode(false)
        animatePickAll(false)
        ripIcon.clearColorFilter()
        val index = currentTrackIndex()
        if (index != null) adapter.setCurrentIndex(index)
        adapter.notifyDataSetChanged()
        applyState(display())
    }

    fun cancelledRipMode() {
        adapter.setRipMode(false)
        btnPlay.setRipMode(false)
        btnPlay.setRipping(false)
        animatePickAll(false)
        ripIcon.clearColorFilter()
    }

    fun selectionChanged(display: RenderData) {
        syncPickAll(display.pickedCount)
        adapter.notifyDataSetChanged()
        renderRipFace(display)
    }

    fun rowsChanged() {
        adapter.notifyDataSetChanged()
    }

    fun scrollToTrack(index: Int) {
        trackList.smoothScrollToPosition(index)
    }

    fun startedRip(display: RenderData) {
        btnPlay.setRipping(true)
        applyState(display)
    }

    private fun animatePickAll(show: Boolean) {
        pickAll.isEnabled = show
        pickAll.importantForAccessibility = if (show) View.IMPORTANT_FOR_ACCESSIBILITY_YES
            else View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        val target = if (show) ThemeUtils.dp(context, 16f) else 0
        val animator = android.animation.ValueAnimator.ofInt(pickAll.layoutParams.width, target)
        animator.duration = 450
        animator.interpolator = android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f)
        animator.addUpdateListener { animation ->
            val layout = pickAll.layoutParams
            layout.width = animation.animatedValue as Int
            pickAll.layoutParams = layout
        }
        animator.start()
    }

    private fun syncPickAll(pickedCount: Int) {
        val all = rows.isNotEmpty() && pickedCount == rows.size
        val some = pickedCount > 0 && pickedCount < rows.size
        pickAll.contentDescription = context.getString(R.string.desc_selection_fmt,
            context.getString(when {
                all -> R.string.desc_selection_all
                some -> R.string.desc_selection_some
                else -> R.string.desc_selection_none
            }), context.getString(if (all) R.string.desc_clear_all else R.string.desc_pick_all))
        pickAll.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = "android.widget.CheckBox"
                info.isCheckable = true
                info.isChecked = all
            }
        }
        val colors = appearance.colors
        if (all || some) {
            pickAllBox.setCheckedFill(colors.accent)
            pickAllCheck.visibility = if (all) View.VISIBLE else View.GONE
            pickAllCheck.setColorFilter(colors.ink)
            pickAllDash.visibility = if (some) View.VISIBLE else View.GONE
            pickAllDash.setBackgroundColor(colors.ink)
        } else {
            pickAllBox.setBackgroundResource(R.drawable.box_outline)
            pickAllCheck.visibility = View.GONE
            pickAllDash.visibility = View.GONE
        }
    }

    private fun renderRipFace(display: RenderData) {
        if (!display.ripMode) return
        btnPlay.setHold(display.ripMode && !display.ripping && display.pickedCount == 0)
        if (!display.ripping) progress(0f, 0, display.selectedSeconds)
    }

    fun playbackPositionStatus(unverified: Boolean) {
        positionUnverified = unverified
        renderBy(ordinaryBy)
        appearance.applyNowPlayingTypography()
    }

    fun blockedStatus(message: String?) {
        blockedMessage = message
        renderBy(ordinaryBy)
        appearance.applyNowPlayingTypography()
    }

    private companion object {
        /** Shown whenever no track is current: any screen, any disc/device state. */
        const val PLACEHOLDER_TIME = "00:00"
    }

    fun toast(message: String?) {
        if (message.isNullOrEmpty()) return
        activeToast?.cancel()
        activeToast = android.widget.Toast.makeText(appTitle.context.applicationContext,
            message, android.widget.Toast.LENGTH_LONG).also { it.show() }
    }
}
