package org.open2352.player.ui

import android.app.Activity
import android.content.*
import android.os.*
import android.view.View
import android.view.inputmethod.InputMethodManager
import org.open2352.player.R
import org.open2352.player.engine.CdPlayer
import org.open2352.player.meta.AlbumMeta
import org.open2352.player.meta.MetaProvider
import org.open2352.player.ui.about.AboutCard
import org.open2352.player.ui.album.DiscAlbumSession
import org.open2352.player.ui.appearance.ScreenAppearance
import org.open2352.player.ui.connection.PlaybackServiceBinding
import org.open2352.player.ui.connection.UsbConnectionCoordinator
import org.open2352.player.ui.editor.AlbumEditor
import org.open2352.player.ui.playback.PlaybackActions
import org.open2352.player.ui.playback.PlaybackScreen
import org.open2352.player.ui.ripping.*

/** Platform lifecycle/results, retained album identity, theme setting and component assembly. */
open class MainActivity : Activity() {
    private var albumSession = DiscAlbumSession()
    private class Session(val album: DiscAlbumSession, val playback: PlaybackServiceBinding,
        val rip: RipCoordinator, val ui: AdaptiveUiState)
    private var pendingUi: AdaptiveUiState? = null
    private var ripDraftToc: org.open2352.player.scsi.Toc? = null
    private var replayingBoundUi = false
    private var retainedForRecreation = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var playback: PlaybackServiceBinding
    private lateinit var usbConnection: UsbConnectionCoordinator
    private lateinit var screen: PlaybackScreen
    private lateinit var actions: PlaybackActions
    private lateinit var ripCoordinator: RipCoordinator
    private lateinit var ripSettings: RipSettingsCard
    private lateinit var editor: AlbumEditor
    private lateinit var metadataLookup: DiscAlbumSession.Lookup
    private lateinit var metadataFeedback: org.open2352.player.ui.album.MetadataFeedback
    private fun metadataChanged() {
        if (::editor.isInitialized) editor.metadataChanged()
        actions.metadataChanged()
    }
    private lateinit var about: AboutCard
    private var themeMode: String? = null
    private var activityVisible = false
    private var activityDestroyed = false
    // Activity-local intent: never retain an unstarted battery request across recreation.
    private class BatteryStart(val toc: org.open2352.player.scsi.Toc?,
        val drive: org.open2352.player.scsi.Drive?, val generation: Long?,
        val options: RipOptions, val rows: List<TrackAdapter.Row>, val picks: List<Boolean>)
    private var batteryRequest: BatteryStart? = null
    private var batteryResultReady = false
    private var batteryAcknowledged: BatteryStart? = null
    private var platformBack: android.window.OnBackInvokedCallback? = null

