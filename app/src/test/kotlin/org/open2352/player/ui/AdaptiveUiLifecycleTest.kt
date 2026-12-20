package org.open2352.player.ui

import android.view.View
import android.widget.EditText
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.open2352.player.R
import org.open2352.player.ui.editor.AlbumEditor
import org.open2352.player.ui.ripping.RipSettingsCard
import org.robolectric.*
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [MainActivityFixture.Engine::class, MainActivityFixture.Metadata::class, MainActivityFixture.Devices::class])
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
class AdaptiveUiLifecycleTest : MainActivityFixture() {
    @Test fun settingsRestorationIsOpaqueAndLaidOutBeforeFirstDrawWithoutPostedReveal() {
        launch(true); bind(); resize(400, 800)
        activity.findViewById<View>(R.id.btn_settings).performClick()
        val saved = android.os.Bundle()
        controller!!.saveInstanceState(saved)
        val retained = activity.onRetainNonConfigurationInstance()
        destroy()
        ThemeUtils.saveMode(RuntimeEnvironment.getApplication(), ThemeUtils.MODE_LIGHT)
        controller = Robolectric.buildActivity(MainActivity::class.java)
        Shadows.shadowOf(controller!!.get()).setLastNonConfigurationInstance(retained)
        controller!!.create(saved).start().resume(); activity = controller!!.get()
        // No looper idle may rescue a posted open after the first frame.
        resize(400, 800)
        val root = activity.findViewById<View>(R.id.screen)
        assertFalse("Restored frame must be drawable, not a blank gated frame", root.viewTreeObserver.dispatchOnPreDraw())
        val scrim = activity.findViewById<View>(R.id.about_scrim)
        val card = activity.findViewById<View>(R.id.about_card)
        assertEquals("Settings must exist in the very first frame", View.VISIBLE, scrim.visibility)
        assertEquals("Restoration must not start the entry fade", 1f, scrim.alpha, 0f)
        assertEquals(View.VISIBLE, card.visibility)
        assertTrue("First frame must contain measured and laid-out Settings", card.width > 0 && card.height > 0)
        assertNull(card.clipBounds)
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        root.viewTreeObserver.dispatchOnPreDraw()
        assertEquals("No delayed reveal may blank the restored surface", 1f, scrim.alpha, 0f)
        assertEquals(View.GONE, root.findViewWithTag<View>("settings-theme-menu").visibility)
    }

