package org.open2352.player.ui

import android.view.View
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.open2352.player.R
import org.open2352.player.engine.CdPlayer
import org.open2352.player.ui.playback.PlaybackActions
import org.open2352.player.ui.playback.PlaybackScreen
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

/** Exercise the new boundaries themselves, in addition to the real Activity listener tests. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [MainActivityFixture.Engine::class, MainActivityFixture.Metadata::class,
    MainActivityFixture.Devices::class, MainActivityFixture.Ripper::class])
@LooperMode(LooperMode.Mode.PAUSED)
class PlaybackComponentsTest : MainActivityFixture() {
    @GraphicsMode(GraphicsMode.Mode.LEGACY)
    @Test fun loopModesUseMutedRepeatForOrderAndRestoreNormalTint() {
        launch(false)
        val icon = activity.findViewById<android.widget.ImageView>(R.id.loop_icon)
        for (mode in listOf(CdPlayer.MODE_SEQUENCE, CdPlayer.MODE_REPEAT_ALL,
            CdPlayer.MODE_REPEAT_ONE, CdPlayer.MODE_SHUFFLE, CdPlayer.MODE_SEQUENCE)) {
            screen().paintLoopIcon(mode)
            val muted = mode == CdPlayer.MODE_SEQUENCE
            assertEquals(ThemeUtils.themeColor(activity, R.attr.cFg), icon.imageTintList!!.defaultColor)
            assertEquals(if (muted) 0.38f else 1f, icon.alpha, 0.001f)
            val drawable = when (mode) {
                CdPlayer.MODE_REPEAT_ONE -> R.drawable.ic_loop_one
                CdPlayer.MODE_SHUFFLE -> R.drawable.ic_loop_shuffle
                else -> R.drawable.ic_loop_all
            }
            assertEquals(drawable, org.robolectric.Shadows.shadowOf(icon.drawable).createdFromResId)
            assertEquals(ThemeUtils.dp(activity, 19f), icon.layoutParams.width)
            assertEquals(ThemeUtils.dp(activity, 19f), icon.layoutParams.height)
        }
    }

    @GraphicsMode(GraphicsMode.Mode.LEGACY)
    @Test fun loopButtonCyclesFromSequenceToAllThenOneThenShuffle() {
        launch(false)
        val button = activity.findViewById<View>(R.id.btn_loop)
        assertEquals(activity.getString(R.string.mode_order), button.contentDescription)
        for (label in listOf(R.string.mode_all, R.string.mode_one, R.string.mode_shuffle, R.string.mode_order)) {
            button.performClick()
            assertEquals(activity.getString(label), button.contentDescription)
        }
    }

    private fun actions(): PlaybackActions =
        MainActivity::class.java.getDeclaredField("actions").apply { isAccessible = true }
            .get(activity) as PlaybackActions

    private fun screen(): PlaybackScreen =
        MainActivity::class.java.getDeclaredField("screen").apply { isAccessible = true }
            .get(activity) as PlaybackScreen

    /** A real touch on the bar: not consumed, fill unchanged, nothing sent to the engine. */
    private fun assertSeekBarRejectsDrag() {
        val bar = activity.findViewById<BarView>(R.id.seek_bar)
        bar.layout(0, 0, 400, 28)
        val before = commands.size
        val down = android.view.MotionEvent.obtain(0, 0, android.view.MotionEvent.ACTION_DOWN, 200f, 14f, 0)
        val move = android.view.MotionEvent.obtain(0, 10, android.view.MotionEvent.ACTION_MOVE, 300f, 14f, 0)
        val up = android.view.MotionEvent.obtain(0, 20, android.view.MotionEvent.ACTION_UP, 300f, 14f, 0)
        assertFalse("bar must not take the drag", bar.dispatchTouchEvent(down))
        bar.dispatchTouchEvent(move); bar.dispatchTouchEvent(up)
        assertEquals(0f, bar.getFraction())
        assertEquals(before, commands.size)
        listOf(down, move, up).forEach { it.recycle() }
    }

    @Test fun noCurrentTrackBarIsInertAndShowsPlaceholderTime() {
        toc = twoTrackDisc()
        currentTrackIndex = -1
        launch(true)
        bind()
        state = CdPlayer.STATE_READY
        service.onState(state)
        assertEquals("00:00", text(R.id.elapsed))
        assertEquals("00:00", text(R.id.duration))
        assertSeekBarRejectsDrag()
        // Once a track is current the bar works again.
        currentTrackIndex = 1
        state = CdPlayer.STATE_PLAYING
        service.onState(state)
        val bar = activity.findViewById<BarView>(R.id.seek_bar)
        val down = android.view.MotionEvent.obtain(0, 0, android.view.MotionEvent.ACTION_DOWN, 200f, 14f, 0)
        assertTrue(bar.dispatchTouchEvent(down))
        down.recycle()
    }

    /** The artist line is Regular (400) everywhere: same weight for Latin and CJK, on every path. */
    @Test fun artistLineIsRegularWeightOnEveryPath() {
        launch(true)
        bind()
        val by = activity.findViewById<android.widget.TextView>(R.id.now_by)
        val title = activity.findViewById<android.widget.TextView>(R.id.now_title)
        fun regular(where: String) {
            assertFalse("artist bold ($where)", by.typeface?.isBold == true)
            if (!Fonts.available()) return
            assertSame("Latin is Roboto 400 ($where)", Fonts.sans(400), by.typeface)
            val text = by.text as android.text.Spanned
            val spans = text.getSpans(0, text.length, android.text.style.MetricAffectingSpan::class.java)
            assertTrue("CJK run styled ($where)", spans.isNotEmpty())
            for (span in spans) {
                val paint = android.text.TextPaint(); span.updateMeasureState(paint)
                assertSame("CJK is Source Han 400 ($where)", Fonts.cjk(400), paint.typeface)
            }
        }
        screen().paintNowPlaying(0, { true }, { "Aimer 中文" })
        regular("track")
        screen().blockedStatus("Extraction blocked 中文")
        regular("blocked")
        screen().blockedStatus(null)
        regular("unblocked")
        assertFalse(title.typeface?.isBold == true)
    }

    @Test fun playbackPositionWarningPersistsThroughArtistUpdatesWithoutBecomingError() {
        launch(true)
        bind()
        val show = screen().javaClass.getMethod("playbackPositionStatus", Boolean::class.javaPrimitiveType)
        show.invoke(screen(), true)
        val by = activity.findViewById<android.widget.TextView>(R.id.now_by)
        assertEquals("播放位置未验证", by.text.toString())
        screen().paintNowPlaying(0, { true }, { "Updated artist" })
        assertEquals("播放位置未验证", by.text.toString())
        screen().blockedStatus("Extraction blocked")
        assertEquals("Extraction blocked", by.text.toString())
        screen().blockedStatus(null)
        assertEquals("播放位置未验证", by.text.toString())
        show.invoke(screen(), false)
        assertEquals("Updated artist", by.text.toString())
    }

    @Test @Config(sdk = [21, 22]) fun pickAllNodesAndTrackRowsPaintTheCurrentFillOnLollipop() {
        toc = twoTrackDisc()
        launch(true); bind()
        actions().ripPressed(null)
        val screen = screen()
        fun apply(accent: Int) {
            // Lollipop's legacy renderer cannot extract pixels from a scaled album bitmap.
            org.robolectric.util.ReflectionHelpers.setField(screen.appearance, "colors",
                org.open2352.player.ui.appearance.AccentColors(accent, -1))
            screen.syncAccentColors()
        }
        fun fill(view: View): Int {
            val shape = view.background as android.graphics.drawable.GradientDrawable
            val paint = org.robolectric.util.ReflectionHelpers.getField<android.graphics.Paint>(shape, "mFillPaint")
            if (android.os.Build.VERSION.SDK_INT == 22) {
                val filter = org.robolectric.util.ReflectionHelpers.getField<android.graphics.PorterDuffColorFilter?>(shape, "mTintFilter")
                if (filter != null) return org.robolectric.util.ReflectionHelpers.getField(filter, "mColor")
            }
            return paint.color
        }
        val all = activity.findViewById<View>(R.id.pick_all_box)
        val first = 0xff008744.toInt()
        apply(first)
        val row = list().adapter.getView(1, null, list())
        val checked = row.findViewById<View>(R.id.track_box)
        assertEquals(listOf(first, first), listOf(fill(all), fill(checked)))
        actions().pickPressed(0)
        val second = 0xffef7c64.toInt()
        apply(second)
        list().adapter.getView(1, row, list())
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.pick_all_dash).visibility)
        assertEquals(listOf(second, second), listOf(fill(all), fill(checked)))
        list().adapter.getView(0, row, list())
        assertEquals(0, fill(checked))
    }

    // Binary checked alone cannot describe partial selection on API 21.
    @Test @Config(sdk = [21, 28]) fun pickAllNodesDescribeThreeStatesNextActionAndExit() {
        toc = twoTrackDisc()
        launch(true)
        bind()
        actions().ripPressed(null)
        val pick = activity.findViewById<View>(R.id.pick_all)
        fun check(description: String, checked: Boolean) {
            val node = pick.createAccessibilityNodeInfo()
            assertTrue(node.isCheckable)
            assertEquals(checked, node.isChecked)
            assertEquals(description, node.contentDescription.toString())
        }
        check("已选择全部音轨；取消全选音轨", true)
        actions().pickPressed(0)
        check("已选择部分音轨；全选音轨", false)
        actions().pickPressed(1)
        check("未选择音轨；全选音轨", false)
        pick.performClick()
        check("已选择全部音轨；取消全选音轨", true)
        pick.performClick()
        check("未选择音轨；全选音轨", false)
        actions().stopPressed()
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS, pick.importantForAccessibility)
        assertFalse(pick.isEnabled)
        screen().rows.clear()
        screen().selectionChanged(actions().display(state).copy(pickedCount = 0))
        check("未选择音轨；全选音轨", false)
    }

    // Width is deliberately zero before the 450ms reveal, never weighted.
    @Test fun pickAllRevealsAndCollapsesWithoutChangingWidthContract() {
        launch(true)
        bind()
        val pick = activity.findViewById<View>(R.id.pick_all)
        assertEquals(0, pick.layoutParams.width)
        actions().ripPressed(null)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
            .idleFor(java.time.Duration.ofMillis(450))
        assertEquals(ThemeUtils.dp(activity, 16f), pick.layoutParams.width)
        actions().stopPressed()
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
            .idleFor(java.time.Duration.ofMillis(450))
        assertEquals(0, pick.layoutParams.width)
    }

    @Test fun decorativeImagesAreExcludedAndNamedParentsKeepCoverAccessible() {
        launch(true)
        bind()
        fun inspect(view: View) {
            if (view is android.widget.ImageView && view.id != R.id.cover) {
                assertEquals("decorative image ${view.id}", View.IMPORTANT_FOR_ACCESSIBILITY_NO, view.importantForAccessibility)
                assertNull(view.contentDescription)
            }
            if (view is android.view.ViewGroup) for (i in 0 until view.childCount) inspect(view.getChildAt(i))
        }
        inspect(activity.findViewById(R.id.screen))
        inspect(list().adapter.getView(0, null, list()))
        assertEquals("专辑封面", activity.findViewById<View>(R.id.cover).contentDescription.toString())
        for ((id, label) in listOf(R.id.about_btn_license to "许可证", R.id.about_btn_source to "源代码",
            R.id.about_btn_privacy to "隐私", R.id.about_btn_third to "第三方", R.id.about_btn_maintainer to "维护者")) {
            val parent = activity.findViewById<android.view.ViewGroup>(id)
            assertEquals(label, parent.contentDescription.toString())
            assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_YES, parent.importantForAccessibility)
            for (i in 0 until parent.childCount) assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, parent.getChildAt(i).importantForAccessibility)
        }
    }

    @Test fun readyTitleReadsIndexAfterAdapterObserverChangesIt() {
        launch(true)
        bind()
        currentTrackIndex = 0
        activity.findViewById<android.widget.TextView>(R.id.now_title).text = "Before observer"
        list().adapter.registerDataSetObserver(object : android.database.DataSetObserver() {
            override fun onChanged() { currentTrackIndex = -1 }
        })
        service.onState(CdPlayer.STATE_READY)
        assertEquals(activity.getString(R.string.disc_ready_title), text(R.id.now_title))
    }

    @Test fun nowPlayingReadsArtistAfterTitleWatcherChangesMetadata() {
        launch(true)
        bind()
        deliver(0, "Album")
        albumSession().meta!!.artist = "Before title"
        activity.findViewById<android.widget.TextView>(R.id.now_title)
            .addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) { }
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    albumSession().meta!!.artist = "After title"
                }
                override fun afterTextChanged(s: android.text.Editable?) { }
            })
        service.onTrackChanged(0)
        assertEquals("After title", text(R.id.now_by))
    }

    @Test fun restorationReadsAdvancementAfterModeAndRowRendering() {
        launch(true)
        bind()
        val replacement = twoTrackDisc()
        currentTrackIndex = 0
        positionSeconds = 2
        state = CdPlayer.STATE_READY
        modeApplied = {
            toc = replacement
            state = CdPlayer.STATE_PLAYING
        }
        val times = activity.findViewById<android.widget.TextView>(R.id.toc_meta)
        times.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) { }
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                currentTrackIndex = 1
                positionSeconds = 23
            }
            override fun afterTextChanged(s: android.text.Editable?) { }
        })
        activity.findViewById<android.widget.TextView>(R.id.now_title)
            .addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) { }
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    positionSeconds = 37
                }
                override fun afterTextChanged(s: android.text.Editable?) { }
            })
        actions().refreshFromService()
        assertSame(replacement, albumSession().toc)
        assertEquals(2, list().adapter.count)
        assertEquals(activity.getString(R.string.track_fallback_fmt, 2), text(R.id.now_title))
        assertEquals("0:37", text(R.id.elapsed))
        assertEquals(TrackAdapter.formatSeconds(replacement.getTrack(1).durationSeconds().toLong()), text(R.id.duration))
        assertEquals(activity.getString(R.string.desc_pause), activity.findViewById<View>(R.id.btn_play).contentDescription)
    }

    @Test fun seekMatrixUsesCurrentTrackAndInvalidIndexRetainsLastPosition() {
        toc = twoTrackDisc()
        currentTrackIndex = 1
        launch(true)
        bind()
        for (playbackState in listOf(CdPlayer.STATE_PLAYING, CdPlayer.STATE_READY)) {
            state = playbackState
            service.onState(state)
            assertTrue(activity.findViewById<View>(R.id.btn_play).isEnabled)
            actions().seek(0.5f, true, true)
            val expected = Math.round(toc.getTrack(1).durationSeconds() * 0.5f)
            assertEquals("seek:$expected", commands.last())
            assertEquals(TrackAdapter.formatSeconds(expected.toLong()), text(R.id.elapsed))
        }
        for (invalidIndex in listOf(-1, toc.trackCount())) {
            currentTrackIndex = invalidIndex
            actions().onProgress(0, 11, 95)
            assertEquals("1:35", text(R.id.duration))
            // No current track: there is no time to seek into.
            val before = commands.size
            actions().seek(0.8f, true, true)
            assertEquals(before, commands.size)
            assertEquals("0:11", text(R.id.elapsed))
        }
        actions().onProgress(0, 12, 0)
        assertEquals("0:00", text(R.id.duration))
    }

    @Test fun ripProgressCannotReplaceSavedPlaybackPositionAndExitRestoresIt() {
        toc = twoTrackDisc()
        currentTrackIndex = 1
        launch(true)
        bind()
        actions().onProgress(1, 43, 300)
        actions().ripPressed(null)
        actions().onProgress(1, 99, 300)
        actions().progress(0.7f, 70, 100)
        assertEquals("1:10", text(R.id.elapsed))
        actions().stopPressed()
        assertEquals("0:43", text(R.id.elapsed))
        assertEquals(TrackAdapter.formatSeconds(toc.getTrack(1).durationSeconds().toLong()), text(R.id.duration))
        assertFalse(actions().display(state).ripMode)
    }

    @Test fun stopDisablesAllNameMarqueesBeforeSynchronousEngineCallback() {
        launch(true)
        bind()
        state = CdPlayer.STATE_PLAYING
        service.onState(state)
        fun scrolling(id: Int): Boolean = MarqueeTextView::class.java
            .getDeclaredField("mPlaybackAllowsScroll").apply { isAccessible = true }
            .getBoolean(activity.findViewById<View>(id))
        val ids = listOf(R.id.app_title, R.id.now_title, R.id.now_by)
        for (id in ids) assertTrue(scrolling(id))
        var observed = false
        beforeStop = {
            for (id in ids) assertFalse(scrolling(id))
            observed = true
        }
        stopCallback = true
        actions().stopPressed()
        assertTrue(observed)
        assertEquals(1, stops)
        for (id in ids) assertFalse(scrolling(id))
    }

    @Test fun deliveredBusyCallbacksDisableViewsAndCommandGuardsRejectInput() {
        launch(true)
        bind()
        for (busyState in listOf(CdPlayer.STATE_CONNECTING, CdPlayer.STATE_READING_TOC)) {
            state = busyState
            service.onState(state)
            for (id in listOf(R.id.btn_play, R.id.btn_stop, R.id.btn_prev, R.id.btn_next,
                R.id.btn_rip, R.id.btn_loop, R.id.btn_edit_album)) {
                assertFalse("disabled $id in $busyState", activity.findViewById<View>(id).isEnabled)
            }
            val modeCount = modes.size
            actions().playPressed()
            actions().previousPressed()
            actions().nextPressed()
            actions().rowPressed(0)
            actions().seek(0.5f, true, true)
            actions().cyclePlayMode()
            actions().ripPressed(null)
            assertTrue(commands.isEmpty())
            assertEquals(modeCount, modes.size)
            assertEquals(activity.getString(R.string.toast_drive_busy), text(R.id.toast))
            assertFalse(actions().display(state).ripMode)
        }
        state = CdPlayer.STATE_READY
        service.onState(state)
        assertTrue(activity.findViewById<View>(R.id.btn_next).isEnabled)
        actions().nextPressed()
        assertTrue("last sequential track cannot start playback", commands.isEmpty())
    }

    @Test fun retainedFirstPreDrawWaitsForBindingThenSleeveSizing() {
        toc = twoTrackDisc()
        currentTrackIndex = 1
        positionSeconds = 55
        state = CdPlayer.STATE_PAUSED
        launch(true)
        bind()
        deliver(0, "Retained")
        val retainedTrackTitle = albumSession().meta!!.trackTitles[1]
        val retained = activity.onRetainNonConfigurationInstance()
        destroy()
        // Disconnect before recreation so retained metadata is still waiting for service replay.
        val connection = org.robolectric.Shadows.shadowOf(org.robolectric.RuntimeEnvironment.getApplication())
            .boundServiceConnections.last()
        connection.onServiceDisconnected(android.content.ComponentName(activity, PlayerService::class.java))
        controller = org.robolectric.Robolectric.buildActivity(MainActivity::class.java)
        org.robolectric.Shadows.shadowOf(controller!!.get()).setLastNonConfigurationInstance(retained)
        controller!!.create().start().resume()
        activity = controller!!.get()
        val root = activity.findViewById<View>(R.id.screen)
        val sleeve = activity.findViewById<View>(R.id.sleeve)
        fun layoutFrame() {
            root.measure(View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(900, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, 600, 900)
        }
        // dispatchOnPreDraw returns true if any listener cancels the frame.
        fun canDrawFrame() = !root.viewTreeObserver.dispatchOnPreDraw()
        layoutFrame()
        assertFalse("Retained content must not draw before playback reconnects", canDrawFrame())
        bind()
        layoutFrame()
        val expected = (600 - ThemeUtils.dp(activity, 32f)) * 2 / 3
        fun assertSleeveReady() {
            assertEquals(expected, sleeve.layoutParams.width)
            assertEquals(expected, sleeve.layoutParams.height)
            assertEquals(expected, sleeve.measuredWidth)
            assertEquals(expected, sleeve.measuredHeight)
            assertEquals(expected, sleeve.width)
            assertEquals(expected, sleeve.height)
        }
        assertSleeveReady()
        assertTrue("Bound content with measured geometry must draw on its first ready frame",
            canDrawFrame())
        repeat(3) {
            layoutFrame()
            assertSleeveReady()
            assertFalse("Repeated layout must converge without another sizing frame", root.isLayoutRequested)
            assertTrue(canDrawFrame())
        }
        assertEquals("Retained", text(R.id.app_title))
        assertEquals(2, list().adapter.count)
        assertEquals(retainedTrackTitle, text(R.id.now_title))
        assertEquals("0:55", text(R.id.elapsed))
        assertEquals(TrackAdapter.formatSeconds(toc.getTrack(1).durationSeconds().toLong()), text(R.id.duration))
        assertEquals(activity.getString(R.string.desc_play), activity.findViewById<View>(R.id.btn_play).contentDescription)
    }

    @Test fun rejectedSeekReleaseRetainsTrackingUntilLaterAcceptedRelease() {
        launch(true)
        bind()
        val actions = actions()
        actions.seek(0.5f, true, false)
        val dragged = text(R.id.elapsed)
        state = CdPlayer.STATE_READING_TOC
        actions.seek(0.8f, false, true)
        actions.onProgress(0, 3, 120)
        assertEquals(dragged, text(R.id.elapsed))
        assertTrue(commands.isEmpty())
        state = CdPlayer.STATE_PAUSED
        actions.seek(0.8f, false, true)
        assertEquals("seek:${Math.round(0.8f * toc.getTrack(0).durationSeconds())}", commands.single())
        actions.onProgress(0, 3, 120)
        assertEquals("0:03", text(R.id.elapsed))
    }

    @Test fun commandOwnerUsesRowSelectionAndRipStopInsteadOfPlaybackCommands() {
        launch(true)
        bind()
        val actions = actions()
        actions.rowPressed(0)
        actions.previousPressed()
        actions.nextPressed()
        assertEquals(listOf("track:0", "previous"), commands)
        actions.ripPressed(null)
        assertTrue(screen().rows.single().pick)
        actions.rowPressed(0)
        assertFalse(screen().rows.single().pick)
        assertEquals(0, actions.display(state).pickedCount)
        val before = stops
        actions.stopPressed()
        assertFalse(actions.display(state).ripMode)
        assertEquals(before, stops)
    }

    @Test fun rendererUsesSuppliedSnapshotNotLivePlaybackOrRipState() {
        launch(true)
        bind()
        val snapshot = actions().display(CdPlayer.STATE_READY).copy(
            connecting = true, busy = true, currentTrackIndex = -1,
            ripMode = true, ripping = true, pickedCount = 0
        )
        state = CdPlayer.STATE_PLAYING
        screen().applyState(snapshot)
        assertFalse(activity.findViewById<View>(R.id.btn_play).isEnabled)
        assertFalse(activity.findViewById<View>(R.id.btn_prev).isEnabled)
        assertFalse(activity.findViewById<View>(R.id.btn_stop).isEnabled)
        assertEquals(activity.getString(R.string.desc_reading), activity.findViewById<View>(R.id.btn_tray).contentDescription)
        assertEquals(activity.getString(R.string.desc_ripping), activity.findViewById<View>(R.id.btn_play).contentDescription)
        assertEquals(activity.getString(R.string.disc_ready_title), text(R.id.now_title))
        assertTrue(commands.isEmpty())
    }

    @Test fun persistedModeIsRestoredAndAppliedOnBind() {
        org.robolectric.RuntimeEnvironment.getApplication().getSharedPreferences("open2352", 0)
            .edit().putInt("play_mode", CdPlayer.MODE_SHUFFLE).commit()
        launch(true)
        bind()
        assertEquals(CdPlayer.MODE_SHUFFLE, modes.last())
        assertEquals(activity.getString(R.string.mode_shuffle), activity.findViewById<View>(R.id.btn_loop).contentDescription)
        actions().cyclePlayMode()
        assertEquals(CdPlayer.MODE_SEQUENCE, modes.last())
    }

    @Test fun selectionVisualsUseCountSnapshotAndSelectedDuration() {
        launch(true)
        bind()
        screen().rows.add(TrackAdapter.Row().apply { seconds = 20 })
        val display = actions().display(state).copy(ripMode = true, pickedCount = 1, selectedSeconds = 20)
        screen().selectionChanged(display)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.pick_all_check).visibility)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.pick_all_dash).visibility)
        assertEquals("0:20", text(R.id.duration))
        screen().selectionChanged(display.copy(pickedCount = 2, selectedSeconds = 40))
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.pick_all_check).visibility)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.pick_all_dash).visibility)
        assertEquals("0:40", text(R.id.duration))
        screen().selectionChanged(display.copy(pickedCount = 0, selectedSeconds = 0))
        assertEquals(View.GONE, activity.findViewById<View>(R.id.pick_all_check).visibility)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.pick_all_dash).visibility)
        assertEquals("0:00", text(R.id.duration))
    }

    @Test fun readyEndAndEmptyDiscRenderingPreserveAccessibilityAndDurations() {
        launch(true)
        bind()
        val ready = actions().display(CdPlayer.STATE_READY).copy(currentTrackIndex = -1)
        screen().applyState(ready)
        assertEquals(activity.getString(R.string.disc_ready_title), text(R.id.now_title))
        assertTrue(activity.findViewById<View>(R.id.btn_next).isEnabled)
        // Disc ready, nothing queued: placeholder time, bar not draggable.
        assertEquals("00:00", text(R.id.elapsed))
        assertEquals("00:00", text(R.id.duration))
        assertSeekBarRejectsDrag()
        screen().applyState(ready.copy(discPresent = false, hasDevice = true, albumName = ""))
        assertEquals(activity.getString(R.string.tray_empty_title), text(R.id.now_title))
        assertEquals("00:00", text(R.id.elapsed))
        assertEquals("00:00", text(R.id.duration))
        assertSeekBarRejectsDrag()
        screen().applyState(ready.copy(discPresent = false, hasDevice = false, albumName = ""))
        assertEquals("00:00", text(R.id.elapsed))
        assertSeekBarRejectsDrag()
        assertFalse(activity.findViewById<View>(R.id.btn_next).isEnabled)
        assertEquals(activity.getString(R.string.desc_read), activity.findViewById<View>(R.id.btn_tray).contentDescription)
    }
}