    /** Activity receives legacy Back only after pre-IME dispatch. The default-priority
     * modern callback likewise leaves the system IME callback ahead of form navigation. */
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        // About can float above a resident draft; Back belongs to the topmost modal first.
        if (about.handleBack() || ripSettings.handleBack() || editor.handleBack()) return
        if (Build.VERSION.SDK_INT >= 33) finishAfterTransition() else super.onBackPressed()
    }
    override fun onRetainNonConfigurationInstance(): Any {
        retainedForRecreation = true
        val list = findViewById<android.widget.ListView>(R.id.track_list)
        val draft = editor.captureDraft()
        val ripDraft = ripSettings.captureDraft()
        val ui = pendingUi ?: AdaptiveUiState(when {
            draft != null -> editor.draftToc()
            ripDraft != null -> ripDraftToc
            else -> albumSession.toc
        }, draft, editor.captureCoverRequest(), ripDraft,
            screen.cardHost.capturePresentation(), list.firstVisiblePosition, list.getChildAt(0)?.top ?: 0)
        return Session(albumSession, playback, ripCoordinator, ui)
    }

    protected override fun onCreate(savedInstanceState: Bundle?) {
        themeMode = ThemeUtils.loadMode(this)
        val lightTheme = ThemeUtils.isLight(this, themeMode)
        setTheme(if (lightTheme) R.style.Theme_Open2352_Light else R.style.Theme_Open2352)
        super.onCreate(savedInstanceState)
        // #region agent log (field diagnostics session start)
        org.open2352.player.diag.DiagLog.init(applicationContext)
        // #endregion
        val retained = lastNonConfigurationInstance as? Session
        pendingUi = retained?.ui
        if (retained != null) albumSession = retained.album
        else albumSession.initialize(lastNonConfigurationInstance)
        setContentView(R.layout.activity_main)
        ScreenAppearance.applySystemBars(this, lightTheme, window)
        findViewById<org.open2352.player.ui.layout.AdaptivePlaybackLayout>(R.id.screen_body)
            .windowLayoutController = org.open2352.player.ui.layout.WindowLayoutController(this)
        val prefs = getSharedPreferences("open2352", Context.MODE_PRIVATE)
        val provider = MetaProvider(applicationContext)
        metadataLookup = object : DiscAlbumSession.Lookup {
            override fun lookup(toc: org.open2352.player.scsi.Toc?, result: (AlbumMeta?) -> Unit) {
                provider.lookupAsync(toc, object : MetaProvider.Callback {
                    override fun onResult(meta: AlbumMeta?) = result(meta)
                    override fun onError(message: String?) = result(null)
                })
            }
            override fun lookupReport(toc: org.open2352.player.scsi.Toc?, bypassCache: Boolean,
                result: (org.open2352.player.meta.MetadataResult) -> Unit) {
                if (toc != null) provider.lookupReportAsync(toc, bypassCache, result)
            }
        }
        Fonts.init(this)
        screen = PlaybackScreen(this, findViewById(R.id.screen), lightTheme, mainHandler) {
            val playbackReady = (retained == null && albumSession.retainedAlbum == null) || playback.bound
            playbackReady && about.prepareRestoredFrame()
        }
        // The listener is installed by bind delivery, after this synchronous assembly completes.
        playback = retained?.playback ?: PlaybackServiceBinding(applicationContext, { actions }, {})
        playback.attachObserver(this, { actions }) {
            replayingBoundUi = true
            try {
                playback.ownRip(ripCoordinator)
                usbConnection.onPlaybackBound()
                actions.refreshFromService()
                ripCoordinator.replayUi()
            } finally { replayingBoundUi = false }
            restoreAdaptiveUi()
        }
        actions = PlaybackActions(
            context = this,
            prefs = prefs,
            playback = playback,
            album = albumSession,
            screen = screen,
            handler = mainHandler,
            lookup = metadataLookup,
            scanDevices = { usbConnection.scanDevices() },
            hasDevice = { usbConnection.hasDevice }
        )
        usbConnection = UsbConnectionCoordinator(
            context = this,
            playback = playback,
            applyPlayMode = actions::applyPlayModeToPlayer,
            refreshPlayback = actions::refreshFromService,
            connecting = actions::connectingChanged,
            cancelRip = {
                clearBatteryRequest()
                ripCoordinator.cancelSession()
            },
            detached = actions::deviceDetached,
            toast = screen::toast
        )
        screen.bind(actions, ::refreshCardAccents)
        if (retained != null) ripCoordinator = retained.rip
        setupRipDialog(retained != null)
        setupEditDialog()
        metadataFeedback = org.open2352.player.ui.album.MetadataFeedback(this, albumSession, screen::toast) {
            startActivityForResult(it, REQ_METADATA_LOG)
        }
        albumSession.lookupObserver = {
            editor.refreshLookupState()
            metadataFeedback.render()
        }
        actions.metadataUpdated = ::metadataChanged
        actions.attach(ripCoordinator, object : PlaybackActions.Cards {
            override fun edit(track: Boolean, index: Int, anchor: View?) = editor.open(track, index, anchor)
            override fun closeEditor() = editor.closeIfVisible()
            override fun returnToAlbumAfterRip() {
                ripSettings.close(Runnable { editor.openAfterRipStop() })
            }
            override fun openRipSettings(anchor: View?) {
                clearBatteryRequest()
                ripDraftToc = albumSession.toc
                ripSettings.open(anchor)
            }
        })
        val outputAccess = RipOutputAccess(
            context = this,
            prefs = prefs,
            albumSession = albumSession,
            ripMode = { ripCoordinator.ripMode },
            launchFolder = { folderIntent ->
                startActivityForResult(folderIntent, REQ_COVER_FOLDER)
            },
            requestStorage = {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    requestPermissions(arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE), REQ_STORAGE)
                }
            },
            toast = screen::toast,
            resumeBegin = ripCoordinator::continueBegin,
            resumeStart = ripCoordinator::startWithDelay
        )
        ripCoordinator.attachOutputAccess(outputAccess)
        about = AboutCard(
            context = this,
            host = screen.cardHost,
            scrim = findViewById(R.id.about_scrim),
            card = findViewById(R.id.about_card),
            handler = mainHandler,
            // A resident draft is not a modal: opening About neither closes nor commits it.
            blocked = { screen.ripScrim.visibility == View.VISIBLE || screen.editScrim.visibility == View.VISIBLE },
            wordmark = { screen.appearance.wordmark() }
        )
        about.bindSettings(findViewById(R.id.btn_settings), ::selectTheme)
        // #region agent log (field diagnostics export entry)
        findViewById<android.widget.TextView>(R.id.settings_diag_export).apply {
            text = "导出诊断日志 · ${org.open2352.player.diag.DiagLog.sessionId}"
            setOnClickListener { exportDiagnostics() }
        }
        // #endregion
        val settingsState = savedInstanceState?.getBundle("settings_state")
            ?: if (savedInstanceState?.getBoolean("settings_visible") == true) Bundle() else null
        settingsState?.let { about.restore(it, findViewById(R.id.btn_settings)) }
        if (Build.VERSION.SDK_INT >= 33) {
            platformBack = android.window.OnBackInvokedCallback { onBackPressed() }.also {
                onBackInvokedDispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, it)
            }
        }
        actions.paintPlayMode()
        screen.paintWordmark(albumSession.albumName())
        screen.appearance.paintPlayIconColor()
        screen.appearance.applyLightShadows()
        screen.syncAccentColors()
        screen.resetMetaViews()
        albumSession.observeMetadata(::metadataChanged)
        if (playback.bound) {
            actions.restoreAlbumViews()
            playback.replayBound()
        } else actions.applyState(CdPlayer.STATE_IDLE)
        usbConnection.registerReceivers()
        playback.startAndBind()
        usbConnection.handleIntent(intent)
        usbConnection.scanDevices()
        actions.stateApplied = ::restoreAdaptiveUi
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED &&
            savedInstanceState == null) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATIONS)
        }
    }

    /** Consume after service identity and row/rip replay, never before an empty adapter rebuild. */
    private fun restoreAdaptiveUi() {
        if (activityDestroyed || replayingBoundUi || !playback.bound) return
        val state = pendingUi ?: return
        val current = playback.toc()
        if (current == null || current !== state.toc || !albumSession.discPresent ||
            playback.state() == CdPlayer.STATE_NO_DISC) {
            pendingUi = null
            state.coverResult = null
            state.coverRequest?.observer = null
            if (state.editor != null || state.rip != null) screen.toast(getString(R.string.toast_cover_disc_changed))
            return
        }
        if (actions.busy()) return
        when (state.presentation.cardId) {
            R.id.edit_card -> state.editor?.let {
                // Passive BOOK content is rebuilt by the host; never float it on the outer screen.
                if (it.explicit) {
                    if (!editor.restoreDraft(it, findViewById(if (it.track) R.id.track_list else R.id.btn_edit_album))) return
                    editor.restoreCoverRequest(state.coverRequest)
                    state.coverResult?.let { result -> editor.onCoverResult(result.first, result.second) }
                }
            }
            R.id.rip_card -> state.rip?.let {
                ripDraftToc = current
                ripSettings.restoreDraft(it, findViewById(R.id.btn_rip))
            }
        }
        pendingUi = null
        state.coverResult = null
        screen.cardHost.restorePresentation(state.presentation)
        val list = findViewById<android.widget.ListView>(R.id.track_list)
        list.setSelectionFromTop(state.firstRow, state.rowTop)
        list.post {
            if (!activityDestroyed && albumSession.discPresent && albumSession.toc === state.toc) {
                list.setSelectionFromTop(state.firstRow, state.rowTop)
            }
        }
    }

    private fun setupRipDialog(retained: Boolean) {
        if (!retained) ripCoordinator = RipCoordinator(
            context = this,
            albumSession = albumSession,
            rows = { screen.rows },
            playback = playback,
            presentation = actions,
            mainHandler = mainHandler,
            busy = actions::busy,
            cacheEvaluations = org.open2352.player.rip.secure.LocalCacheEvaluationProvider(),
            beforeBegin = ::ensureBatteryExemption
        )
        ripCoordinator.attachUi(this, { screen.rows }, actions, actions::busy, ::ensureBatteryExemption)
        ripSettings = RipSettingsCard(
            context = this,
            host = screen.cardHost,
            scrim = screen.ripScrim,
            card = findViewById(R.id.rip_card),
            menu = findViewById(R.id.rip_menu),
            menuItems = findViewById(R.id.rip_menu_items),
            colors = { screen.appearance.colors },
            confirmed = { ripCoordinator.ripConfirmed },
            onCommitted = ripCoordinator::commitOptions,
            onApplied = { ripCoordinator.appliedOptions() },
            onConfirmed = { ripCoordinator.begin() },
            onCancelled = {
                clearBatteryRequest()
                ripCoordinator.cancelledSettings()
            },
            committedOptions = { ripCoordinator.options },
            speedSnapshot = playback::speedSnapshot
        )
    }

    private fun setupEditDialog() {
        editor = AlbumEditor(
            context = this,
            albumSession = albumSession,
            rows = screen.rows,
            cardHost = screen.cardHost,
            editScrim = screen.editScrim,
            editCard = findViewById(R.id.edit_card),
            mainHandler = mainHandler,
            accent = { screen.appearance.colors.accent },
            busy = actions::busy,
            launchDocument = { documentIntent ->
                startActivityForResult(documentIntent, REQ_COVER)
            },
            hideKeyboard = ::hideKeyboard,
            toast = screen::toast,
            showCover = screen::showCover,
            saved = actions::editorSaved,
            refresh = { albumSession.refreshMetadata(metadataLookup, ::metadataChanged) }
        )
    }

    /** Compose cross-card accent effects without putting card ownership into the main renderer. */
    private fun refreshCardAccents(accent: Int) {
        screen.refreshSelectionAccent(actions.display(playback.state() ?: CdPlayer.STATE_IDLE))
        ripSettings.refreshAccent()
        editor.refreshAccent()
        about.setAccent(accent)
        ripSettings.refreshOpenMenu()
    }

    protected override fun onResume() {
        super.onResume()
        activityVisible = true
        metadataFeedback.resume()
        playback.setVisible(true)
        ripCoordinator.onVisible()
        resumeBatteryRequest()
    }

    protected override fun onPause() {
        activityVisible = false
        super.onPause()
    }

    protected override fun onStop() {
        activityVisible = false
        metadataFeedback.stop()
        playback.setVisible(false)
        // Screen visibility controls prompts, not accepted connected-device job lifetime.
        // Pending permission/acquisition requests still require a fresh visible request.
        ripCoordinator.onStopped()
        super.onStop()
    }

    protected override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        usbConnection.handleIntent(intent)
    }

    /** Preserve cleanup order and bound-only unbind behavior; queued legacy effects are not removed. */
    protected override fun onDestroy() {
        activityDestroyed = true
        clearBatteryRequest()
        if (Build.VERSION.SDK_INT >= 33) platformBack?.let { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it) }
        platformBack = null
        actions.stateApplied = null
        screen.cardHost.dispose()
        albumSession.detachObserver()
        albumSession.lookupObserver = null
        metadataFeedback.destroy()
        actions.metadataUpdated = null
        editor.onDestroyed()
        ripCoordinator.detachUi(this)
        usbConnection.onDestroyed()
        playback.detachObserver(this)
        if (!retainedForRecreation && !isChangingConfigurations) {
            albumSession.onDestroyed()
            playback.onDestroyed()
        }
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_STORAGE) ripCoordinator.onStorageResult(grantResults)
    }

    // #region agent log (field diagnostics export: Download on API 29+, picker below)
    private fun exportDiagnostics() {
        val name = "Open2352-${org.open2352.player.diag.DiagLog.sessionId}.txt"
        if (Build.VERSION.SDK_INT >= 29) {
            val context = applicationContext
            Thread({
                val message = try {
                    org.open2352.player.meta.MetadataLogExporter.saveDownloads(context.contentResolver, name,
                        org.open2352.player.diag.DiagLog.bundle(context))
                    "诊断日志已保存到 Download/$name"
                } catch (e: Exception) { "诊断日志导出失败：${e.message ?: e.javaClass.simpleName}" }
                mainHandler.post { screen.toast(message) }
            }, "diag-export").start()
        } else try {
            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE); type = "text/plain"; putExtra(Intent.EXTRA_TITLE, name)
            }, REQ_DIAG_LOG)
        } catch (e: Exception) { screen.toast("诊断日志导出失败：${e.message}") }
    }
    // #endregion

    protected override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_BATTERY -> {
                if (activityDestroyed || batteryRequest == null || batteryResultReady) return
                batteryResultReady = true
                resumeBatteryRequest()
            }
            REQ_METADATA_LOG -> metadataFeedback.onDocumentResult(resultCode, data)
            // #region agent log (field diagnostics export result, API < 29)
            REQ_DIAG_LOG -> {
                val uri = data?.data
                if (resultCode != RESULT_OK || uri == null) { screen.toast("已取消导出诊断日志"); return }
                val text = org.open2352.player.diag.DiagLog.bundle(applicationContext)
                Thread({
                    val message = try {
                        org.open2352.player.meta.MetadataLogExporter.write(applicationContext.contentResolver, uri, text)
                        "诊断日志已导出"
                    } catch (e: Exception) { "诊断日志导出失败：${e.message}" }
                    mainHandler.post { screen.toast(message) }
                }, "diag-export").start()
            }
            // #endregion
            REQ_COVER_FOLDER -> ripCoordinator.onCoverFolderResult(resultCode, data)
            REQ_COVER -> {
                if (activityDestroyed) return
                val pending = pendingUi
                if (pending?.coverRequest != null && pending.editor?.explicit == true && !pending.editor.track) {
                    // Memory-only handoff; identity must be verified before opening the URI.
                    pending.coverResult = resultCode to data?.let { Intent(it) }
                    restoreAdaptiveUi()
                } else editor.onCoverResult(resultCode, data)
            }
        }
    }

    private fun batteryExempt(): Boolean = Build.VERSION.SDK_INT < 23 ||
        (getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(packageName)

    private fun captureBatteryStart() = BatteryStart(playback.toc(), playback.driveForRip(),
        playback.speedSnapshot()?.generation, ripCoordinator.options, screen.rows.toList(),
        screen.rows.map { it.pick })

    private fun validBatteryStart(start: BatteryStart): Boolean =
        !activityDestroyed && !isFinishing && albumSession.discPresent && ripCoordinator.ripMode &&
            !ripCoordinator.ripping && playback.toc() === start.toc && playback.driveForRip() === start.drive &&
            playback.speedSnapshot()?.generation == start.generation && ripCoordinator.options == start.options &&
            screen.rows.size == start.rows.size && screen.rows.indices.all {
                screen.rows[it] === start.rows[it] && screen.rows[it].pick == start.picks[it]
            }

    private fun clearBatteryRequest() {
        batteryRequest = null
        batteryResultReady = false
        batteryAcknowledged = null
    }

    private fun resumeBatteryRequest() {
        if (!activityVisible || !batteryResultReady) return
        val start = batteryRequest ?: return
        clearBatteryRequest()
        if (!validBatteryStart(start)) return
        // Do not trust RESULT_OK: OEM dialogs may report it without granting exemption.
        // Either answer is advisory; acknowledge this attempt so output-picker continuation
        // cannot reopen the battery prompt. The coordinator still owns the actual drive lease.
        batteryAcknowledged = start
        if (!batteryExempt()) screen.toast(getString(R.string.toast_battery_denied))
        ripCoordinator.begin()
    }

    private fun ensureBatteryExemption(): Boolean {
        if (!activityVisible || activityDestroyed || isFinishing) return false
        if (batteryRequest != null) return false
        if (batteryExempt()) return true
        batteryAcknowledged?.let { if (validBatteryStart(it)) return true }
        batteryAcknowledged = null
        val start = captureBatteryStart()
        batteryRequest = start
        try {
            startActivityForResult(Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                android.net.Uri.parse("package:$packageName")), REQ_BATTERY)
        } catch (_: ActivityNotFoundException) {
            clearBatteryRequest()
            batteryAcknowledged = start
            screen.toast(getString(R.string.toast_battery_unavailable))
            return true
        } catch (_: SecurityException) {
            clearBatteryRequest()
            batteryAcknowledged = start
            screen.toast(getString(R.string.toast_battery_unavailable))
            return true
        }
        return false
    }

    override fun onSaveInstanceState(outState: Bundle) {
        about.saveState()?.let { outState.putBundle("settings_state", it) }
        super.onSaveInstanceState(outState)
    }

    private fun selectTheme(mode: String) {
        if (themeMode == mode) return
        themeMode = mode
        ThemeUtils.saveMode(this, themeMode)
        val message = when (themeMode) {
            ThemeUtils.MODE_AUTO -> R.string.toast_theme_auto
            ThemeUtils.MODE_LIGHT -> R.string.toast_theme_light
            else -> R.string.toast_theme_dark
        }
        screen.toast(getString(message))
        recreate()
    }

    private fun hideKeyboard() {
        val manager = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager?
        val focus = currentFocus
        if (manager != null && focus != null) manager.hideSoftInputFromWindow(focus.windowToken, 0)
    }

    companion object {
        private const val REQ_BATTERY = 1006
        const val REQ_METADATA_LOG = 1005
        const val REQ_DIAG_LOG = 1007
        const val REQ_NOTIFICATIONS = 1004
        const val REQ_STORAGE = 1001
        const val REQ_COVER = 1002
        const val REQ_COVER_FOLDER = 1003
    }
}