    @Test fun settingsDetailScrollAndBookDraftSurviveThemeRecreation() {
        launch(true); bind(); deliver(0, "Original"); resize(873, 903)
        val field = activity.findViewById<View>(R.id.screen).findViewWithTag<EditText>("composer")
        field.setText("Unsaved composer")
        activity.findViewById<View>(R.id.btn_settings).performClick()
        activity.findViewById<View>(R.id.about_btn_license).performClick()
        resize(873, 903)
        val detail = activity.findViewById<android.widget.ScrollView>(R.id.about_detail)
        detail.scrollTo(0, 120)
        assertEquals(120, detail.scrollY)
        val saved = android.os.Bundle(); controller!!.saveInstanceState(saved)
        val retained = activity.onRetainNonConfigurationInstance(); destroy()
        ThemeUtils.saveMode(RuntimeEnvironment.getApplication(), ThemeUtils.MODE_DARK)
        controller = Robolectric.buildActivity(MainActivity::class.java)
        Shadows.shadowOf(controller!!.get()).setLastNonConfigurationInstance(retained)
        controller!!.create(saved).start().resume(); activity = controller!!.get()
        resize(873, 903)
        activity.findViewById<View>(R.id.screen).viewTreeObserver.dispatchOnPreDraw()
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.about_detail).visibility)
        assertEquals(120, activity.findViewById<android.widget.ScrollView>(R.id.about_detail).scrollY)
        assertEquals("Unsaved composer", component<AlbumEditor>().captureDraft()!!.fields["composer"])
        assertEquals("", albumSession().composer)
        assertEquals(0, releases)
    }

    @Test fun ordinarySettingsClickStillUsesEntryAnimation() {
        launch(true); bind(); resize(400, 800)
        activity.findViewById<View>(R.id.btn_settings).performClick()
        assertEquals(0f, activity.findViewById<View>(R.id.about_scrim).alpha, 0f)
        assertEquals(View.INVISIBLE, activity.findViewById<View>(R.id.about_card).visibility)
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        resize(400, 800)
        activity.findViewById<View>(R.id.screen).viewTreeObserver.dispatchOnPreDraw()
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.about_card).visibility)
    }

    @Test fun residentRefreshKeepsDraftAcrossRotationAndMergesNewUntouchedFields() {
        launch(true); bind(); deliver(0, "Initial"); resize(873, 903)
        val editor = component<AlbumEditor>()
        assertNotNull(editor.captureDraft())
        click(R.id.edit_refresh)
        assertEquals(2, callbacks.size)
        activity.findViewById<View>(R.id.screen).findViewWithTag<EditText>("composer").setText("During refresh")
        recreate()
        callbacks[1].onResult(org.open2352.player.meta.AlbumMeta().also { it.album = "Updated"; it.year = "2026"; it.composer = "Remote" })
        val draft = component<AlbumEditor>().captureDraft()!!
        assertEquals("During refresh", draft.fields["composer"])
        assertEquals("Updated", draft.fields["title"])
        assertEquals("2026", draft.fields["year"])
        assertEquals(2, callbacks.size)
        assertTrue(activity.findViewById<View>(R.id.edit_refresh).isEnabled)
    }
    private fun recreate() {
        controller!!.pause().stop()
        val retained = activity.onRetainNonConfigurationInstance()
        controller!!.destroy(); controller = null
        controller = Robolectric.buildActivity(MainActivity::class.java)
        Shadows.shadowOf(controller!!.get()).setLastNonConfigurationInstance(retained)
        controller!!.create().start().resume(); activity = controller!!.get()
    }
    private inline fun <reified T> component(): T = MainActivity::class.java.declaredFields
        .first { it.type == T::class.java }.apply { isAccessible = true }.get(activity) as T
    private fun resize(w: Int, h: Int) {
        // Clock-driven traversals must retain the same viewport as manual layout.
        RuntimeEnvironment.setQualifiers("+w${w}dp-h${h + 50}dp")
        activity.window.setLayout(w, h + 50)
        @Suppress("DEPRECATION")
        activity.resources.updateConfiguration(android.content.res.Configuration(activity.resources.configuration).apply {
            screenWidthDp = (w / activity.resources.displayMetrics.density).toInt()
            screenHeightDp = (h / activity.resources.displayMetrics.density).toInt()
        }, activity.resources.displayMetrics)
        val root = activity.findViewById<View>(R.id.screen)
        // This helper supplies real measured window bounds; metrics boundary is covered separately.
        root.findViewById<org.open2352.player.ui.layout.AdaptivePlaybackLayout>(R.id.screen_body).windowLayoutController = null
        repeat(3) {
            root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, w, h)
        }
    }
    private fun disconnectBinding() {
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).boundServiceConnections.single()
            .onServiceDisconnected(android.content.ComponentName(activity, PlayerService::class.java))
    }
    private fun reconnectBinding() {
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).boundServiceConnections.single()
            .onServiceConnected(android.content.ComponentName(activity, PlayerService::class.java), service.onBind(android.content.Intent()))
    }
    @Test fun delayedSameDiscBindingRebuildsRowsBeforeTrackDraftAndKeepsMetadata() {
        toc = twoTrackDisc(); launch(true); bind(); deliver(0, "Retained metadata")
        val metadata = albumSession().meta
        component<AlbumEditor>().restoreDraft(AlbumEditor.Draft(true, 1,
            mapOf("title" to "Pending second track", "artist" to "Guest"), null, true), null)
        disconnectBinding(); recreate()
        assertEquals(0, list().adapter.count)
        reconnectBinding()
        assertEquals(2, list().adapter.count)
        val draft = component<AlbumEditor>().captureDraft()!!
        assertEquals(1, draft.index); assertEquals("Pending second track", draft.fields["title"])
        assertSame(metadata, albumSession().meta); assertEquals(1, callbacks.size)
    }
    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun delayedBindingReplaysSelectedRipFaceWithoutResettingProgress() {
        toc = twoTrackDisc(); launch(true); bind(); click(R.id.btn_rip)
        val before = component<org.open2352.player.ui.playback.PlaybackScreen>()
        before.rows[0].pick = false
        before.rows[1].pick = true
        disconnectBinding(); recreate(); reconnectBinding()
        val screen = component<org.open2352.player.ui.playback.PlaybackScreen>()
        assertEquals(listOf(false, true), screen.rows.map { it.pick })
        val button = activity.findViewById<PlayPauseButton>(R.id.btn_play)
        assertTrue(button.isRipMode())
        button.layout(0, 0, 180, 64)
        val bitmap = android.graphics.Bitmap.createBitmap(180, 64, android.graphics.Bitmap.Config.ARGB_8888)
        button.draw(android.graphics.Canvas(bitmap))
        assertEquals(screen.appearance.colors.accent, bitmap.getPixel(90, 5))
        bitmap.recycle()
        screen.progress(.42f, 42, 100)
        component<org.open2352.player.ui.ripping.RipCoordinator>().replayUi()
        assertEquals(.42f, activity.findViewById<BarView>(R.id.seek_bar).getFraction(), 0f)
    }

    @Test fun delayedBindingReplaysRipRowsAndDoesNotRebuildThemOnRepeatedBind() {
        toc = twoTrackDisc(); launch(true); bind(); click(R.id.btn_rip)
        val rows = component<org.open2352.player.ui.playback.PlaybackScreen>().rows
        rows[0].pick = true; rows[0].frac = 0.42f; rows[0].savedCodec = "FLAC"
        rows[1].pick = false
        disconnectBinding(); recreate(); reconnectBinding()
        val fresh = component<org.open2352.player.ui.playback.PlaybackScreen>().rows
        assertEquals(2, fresh.size)
        assertTrue(fresh[0].pick); assertFalse(fresh[1].pick)
        assertEquals(0.42f, fresh[0].frac, 0f); assertEquals("FLAC", fresh[0].savedCodec)
        val row = fresh[0]
        fresh[1].pick = true
        reconnectBinding()
        assertSame("same screen must not rebuild existing row projections", row, fresh[0])
        assertTrue(fresh[1].pick); assertEquals(0, ripStarts)
    }
    private fun coverResult() {
        MainActivity::class.java.getDeclaredMethod("onActivityResult", Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType, android.content.Intent::class.java).apply { isAccessible = true }
            .invoke(activity, MainActivity.REQ_COVER, android.app.Activity.RESULT_OK,
                android.content.Intent().setData(android.net.Uri.parse("content://missing-provider/early-cover")))
    }
    @Test fun pickerResultBeforeDelayedRebindWaitsForVerifiedEditor() {
        launch(true); bind(); component<AlbumEditor>().open(false, -1, null)
        activity.findViewById<View>(R.id.edit_cover).performClick()
        val request = component<AlbumEditor>().captureCoverRequest()!!
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).boundServiceConnections.single()
            .onServiceDisconnected(android.content.ComponentName(activity, PlayerService::class.java))
        recreate()
        coverResult()
        assertFalse("no import before disc verification", request.loading)
        assertNull(component<AlbumEditor>().captureCoverRequest())
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).boundServiceConnections.single()
            .onServiceConnected(android.content.ComponentName(activity, PlayerService::class.java), service.onBind(android.content.Intent()))
        assertSame(request, component<AlbumEditor>().captureCoverRequest())
        assertTrue("queued result must reach restored editor", request.loading)
        assertEquals("picker restoration also requires reconstructed disc rows", 1, list().adapter.count)
    }
    @Test fun busySameDiscKeepsDraftAndCoverUntilReadyState() {
        launch(true); bind(); component<AlbumEditor>().open(false, -1, null)
        activity.findViewById<View>(R.id.screen).findViewWithTag<EditText>("composer").setText("Waiting draft")
        activity.findViewById<View>(R.id.edit_cover).performClick()
        val request = component<AlbumEditor>().captureCoverRequest()!!
        state = org.open2352.player.engine.CdPlayer.STATE_READING_TOC
        recreate()
        assertNull("failed draft restore must not attach picker route", component<AlbumEditor>().captureCoverRequest())
        assertNull(component<AlbumEditor>().captureDraft())
        request.deliver(byteArrayOf(4, 5, 6))
        state = org.open2352.player.engine.CdPlayer.STATE_READY; service.onState(state)
        val draft = component<AlbumEditor>().captureDraft()!!
        assertEquals("Waiting draft", draft.fields["composer"])
        assertArrayEquals(byteArrayOf(4, 5, 6), draft.cover)
        assertEquals(0, ripStarts)
    }
    @Test @Config(shadows = [MainActivityFixture.Engine::class, MainActivityFixture.Metadata::class,
        MainActivityFixture.Devices::class, RevealsTest.RevealFactory::class])
    fun destroyedHostSuppressesOldRipCloseContinuation() {
        launch(true); bind(); resize(400, 800); click(R.id.btn_rip)
        val settings = component<RipSettingsCard>()
        var completions = 0
        settings.close(Runnable { completions++ })
        val close = RevealsTest.RevealFactory.animation!!; close.pause()
        recreate()
        close.end()
        assertEquals("old Activity callback must not run", 0, completions)
        assertEquals(0, ripStarts)
    }
    @Test @Config(shadows = [MainActivityFixture.Engine::class, MainActivityFixture.Metadata::class,
        MainActivityFixture.Devices::class, RevealsTest.RevealFactory::class])
    fun destroyedRipApplyCannotToastThroughReattachedCoordinator() {
        launch(true); bind(); resize(400, 800); click(R.id.btn_rip)
        activity.findViewById<View>(R.id.rip_apply).performClick()
        val close = RevealsTest.RevealFactory.animation!!; close.pause()
        recreate()
        val before = org.robolectric.shadows.ShadowToast.shownToastCount()
        close.end()
        assertEquals(before, org.robolectric.shadows.ShadowToast.shownToastCount())
        assertEquals(0, ripStarts)
    }
    @Test fun albumDraftSurvivesRecreationWithoutCommitting() {
        launch(true); bind(); deliver(0, "Original")
        component<AlbumEditor>().open(false, -1, null)
        activity.findViewById<View>(R.id.screen).findViewWithTag<EditText>("composer").setText("Unsaved composer")
        recreate()
        assertEquals("Unsaved composer", component<AlbumEditor>().captureDraft()?.fields?.get("composer"))
        assertEquals("", albumSession().composer)
        assertEquals(0, ripStarts); assertEquals(1, connects)
    }
    @Test fun trackDraftKeepsItsTargetAndCoverBytesRemainOutsideBundle() {
        toc = twoTrackDisc(); launch(true); bind()
        component<AlbumEditor>().restoreDraft(AlbumEditor.Draft(true, 1, mapOf("title" to "Unsaved track", "artist" to "Guest"), null, true), null)
        recreate()
        val draft = component<AlbumEditor>().captureDraft()!!
        assertTrue(draft.track); assertEquals(1, draft.index)
        assertEquals("Unsaved track", draft.fields["title"]); assertEquals("Guest", draft.fields["artist"])
    }
    @Test fun ripDraftSurvivesWithoutStartingOrCommitting() {
        launch(true); bind()
        val options = org.open2352.player.ui.ripping.RipOptions(speed = 24, format = "FLAC", compression = 8)
        click(R.id.btn_rip)
        component<RipSettingsCard>().restoreDraft(options, null)
        recreate()
        assertEquals(options, component<RipSettingsCard>().captureDraft())
        assertEquals(0, ripStarts); assertEquals(0, ripCancels)
    }
    @Test fun staleDiscRejectsDraftWithExistingChangedDiscMessage() {
        launch(true); bind(); component<AlbumEditor>().open(false, -1, null)
        toc = disc(); recreate()
        assertNull(component<AlbumEditor>().captureDraft())
        assertEquals(activity.getString(R.string.toast_cover_disc_changed), org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
    }
    @Test fun coverPickerAndInFlightImportRouteToNewEditorOnly() {
        launch(true); bind(); component<AlbumEditor>().open(false, -1, null)
        activity.findViewById<View>(R.id.edit_cover).performClick()
        val old = component<AlbumEditor>()
        val request = old.captureCoverRequest()!!
        recreate()
        val fresh = component<AlbumEditor>()
        assertSame(request, fresh.captureCoverRequest())
        // Complete an import during the detached gap/new-owner period, without image native decoding.
        request.deliver(byteArrayOf(7, 8, 9))
        assertArrayEquals(byteArrayOf(7, 8, 9), fresh.captureDraft()!!.cover)
        assertNull(old.captureDraft()!!.cover)
        assertNull(albumSession().customCover)
    }
    @Test fun pickerResultAfterRecreationStartsImportForRestoredSession() {
        launch(true); bind(); component<AlbumEditor>().open(false, -1, null)
        activity.findViewById<View>(R.id.edit_cover).performClick()
        val old = component<AlbumEditor>(); val request = old.captureCoverRequest()!!
        recreate()
        val result = android.content.Intent().setData(android.net.Uri.parse("content://missing-provider/cover"))
        old.onCoverResult(android.app.Activity.RESULT_OK, result)
        assertFalse("destroyed editor cannot launch import", request.loading)
        MainActivity::class.java.getDeclaredMethod("onActivityResult", Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType, android.content.Intent::class.java).apply { isAccessible = true }
            .invoke(activity, MainActivity.REQ_COVER, android.app.Activity.RESULT_OK, result)
        assertTrue("new Activity routes the picker response to the restored session", request.loading)
        assertFalse(activity.findViewById<View>(R.id.edit_save).isEnabled)
    }
    @Test fun coverCompletionAfterSwapCannotModifyReplacementDraft() {
        launch(true); bind(); component<AlbumEditor>().open(false, -1, null)
        activity.findViewById<View>(R.id.edit_cover).performClick()
        val request = component<AlbumEditor>().captureCoverRequest()!!
        toc = disc(); recreate()
        component<AlbumEditor>().open(false, -1, null)
        request.deliver(byteArrayOf(1, 2))
        assertNull(component<AlbumEditor>().captureDraft()!!.cover)
    }
    @Test fun scrollRestoresAfterServiceRowsReplayed() {
        val descriptors = mutableListOf<Byte>(0, 0, 1, 30)
        for (i in 1..31) {
            val lba = (i - 1) * 10000
            descriptors.addAll(listOf(0, 0, (if (i == 31) 0xaa else i).toByte(), 0,
                (lba shr 24).toByte(), (lba shr 16).toByte(), (lba shr 8).toByte(), lba.toByte()))
        }
        val length = descriptors.size - 2
        descriptors[0] = (length shr 8).toByte(); descriptors[1] = length.toByte()
        toc = org.open2352.player.scsi.Toc.parse(descriptors.toByteArray())
        launch(true); bind(); resize(400, 800)
        list().setSelectionFromTop(15, -12); resize(400, 800)
        val position = list().firstVisiblePosition; val top = list().getChildAt(0).top
        assertTrue(position > 0)
        disconnectBinding(); recreate(); reconnectBinding(); resize(400, 800)
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle(); resize(400, 800)
        assertEquals(30, list().adapter.count)
        assertEquals(position, list().firstVisiblePosition)
        assertEquals(top, list().getChildAt(0).top)
    }
    @Test fun ripDraftFromPreviousDiscIsRejectedEvenIfSwapArrivedBeforeRecreation() {
        launch(true); bind(); click(R.id.btn_rip)
        assertNotNull(component<RipSettingsCard>().captureDraft())
        toc = disc(); service.onTrackList(toc)
        recreate()
        assertNull(component<RipSettingsCard>().captureDraft())
    }
    private fun backKey() {
        activity.dispatchKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_BACK))
        activity.dispatchKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_BACK))
    }
    @Test @Config(sdk = [21, 28])
    fun nativeBackCancelsExplicitBookEditorButDoesNotCancelPassiveAlbum() {
        launch(true); bind(); resize(873, 903)
        component<AlbumEditor>().open(false, -1, null)
        activity.findViewById<View>(R.id.screen).findViewWithTag<EditText>("composer").setText("Discard me")
        backKey()
        assertFalse("Back must cancel explicit resident before Activity", activity.isFinishing)
        assertFalse(component<org.open2352.player.ui.playback.PlaybackScreen>().cardHost.capturePresentation().explicit)
        assertEquals("", albumSession().composer)
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        backKey()
        assertTrue("passive resident is not a modal Back trap", activity.isFinishing)
    }
    @Test fun nativeBackDismissesDropdownThenUsesRipCancelSemantics() {
        launch(true); bind(); resize(873, 903); click(R.id.btn_rip)
        activity.findViewById<View>(R.id.spin_format_btn).performClick()
        backKey()
        assertFalse(activity.isFinishing)
        assertNotNull("first Back must not cancel settings", component<RipSettingsCard>().captureDraft())
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(1))
        assertEquals(View.GONE, activity.findViewById<View>(R.id.rip_menu).visibility)
        resize(873, 903)
        assertEquals(org.open2352.player.ui.layout.AdaptiveLayoutPolicy.Mode.BOOK,
            activity.findViewById<org.open2352.player.ui.layout.AdaptivePlaybackLayout>(R.id.screen_body).paneLayout.mode)
        backKey()
        assertFalse(activity.isFinishing)
        assertNull(component<RipSettingsCard>().captureDraft())
        assertFalse("cancel initial settings exits rip mode", component<org.open2352.player.ui.ripping.RipCoordinator>().ripMode)
        assertEquals(0, ripStarts)
    }
    @Test @Config(sdk = [35])
    fun currentPlatformCallbackYieldsToImeThenCancelsResident() {
        org.robolectric.util.ReflectionHelpers.callStaticMethod<Void>(org.robolectric.shadows.ShadowWindowOnBackInvokedDispatcher::class.java,
            "setEnablePredictiveBack", org.robolectric.util.ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType, true))
        // Robolectric's package parser omits this newer manifest flag; supply only that OS boundary.
        val appInfo = RuntimeEnvironment.getApplication().applicationInfo
        appInfo.javaClass.getMethod("setEnableOnBackInvokedCallback", Boolean::class.javaPrimitiveType).invoke(appInfo, true)
        launch(true); bind(); resize(873, 903)
        component<AlbumEditor>().open(false, -1, null)
        val proxy = activity.onBackInvokedDispatcher
        val dispatcher = proxy.javaClass.getDeclaredField("mActualDispatcher").apply { isAccessible = true }.get(proxy)
        fun top() = dispatcher.javaClass.getMethod("getTopCallback").invoke(dispatcher) as android.window.OnBackInvokedCallback
        val formCallback = top()
        assertSame("Activity callback must actually be registered", MainActivity::class.java.getDeclaredField("platformBack").apply { isAccessible = true }.get(activity), formCallback)
        var imeBacks = 0
        val ime = android.window.OnBackInvokedCallback { imeBacks++ }
        // Android's IME dispatcher uses DEFAULT + 1, ahead of application DEFAULT.
        dispatcher.javaClass.getMethod("registerOnBackInvokedCallbackUnchecked", android.window.OnBackInvokedCallback::class.java, Int::class.javaPrimitiveType)
            .invoke(dispatcher, ime, 1)
        top().onBackInvoked()
        assertEquals(1, imeBacks)
        assertTrue(component<org.open2352.player.ui.playback.PlaybackScreen>().cardHost.capturePresentation().explicit)
        (dispatcher as android.window.OnBackInvokedDispatcher).unregisterOnBackInvokedCallback(ime)
        assertSame(formCallback, top())
        top().onBackInvoked()
        assertFalse(activity.isFinishing)
        assertFalse(component<org.open2352.player.ui.playback.PlaybackScreen>().cardHost.capturePresentation().explicit)
    }

    private fun tapSettingsFromRoot() {
        val root = activity.findViewById<View>(R.id.screen)
        val settings = activity.findViewById<View>(R.id.btn_settings)
        val settingsAt = IntArray(2); settings.getLocationOnScreen(settingsAt)
        val rootAt = IntArray(2); root.getLocationOnScreen(rootAt)
        val x = settingsAt[0] - rootAt[0] + settings.width / 2f
        val y = settingsAt[1] - rootAt[1] + settings.height / 2f
        val start = android.os.SystemClock.uptimeMillis()
        fun dispatch(action: Int) {
            val event = android.view.MotionEvent.obtain(start, android.os.SystemClock.uptimeMillis(), action, x, y, 0)
            try { assertTrue("action=$action point=$x,$y settings=${settings.width}x${settings.height} at=${settingsAt.toList()} root=${root.width}x${root.height}", root.dispatchTouchEvent(event)) } finally { event.recycle() }
        }
        dispatch(android.view.MotionEvent.ACTION_DOWN)
        assertEquals("settings opens on release, not DOWN", View.GONE, activity.findViewById<View>(R.id.about_scrim).visibility)
        dispatch(android.view.MotionEvent.ACTION_UP)
        // View posts performClick after UP; scrolling ancestors can also defer pressed state.
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals("root-dispatched tap must reach settings through the resident host", View.VISIBLE,
            activity.findViewById<View>(R.id.about_scrim).visibility)
    }

    private fun assertAboutPlayerBounds(width: Int, height: Int, split: Int) {
        resize(width, height)
        activity.findViewById<View>(R.id.screen).viewTreeObserver.dispatchOnPreDraw()
        resize(width, height)
        val scrim = activity.findViewById<View>(R.id.about_scrim)
        val card = activity.findViewById<View>(R.id.about_card)
        val body = activity.findViewById<View>(R.id.screen_body)
        val bodyAt = IntArray(2); body.getLocationOnScreen(bodyAt)
        val scrimAt = IntArray(2); scrim.getLocationOnScreen(scrimAt)
        val cardAt = IntArray(2); card.getLocationOnScreen(cardAt)
        assertEquals("About dimming starts at player split", bodyAt[0] + split, scrimAt[0])
        assertEquals("About never dims track pane", width - split, scrim.width)
        assertEquals("existing player element left inset", bodyAt[0] + split + 28, cardAt[0])
        assertEquals("existing player element right inset", bodyAt[0] + width - 28, cardAt[0] + card.width)
        val title = activity.findViewById<View>(R.id.app_title)
        val header = title.parent as View
        val headerAt = IntArray(2); header.getLocationOnScreen(headerAt)
        assertEquals("same left margin as player header elements", headerAt[0] + header.paddingLeft, cardAt[0])
        assertEquals("same right margin as player header elements", headerAt[0] + header.width - header.paddingRight, cardAt[0] + card.width)
        assertNotNull(card.findViewById<View>(R.id.about_btn_third))
    }

    @Test fun settingsRootTapOpensAboutInWidePlayerPane() {
        launch(true); bind(); resize(990, 640)
        tapSettingsFromRoot()
        assertAboutPlayerBounds(990, 640, 446)
    }

    @Test fun settingsRootTapPassesEmptyResidentHostAbovePassiveAlbum() {
        launch(true); bind(); resize(873, 903)
        tapSettingsFromRoot()
        assertAboutPlayerBounds(873, 903, 393)
    }

    @Test fun settingsRootTapOpensAboutOverResidentDraftAndBackKeepsDraft() {
        launch(true); bind(); resize(873, 903)
        val editor = component<AlbumEditor>()
        editor.open(false, -1, activity.findViewById(R.id.btn_edit_album))
        resize(873, 903)
        activity.findViewById<View>(R.id.screen).findViewWithTag<EditText>("composer").setText("Unsaved composer")
        val draft = editor.captureDraft()!!
        tapSettingsFromRoot()
        assertAboutPlayerBounds(873, 903, 393)
        val about = component<org.open2352.player.ui.about.AboutCard>()
        about.javaClass.getDeclaredField("openedAt").apply { isAccessible = true }.setLong(about, 0)
        click(R.id.about_btn_license)
        activity.onBackPressed()
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.about_home).visibility)
        assertEquals("About Back must not cancel the resident editor", draft.fields, editor.captureDraft()!!.fields)
        assertAboutPlayerBounds(990, 640, 446)
        assertAboutPlayerBounds(400, 800, 0)
        assertAboutPlayerBounds(873, 903, 393)
        assertEquals(draft.fields, editor.captureDraft()!!.fields)
    }

    @Test fun settingsRootTapAfterDropdownDismissalKeepsResidentRipDraft() {
        launch(true); bind(); resize(873, 903)
        val settings = component<RipSettingsCard>()
        settings.open(activity.findViewById(R.id.btn_rip)); resize(873, 903)
        click(R.id.spin_format_btn)
        activity.findViewById<View>(R.id.screen).viewTreeObserver.dispatchOnPreDraw()
        activity.findViewById<android.widget.LinearLayout>(R.id.rip_menu_items).getChildAt(0).performClick()
        val selector = settings.javaClass.getDeclaredField("selectorMenu").apply { isAccessible = true }.get(settings)
        (selector.javaClass.getDeclaredField("animator").apply { isAccessible = true }.get(selector) as? android.animation.ValueAnimator)?.end()
        assertEquals(View.GONE, activity.findViewById<View>(R.id.rip_menu).visibility)
        val draft = settings.captureDraft()!!
        tapSettingsFromRoot()
        assertAboutPlayerBounds(873, 903, 393)
        assertEquals(draft, settings.captureDraft())
        activity.onBackPressed() // Opening guard consumes Back before resident cancel.
        assertEquals(draft, settings.captureDraft())
        assertEquals(0, ripStarts)
    }

    @Test fun bookThemeRecreationKeepsSettingsAboveUncommittedResidentDraft() {
        launch(true); bind(); deliver(0, "Original album"); resize(873, 903)
        component<AlbumEditor>().open(false, -1, activity.findViewById(R.id.btn_edit_album))
        resize(873, 903)
        activity.findViewById<View>(R.id.screen).findViewWithTag<EditText>("composer").setText("Unsaved composer")
        val draft = component<AlbumEditor>().captureDraft()!!
        val engine = service.getPlayer()
        tapSettingsFromRoot()
        assertAboutPlayerBounds(873, 903, 393)
        val previous = activity
        activity.findViewById<View>(R.id.settings_theme).performClick()
        val themeMenu = activity.findViewById<View>(R.id.screen).findViewWithTag<android.widget.ScrollView>("settings-theme-menu")
        (themeMenu.getChildAt(0) as android.widget.LinearLayout).getChildAt(0).performClick()
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        activity = controller!!.get()
        assertNotSame(previous, activity)
        resize(873, 903)
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(ThemeUtils.MODE_LIGHT, ThemeUtils.loadMode(activity))
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.about_scrim).visibility)
        assertAboutPlayerBounds(873, 903, 393)
        val restored = component<AlbumEditor>()
        assertEquals(draft.fields, restored.captureDraft()!!.fields)
        assertEquals("", albumSession().composer)
        assertSame(engine, service.getPlayer())
        assertEquals(0, releases); assertEquals(0, ripStarts)
        val about = component<org.open2352.player.ui.about.AboutCard>()
        about.javaClass.getDeclaredField("openedAt").apply { isAccessible = true }.setLong(about, 0)
        backKey()
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(1))
        assertEquals(View.GONE, activity.findViewById<View>(R.id.about_scrim).visibility)
        assertFalse(activity.isFinishing)
        assertEquals(draft.fields, restored.captureDraft()!!.fields)
    }

    @Test fun genuineModalStillBlocksSettingsEntry() {
        launch(true); bind(); resize(990, 640)
        component<AlbumEditor>().open(false, -1, activity.findViewById(R.id.btn_edit_album))
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.edit_scrim).visibility)
        activity.findViewById<View>(R.id.btn_settings).performClick()
        assertEquals(View.GONE, activity.findViewById<View>(R.id.about_scrim).visibility)
    }

    @Test fun nativeBackUsesAboutPageOwnerAndOpeningGuard() {
        launch(true); bind(); resize(400, 800)
        tapSettingsFromRoot()
        val about = component<org.open2352.player.ui.about.AboutCard>()
        backKey()
        assertFalse(activity.isFinishing)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.about_scrim).visibility)
        about.javaClass.getDeclaredField("openedAt").apply { isAccessible = true }.setLong(about, 0)
        activity.findViewById<View>(R.id.about_btn_license).performClick()
        assertTrue(activity.findViewById<android.widget.TextView>(R.id.about_detail_legal).text.length > 1000)
        backKey()
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.about_home).visibility)
        assertFalse(activity.isFinishing)
    }

    @Test fun focusedFieldAndSelectionSurviveRecreationWithoutCommit() {
        launch(true); bind(); resize(873, 903)
        component<AlbumEditor>().open(false, -1, null)
        val field = activity.findViewById<View>(R.id.screen).findViewWithTag<EditText>("composer")
        resize(873, 903)
        field.setText("Pending composer"); assertTrue(field.requestFocus()); field.setSelection(2, 7)
        assertEquals("composer", component<AlbumEditor>().captureDraft()!!.focusedField)
        disconnectBinding()
        recreate(); controller!!.visible(); resize(873, 903); reconnectBinding()
        val restored = activity.findViewById<View>(R.id.screen).findViewWithTag<EditText>("composer")
        assertTrue("same field regains focus", restored.hasFocus())
        assertEquals(2, restored.selectionStart); assertEquals(7, restored.selectionEnd)
        assertEquals("", albumSession().composer)
    }

    private fun modalRecreationRestoresFocus(width: Int, height: Int) {
        launch(true); bind(); resize(873, 903)
        component<AlbumEditor>().open(false, -1, null)
        resize(873, 903)
        val field = activity.findViewById<View>(R.id.screen).findViewWithTag<EditText>("composer")
        field.setText("Modal pending composer"); assertTrue(field.requestFocus()); field.setSelection(3, 9)
        disconnectBinding()
        recreate(); controller!!.visible(); resize(width, height)
        reconnectBinding()
        val root = activity.findViewById<View>(R.id.screen)
        val restored = root.findViewWithTag<EditText>("composer")
        val surface = activity.findViewById<View>(R.id.edit_card).parent as View
        // Execute only CardHost's posted positioning task, not an unrelated window traversal.
        val looper = Shadows.shadowOf(android.os.Looper.getMainLooper())
        var positioned = false
        surface.post { positioned = true }
        var tasks = 0
        while (!positioned && tasks++ < 20) looper.runOneTask()
        assertTrue("CardHost positioning post ran", positioned)
        surface.measure(View.MeasureSpec.makeMeasureSpec(surface.layoutParams.width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(surface.layoutParams.height, View.MeasureSpec.EXACTLY))
        surface.layout(0, 0, surface.measuredWidth, surface.measuredHeight)
        assertEquals("restoration must still await reveal", View.INVISIBLE, surface.visibility)
        var layouts = 0
        restored.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> layouts++ }
        // Drive the real CardHost pre-draw/reveal boundary; no layout after it may rescue focus.
        root.viewTreeObserver.dispatchOnPreDraw()
        assertEquals(View.VISIBLE, surface.visibility)
        assertTrue("modal field regains focus at shown callback: shown=${restored.isShown}, size=${restored.width}x${restored.height}, selection=${restored.selectionStart}, focus=${root.findFocus()?.tag}, mode=${root.findViewById<org.open2352.player.ui.layout.AdaptivePlaybackLayout>(R.id.screen_body).paneLayout.mode}", restored.hasFocus())
        assertEquals(3, restored.selectionStart); assertEquals(9, restored.selectionEnd)
        assertEquals("no incidental layout after reveal", 0, layouts)
        assertEquals("", albumSession().composer)
    }
    @Test fun compactModalRecreationRestoresFocusAtRevealWithoutAnotherLayout() = modalRecreationRestoresFocus(400, 800)
    @Test fun wideModalRecreationRestoresFocusAtRevealWithoutAnotherLayout() = modalRecreationRestoresFocus(990, 640)

    @Test fun pendingModalFocusDoesNotOverrideReplacementSession() {
        launch(true); bind(); resize(400, 800)
        val editor = component<AlbumEditor>()
        assertTrue(editor.restoreDraft(AlbumEditor.Draft(false, -1, mapOf("composer" to "Old draft"), null, true,
            "composer", 1, 4), null))
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        resize(400, 800)
        editor.open(false, -1, null)
        val replacement = activity.findViewById<View>(R.id.screen).findViewWithTag<EditText>("title")
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        resize(400, 800)
        activity.findViewById<View>(R.id.screen).viewTreeObserver.dispatchOnPreDraw()
        replacement.requestFocus(); replacement.setSelection(0)
        activity.findViewById<View>(R.id.screen).viewTreeObserver.dispatchOnPreDraw()
        assertTrue(replacement.hasFocus())
        assertEquals(0, replacement.selectionStart)
        assertEquals("", editor.captureDraft()!!.fields["composer"])
    }
    @Test fun pendingModalFocusCannotRunAfterEditorDestroyed() {
        launch(true); bind(); resize(400, 800)
        val editor = component<AlbumEditor>()
        assertTrue(editor.restoreDraft(AlbumEditor.Draft(false, -1, mapOf("composer" to "Old draft"), null, true,
            "composer", 1, 4), null))
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        resize(400, 800)
        val root = activity.findViewById<View>(R.id.screen)
        val field = root.findViewWithTag<EditText>("composer")
        editor.onDestroyed()
        root.viewTreeObserver.dispatchOnPreDraw()
        assertFalse("destroyed editor cannot reclaim focus", field.hasFocus())
    }

    @Test fun expandedPassiveBookRestoresWithoutBecomingCompactModal() {
        launch(true); bind(); resize(873, 903)
        val host = component<org.open2352.player.ui.playback.PlaybackScreen>().cardHost
        host.restoreExpansion(true)
        recreate(); resize(873, 903)
        val restored = component<org.open2352.player.ui.playback.PlaybackScreen>().cardHost
        assertTrue(restored.capturePresentation().expanded)
        assertFalse(restored.capturePresentation().explicit)
        resize(400, 800)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.edit_scrim).visibility)
    }
}
