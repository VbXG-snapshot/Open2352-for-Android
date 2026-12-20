package org.open2352.player.ui.ripping

import android.content.Context
import android.content.Intent
import android.os.Handler
import org.open2352.player.R
import org.open2352.player.engine.CdPlayer
import org.open2352.player.rip.RipEngine
import org.open2352.player.rip.RipSummary
import org.open2352.player.rip.verification.ctdb.CtdbDirectConsent
import org.open2352.player.rip.verification.ctdb.CtdbPrefetch
import org.open2352.player.rip.verification.ctdb.CtdbQueryStatus
import org.open2352.player.rip.verification.ctdb.CtdbService
import org.open2352.player.scsi.Drive
import org.open2352.player.scsi.DriveSpeedSnapshot
import org.open2352.player.scsi.ScsiException
import org.open2352.player.scsi.ScsiFault
import org.open2352.player.scsi.SessionProof
import org.open2352.player.scsi.Toc
import org.open2352.player.ui.TrackAdapter
import org.open2352.player.ui.album.DiscAlbumSession
import java.io.File

/**
 * Main-thread rip workflow owner. Rows remain the renderer's mutable projections: rebuilding
 * them deliberately loses selection, exactly as before this extraction.
 *
 * Each worker owns a callback identity and a drive lease until termination. UI cancellation
 * invalidates presentation only; it does not pretend an in-flight USB read has returned.
 */
class RipCoordinator(
    context: Context,
    private val albumSession: DiscAlbumSession,
    rows: () -> MutableList<TrackAdapter.Row>,
    private val playback: Playback,
    presentation: Presentation,
    private val mainHandler: Handler,
    busy: () -> Boolean,
    private val cacheEvaluations: org.open2352.player.rip.secure.CacheEvaluationProvider =
        org.open2352.player.rip.secure.CacheEvaluationProvider.Unavailable,
    onWorkerIdle: () -> Unit = {},
    beforeBegin: () -> Boolean = { true }
) {
    private val context = context.applicationContext
    private var rows = rows
    private var presentation = presentation
    private var busy = busy
    private var beforeBegin = beforeBegin
    private var onWorkerIdle = onWorkerIdle
    private var observer: Any? = null
    private var detachedRows = mutableListOf<TrackAdapter.Row>()
    private var blockedMessage: String? = null
    private var pendingErrors: Pair<Int, Int>? = null
    private var pendingErrorToc: Toc? = null
    private var pendingErrorDrive: Drive? = null

    private object Detached : Presentation {
        override fun enteredMode() {}
        override fun exitedMode() {}
        override fun cancelledMode() {}
        override fun selectionChanged() {}
        override fun rowsChanged() {}
        override fun scrollToTrack(index: Int) {}
        override fun progress(fraction: Float, elapsedSeconds: Long, totalSeconds: Long) {}
        override fun started(state: Int) {}
        override fun applyState(state: Int) {}
        override fun toast(message: String?) {}
    }

    fun attachUi(owner: Any, rows: () -> MutableList<TrackAdapter.Row>, presentation: Presentation,
        busy: () -> Boolean, beforeBegin: () -> Boolean) {
        observer = owner
        this.rows = rows
        this.presentation = presentation
        this.busy = busy
        this.beforeBegin = beforeBegin
    }

    fun detachUi(owner: Any) {
        if (observer !== owner) return
        detachedRows = rows().map { source -> TrackAdapter.Row().also {
            it.title = source.title; it.seconds = source.seconds; it.pick = source.pick
            it.savedCodec = source.savedCodec; it.frac = source.frac
        } }.toMutableList()
        rows = { detachedRows }
        ctdbSink = null
        onConsentChanged = null
        observer = null
        presentation = Detached
        busy = { driveOccupied }
        beforeBegin = { false }
        onWorkerIdle = {}
        outputAccess = null
        visible = false
        cancelDeferredStart()
    }

    fun replayUi() {
        if (detachedRows.isNotEmpty() && rows().size == detachedRows.size) {
            rows().forEachIndexed { index, row ->
                val saved = detachedRows[index]
                row.pick = saved.pick; row.frac = saved.frac; row.savedCodec = saved.savedCodec
            }
            detachedRows.clear()
        }
        job?.takeIf { currentMediaIdentity(it) }?.let { current ->
            rows().forEachIndexed { index, row ->
                if (index < current.fractions.size) {
                    row.frac = current.fractions[index]
                    row.savedCodec = current.savedCodecs[index]
                    row.pick = current.picks[index]
                }
            }
        }
        presentation.blockedStatus(blockedMessage)
        if (ripMode) presentation.restoredMode()
        if (ripping) {
            playback.state()?.let { presentation.started(it) }
            presentation.progress((job?.totalPercent ?: 0) / 100f,
                totalSeconds * (job?.totalPercent ?: 0) / 100, totalSeconds)
        }
        presentation.rowsChanged()
    }

    /** Only the rip handoff exposes the raw Drive. Its lifetime remains service-owned. */
    interface Playback {
        fun state(): Int?
        fun toc(): Toc?
        fun driveForRip(): Drive?
        fun speedSnapshot(): org.open2352.player.scsi.DriveSpeedSnapshot? = null
        fun stopPlayback()
        fun currentTrackIndex(): Int?
        /** Platform binding must atomically borrow the service-owned player/Drive. */
        fun borrowDriveForRip(drive: Drive): Boolean = true
        fun borrowDriveForRipAsync(drive: Drive, completion: (Boolean) -> Unit) {
            completion(borrowDriveForRip(drive))
        }
        /** Called exactly once, only after the worker has ceased using Drive. */
        fun releaseRipDrive(drive: Drive) {}
        fun invalidateRipMedia(drive: Drive) {}
        fun updateRipProgress(drive: Drive, trackNumber: Int, trackCount: Int, totalPercent: Int) {}
        fun clearRipProgress(drive: Drive) {}
    }

    /** Effects only, never card fields or a whole Activity/private-method proxy. */
    interface Presentation {
        fun enteredMode()
        fun exitedMode()
        fun cancelledMode()
        fun selectionChanged()
        fun rowsChanged()
        fun scrollToTrack(index: Int)
        fun progress(fraction: Float, elapsedSeconds: Long, totalSeconds: Long)
        fun started(state: Int)
        fun applyState(state: Int)
        fun toast(message: String?)
        fun blockedStatus(message: String?) {}
        /** Replay an existing rip mode into a replacement UI without entry animation. */
        fun restoredMode() = enteredMode()
        fun audioErrorSummary(observed: Int, corrected: Int) {}
    }

    var ripMode = false
        private set
    var ripConfirmed = false
        private set
    var ripping = false
        private set
    var options = RipOptions()
        private set
    private var engine: RipEngine? = null
    private class Job(val toc: Toc, val options: RipOptions, val drive: Drive, val installedGeneration: Long?) {
        var acceptsCallbacks = true
        var terminal = false
        var cancelRequested = false
        var mediaGeneration = -1L
        var blocked = false
        var result: org.open2352.player.rip.RipJobResult? = null
        var finishedNormally = false
        var totalPercent = 0
        val fractions = FloatArray(toc.trackCount()) { -1f }
        val savedCodecs = arrayOfNulls<String>(toc.trackCount())
        val picks = BooleanArray(toc.trackCount())
    }
    private var job: Job? = null

    // Main-thread presentation only. CdPlayer installs one immutable snapshot per insertion;
    // even a replacement with the same numeric generation must not revive a queued prompt.
    private class VerificationMedia(val id: String, val toc: Toc, val drive: Drive, val snapshot: DriveSpeedSnapshot)
    private var verificationMedia: VerificationMedia? = null

    internal fun canPresentVerification(id: String): Boolean {
        val media = verificationMedia ?: return false
        return media.id == id && playback.driveForRip() === media.drive && playback.toc() === media.toc &&
            playback.speedSnapshot() === media.snapshot
    }

    val driveOccupied: Boolean get() = job != null || synchronized(borrowedDrives) {
        playback.driveForRip()?.let { borrowedDrives.contains(it) } == true
    }
    companion object {
        private val borrowedDrives = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Drive, Boolean>())
    }
    private fun sameLoanMedium(candidate: Job) = playback.driveForRip() === candidate.drive &&
        playback.toc() === candidate.toc && playback.speedSnapshot()?.generation == candidate.installedGeneration

    /** Main thread, before release. Presentation cancellation does not cancel this obligation. */
    private fun invalidateLoan(candidate: Job) {
        if (job !== candidate || candidate.terminal || !sameLoanMedium(candidate)) return
        ctdbMediaChanged(null)
        playback.invalidateRipMedia(candidate.drive)
    }

    private fun currentIdentity(candidate: Job): Boolean =
        job === candidate && currentMediaIdentity(candidate)

    private fun currentMediaIdentity(candidate: Job): Boolean =
        !destroyed && playback.driveForRip() === candidate.drive &&
            playback.toc() === candidate.toc &&
            (playback.speedSnapshot()?.generation?.let { it == candidate.mediaGeneration } ?: true)

    private fun accepts(candidate: Job): Boolean =
        currentIdentity(candidate) && candidate.acceptsCallbacks && !candidate.terminal
    private var lastPicks: IntArray? = null
    private var totalSeconds = 0L
    private var destroyed = false
    private var visible = false
    private var startAllowed = false
    private var startGeneration = 0L
    private class StartSnapshot(val toc: Toc?, val drive: Drive?, val speedGeneration: Long?,
        val options: RipOptions, val rows: List<TrackAdapter.Row>)
    private var pendingStart: StartSnapshot? = null

    private fun captureStart() = StartSnapshot(playback.toc(), playback.driveForRip(),
        playback.speedSnapshot()?.generation, options, rows().toList())

    private fun validStart(): Boolean = pendingStart?.let(::validStart) == true

    private fun validStart(snapshot: StartSnapshot): Boolean {
        return playback.toc() === snapshot.toc && playback.driveForRip() === snapshot.drive &&
            playback.speedSnapshot()?.generation == snapshot.speedGeneration && options == snapshot.options &&
            snapshot.rows.size == rows().size && rows().indices.all { rows()[it] === snapshot.rows[it] } &&
            options.speed in intArrayOf(0, 4, 8, 16, 24, 32, 48)
    }

    fun onVisible() {
        if (destroyed) return
        visible = true
        reportSaveFailure()
        pendingErrors?.let { counts ->
            pendingErrors = null
            if (playback.toc() === pendingErrorToc && playback.driveForRip() === pendingErrorDrive)
                presentation.audioErrorSummary(counts.first, counts.second)
        }
        val current = job ?: return
        if (ripping && accepts(current)) {
            playback.state()?.let { presentation.started(it) }
            presentation.rowsChanged()
            presentation.progress(current.totalPercent / 100f,
                totalSeconds * current.totalPercent / 100, totalSeconds)
        }
    }

    fun onStopped() {
        visible = false
        cancelDeferredStart()
        // Invalidate unstarted picker/handoff requests, not an already running worker.
        startAllowed = false
        startGeneration++
    }

    /** Picker/grant continuation cannot revive a request invalidated by Activity stop. */
    fun continueBegin() {
        if (!visible || !startAllowed || destroyed) return
        if (!validStart()) {
            startAllowed = false
            presentation.toast(context.getString(R.string.rip_speed_changed))
            return
        }
        begin()
    }
    private var outputAccess: RipOutputAccess? = null

    /** Assembly is completed before framework callbacks or user input can start a job. */
    fun attachOutputAccess(outputAccess: RipOutputAccess) {
        this.outputAccess = outputAccess
    }

    private var direct = CtdbDirectConsent.shared(context)
    private var ctdbSink: ((CtdbQueryStatus) -> Unit)? = null
    private var sessionOwner: java.lang.ref.WeakReference<org.open2352.player.ui.PlayerService>? = null
    internal fun attachSessionOwner(service: org.open2352.player.ui.PlayerService) {
        sessionOwner = java.lang.ref.WeakReference(service)
    }
    private fun prefetchFor(owner: CtdbDirectConsent) = CtdbPrefetch(owner, { mainHandler.post(it) }) {
        if (owner === direct && !destroyed) ctdbSink?.invoke(it)
    }
    private var prefetch = prefetchFor(direct)
    private var restoredSessionRevision: Long? = null

    init { restoreConsent() }

    /** A retained coordinator keeps its accepted worker, subscription and proof slot.
     * Replacing an Activity only replaces the main-thread presentation sink. */
    internal fun attachCtdb(owner: CtdbDirectConsent, onResult: (CtdbQueryStatus) -> Unit = {}) {
        ctdbSink = onResult
        if (owner === direct) return
        prefetch.media(null, null)
        direct = owner
        prefetch = prefetchFor(owner)
        restoreConsent()
    }

    private fun restoreConsent() {
        restoredSessionRevision = null
        val owner = direct
        owner.io.execute {
            val choice = owner.restore()
            mainHandler.post {
                if (destroyed || owner !== direct || owner.choice != choice) return@post
                onConsentChanged?.invoke()
                if (choice == null) return@post
                if (options.ctdbDirect == null) {
                    options = options.linked(choice)
                    restoredSessionRevision = choice.revision
                }
                ctdbMediaChanged(albumSession.toc)
            }
        }
    }

    internal fun ctdbMediaChanged(toc: Toc?) {
        if (idleRequest?.toc !== toc) {
            cancelDeferredStart()
            idleRequest = null
        }
        verificationMedia?.let { media ->
            if (toc !== media.toc || !canPresentVerification(media.id)) verificationMedia = null
        }
        if (!direct.enabled) return
        val current = toc?.takeIf { !destroyed && playback.toc() === it && albumSession.toc === it }
        prefetch.media(current, current?.let { playback.speedSnapshot()?.generation })
        // A delayed restore can miss the original connection worker. Dispatch once
        // when both the retained consent and the installed TOC have arrived.
        if (current != null && restoredSessionRevision != null && options.ctdbDirect?.revision == restoredSessionRevision) {
            restoredSessionRevision = null
            if (!driveOccupied) tryIdleSession()?.let { if (visible) presentation.toast(it) }
        }
    }

    // The retained coordinator publishes the saved revision even if no card is attached.
    // Only the originating visible card may turn a successful Confirm into a rip start.
    private var saveWarningPending = false
    internal var onConsentChanged: (() -> Unit)? = null
    private val settingsCommit = RipSettingsCommit({ choice, done ->
        direct.commitAsync(choice, done)
        onConsentChanged?.invoke()
    }, ::publishOptions, {
        // Revocation is immediate in memory, but this is NOT a successful Off receipt.
        if (direct.access() == null) options = options.unlinked()
        saveWarningPending = true
        reportSaveFailure()
        onConsentChanged?.invoke()
        ctdbMediaChanged(albumSession.toc)
    }, current = { saved ->
        !destroyed && direct.choice == saved && direct.access()?.revision == saved?.revision
    }, cleanOffline = { !direct.enabled && !direct.mayNeedRevocation })
    internal val directSettingsCommit get() = settingsCommit
    internal val directService: CtdbService? get() = direct.repository.service?.takeIf { direct.enabled }
    internal val canRevokeCtdb get() = direct.mayNeedRevocation || settingsCommit.confirmation != null

    /** Independent of the drive, selection and RIP confirmation. An already running
     * worker retains its local snapshot; revocation invalidates its online token. */
    internal fun revokeCtdb() {
        if (destroyed || settingsCommit.revoking) return
        val owner = direct
        settingsCommit.beginRevocation()
        val previous = owner.choice?.takeIf { owner.access() != null }?.previous
        owner.revokeAsync { outcome, local ->
            mainHandler.post {
                if (owner !== direct || destroyed) return@post
                settingsCommit.finishRevocation()
                if (owner.choice == null) {
                    options = options.unlinked(local)
                    saveWarningPending = outcome.isFailure
                    if (outcome.isFailure) reportSaveFailure()
                    else if (visible) presentation.toast(context.getString(R.string.settings_ctdb_revoked))
                }
                onConsentChanged?.invoke()
            }
        }
        options = options.unlinked(previous ?: options.ctdbDirect?.previous)
        restoredSessionRevision = null
        idleRequest = null
        prefetch.media(null, null)
        onConsentChanged?.invoke()
    }

    private fun reportSaveFailure() {
        if (!saveWarningPending || !visible || destroyed || observer == null) return
        saveWarningPending = false
        presentation.toast(CTDB_SAVE_FAILURE)
    }

    fun commitOptions(committed: RipOptions) {
        val choice = committed.ctdbDirect?.takeIf { committed.verificationEnabled && committed.ctdbEnabled }
        publishOptions(committed.copy(ctdbDirect = direct.commit(choice)))
    }

    private fun publishOptions(committed: RipOptions) {
        saveWarningPending = false
        options = committed
        ripConfirmed = true
        settingsCommit.confirmation = null
        onConsentChanged?.invoke()
        ctdbMediaChanged(albumSession.toc)
    }

    // Main thread only. The callback belongs to one probe, not just one drive: a
    // second Apply can acquire the same medium before the first callback runs.
    private class IdleRequest(val toc: Toc, val generation: Long, val revision: Long) {
        var resume: (() -> Unit)? = null
    }
    private var idleRequest: IdleRequest? = null

    internal fun cancelDeferredStart() { idleRequest?.resume = null }

    internal fun deferUntilSessionEnds(action: () -> Unit): Boolean {
        cancelDeferredStart()
        val engine = sessionOwner?.get()?.getPlayer() ?: return false
        if (!engine.sessionProbeBusy) return false
        val snapshot = captureStart()
        val picks = snapshot.rows.map { it.pick }
        val mode = ripMode
        val request = idleRequest
        if (request == null || !visible || destroyed || snapshot.toc !== request.toc || snapshot.drive == null ||
            snapshot.speedGeneration != request.generation || snapshot.options.ctdbDirect?.revision != request.revision ||
            direct.access()?.revision != request.revision) {
            presentation.toast("光驱正在检查光盘，请稍后重试")
            return true
        }
        request.resume = {
            if (visible && !destroyed && sessionOwner?.get()?.getPlayer() === engine &&
                !engine.sessionProbeBusy && playback.state() == CdPlayer.STATE_READY && !driveOccupied &&
                mode == ripMode && albumSession.toc === snapshot.toc && validStart(snapshot) &&
                snapshot.rows.map { it.pick } == picks) action()
        }
        presentation.toast("正在检查光盘，完成后继续；按停止可取消")
        return true
    }

    /** Apply does not borrow the drive or start a foreground rip. Confirm goes
     * straight to the existing loan preflight, avoiding two competing probes. */
    private fun tryIdleSession(): String? {
        val choice = options.ctdbDirect ?: return null
        val toc = albumSession.toc ?: return null
        if (destroyed || playback.toc() !== toc || direct.access()?.revision != choice.revision ||
            prefetch.capture(choice) != null) return null
        if (!org.open2352.player.scsi.SessionInfo.candidate(toc.discSnapshot)) return "CTDB：此光盘布局不支持自动校验"
        val unavailable = "CTDB：光驱正忙或无法独占，延至整盘抓轨前或下次插盘再检查"
        val generation = playback.speedSnapshot()?.generation ?: return unavailable
        val request = IdleRequest(toc, generation, choice.revision)
        val started = !driveOccupied && playback.state() == CdPlayer.STATE_READY &&
            sessionOwner?.get()?.requestIdleSession(this, toc, choice.revision) { proof ->
                if (idleRequest !== request) return@requestIdleSession
                val resume = request.resume
                request.resume = null
                idleRequest = null
                if (destroyed || direct.access()?.revision != choice.revision || albumSession.toc !== toc ||
                    playback.toc() !== toc || playback.speedSnapshot()?.generation != generation) return@requestIdleSession
                if (proof == SessionProof.SINGLE) ctdbMediaChanged(toc)
                else if (visible) presentation.toast("CTDB：无法确认单区段光盘，本次仅本地校验")
                if (proof != SessionProof.STALE) resume?.invoke()
            } == true
        if (started) {
            cancelDeferredStart()
            idleRequest = request
        }
        return if (started) null else unavailable
    }

    fun appliedOptions() {
        presentation.toast(tryIdleSession() ?: context.getString(R.string.toast_job_set_fmt, options.jobLine(context)))
    }

    fun cancelledSettings() {
        if (ripMode) {
            exitMode()
            presentation.toast(context.getString(R.string.toast_rip_cancelled))
        }
    }

    /** Returns whether the presentation may open the card at its own view anchor. */
    fun requestSettings(): Boolean {
        if (busy() && !ripping) {
            presentation.toast(context.getString(R.string.toast_drive_busy))
            return false
        }
        if (ripping) {
            return false
        }
        if (!albumSession.discPresent) {
            presentation.toast(context.getString(R.string.toast_no_disc))
            return false
        }
        if (!ripMode) {
            enterMode()
        }
        if (pickedCount() == 0) {
            presentation.toast(context.getString(R.string.toast_pick_first))
            return false
        }
        return true
    }

    private fun enterMode() {
        val state = playback.state()
        if (state == CdPlayer.STATE_PLAYING || state == CdPlayer.STATE_PAUSED) {
            playback.stopPlayback()
        }
        for (row in rows()) {
            row.pick = row.savedCodec == null
            row.frac = -1f
        }
        ripMode = true
        ripConfirmed = false
        presentation.enteredMode()
        presentation.applyState(if (state != null) playback.state()!! else CdPlayer.STATE_READY)
    }

    private fun exitMode() {
        ripMode = false
        ripConfirmed = false
        presentation.exitedMode()
    }

    fun pickedCount(): Int = rows().count { row -> row.pick }

    fun selectedSeconds(): Long = rows().filter { row -> row.pick }.sumOf { row -> row.seconds }

    fun togglePick(index: Int) {
        val row = rows()[index]
        row.pick = !row.pick
        presentation.selectionChanged()
    }

    fun toggleAll() {
        if (!ripMode || ripping) {
            return
        }
        val allPicked = pickedCount() == rows().size
        for (row in rows()) {
            row.pick = !allPicked
        }
        presentation.selectionChanged()
    }

    /** Stop consumes only a rip-mode action; ordinary playback stop remains with playback. */
    fun stopPressed(): Boolean {
        cancelDeferredStart()
        if (ripping) {
            abort()
            return true
        }
        if (ripMode) {
            // Preserve the legacy permission-only mode-exit continuation; an acquired/pending
            // backend loan is a cancellable start, not merely an output permission request.
            if (driveOccupied) {
                startAllowed = false
                startGeneration++
            }
            exitMode()
            return true
        }
        return false
    }

    fun begin() {
        if (!visible || destroyed || ripping || !ripMode || !albumSession.discPresent) {
            return
        }
        if (deferUntilSessionEnds(::begin)) return
        if (!beforeBegin()) return
        startAllowed = true
        pendingStart = captureStart()
        startGeneration++
        if (pickedCount() > 0 && outputAccess?.requestCoverFolderIfNeeded() == true) {
            return
        }
        val selectedIndexes = rows().indices.filter { index -> rows()[index].pick }
        if (selectedIndexes.isEmpty()) {
            presentation.toast(context.getString(R.string.toast_pick_first))
            return
        }
        lastPicks = selectedIndexes.toIntArray()
        totalSeconds = selectedSeconds()
        if (outputAccess?.requestStorageIfNeeded() == true) {
            return
        }
        startWithDelay()
    }

    fun onStorageResult(grantResults: IntArray) {
        outputAccess?.onStorageResult(grantResults)
    }

    fun onCoverFolderResult(resultCode: Int, data: Intent?) {
        outputAccess?.onCoverFolderResult(resultCode, data)
    }

    /** Legacy permission continuation deliberately does not recheck mode or captured disc. */
    fun startWithDelay() {
        if (!visible || !startAllowed || destroyed) return
        if (!validStart()) {
            startAllowed = false
            presentation.toast(context.getString(R.string.rip_speed_changed))
            return
        }
        // A restore can start a probe while the permission dialog is open. Resume
        // here, not through begin(), so the grant is never requested twice.
        if (deferUntilSessionEnds(::startWithDelay)) return
        val request = ++startGeneration
        val state = playback.state()
        if (state == null || playback.toc() == null || playback.driveForRip() == null) {
            presentation.toast(context.getString(R.string.status_rip_no_disc))
            return
        }
        if (state == CdPlayer.STATE_PLAYING || state == CdPlayer.STATE_PAUSED) {
            playback.stopPlayback()
            start(request)
        } else if (state == CdPlayer.STATE_READY) {
            start(request)
        } else {
            presentation.toast(context.getString(R.string.status_rip_no_disc))
        }
    }

    private fun start(request: Long) {
        if (!visible || !startAllowed || request != startGeneration || driveOccupied || destroyed || !validStart()) {
            return
        }
        val state = playback.state()
        val toc = playback.toc()
        val drive = playback.driveForRip()
        if (state == null || toc == null || drive == null || lastPicks == null) {
            presentation.toast(context.getString(R.string.status_rip_no_disc))
            return
        }
        val metadata = albumSession.ripMeta(toc)
        val output = outputAccess?.allocateJob(metadata.album)
        if (output == null) {
            presentation.toast(context.getString(R.string.status_rip_mkdir_failed))
            return
        }
        val borrowed = synchronized(borrowedDrives) { borrowedDrives.add(drive) }
        if (!borrowed) { output.close(); return }
        playback.borrowDriveForRipAsync(drive) { acquired ->
            if (!acquired || !visible || !startAllowed || destroyed || request != startGeneration ||
                playback.driveForRip() !== drive || playback.toc() !== toc || !validStart()) {
                synchronized(borrowedDrives) { borrowedDrives.remove(drive) }
                if (acquired) playback.releaseRipDrive(drive)
                output.close()
                return@borrowDriveForRipAsync
            }
            val currentJob = Job(toc, options, drive, playback.speedSnapshot()?.generation)
            rows().forEachIndexed { index, row ->
                currentJob.picks[index] = row.pick
                currentJob.savedCodecs[index] = row.savedCodec
            }
            job = currentJob
            ripping = true
            engine = RipEngine(drive, toc, metadata, output.stagingDirectory, listener(currentJob))
            engine!!.setOutputJob(output)
            engine!!.setCoverFolder(context.contentResolver, outputAccess?.grantedCoverTree())
            engine!!.setTrackFilter(lastPicks)
            engine!!.setRipSpeedX(options.speed)
            engine!!.setFormat(options.format)
            engine!!.setCompressLevel(options.compression)
            engine!!.setExtractionMode(currentJob.options.mode)
            engine!!.setPublicationPolicy(org.open2352.player.rip.secure.PublicationPolicy.AllowLocalConsistency)
            val installedGeneration = currentJob.installedGeneration
            val mediaGeneration = installedGeneration ?: request
            currentJob.mediaGeneration = mediaGeneration
            val settings = currentJob.options
            ctdbMediaChanged(toc)
            var sessionProbe: CtdbPrefetch.Preflight? = null
            if (settings.verificationEnabled && settings.ctdbEnabled) {
                try {
                    engine!!.setVerificationCapture(
                        org.open2352.player.rip.verification.VerificationJobStore(context.noBackupFilesDir), mediaGeneration)
                    if (lastPicks?.size == toc.trackCount()) {
                        val proven = prefetch.capture(settings.ctdbDirect)
                        if (proven == null && installedGeneration != null) {
                            sessionProbe = prefetch.preparePreflight(settings.ctdbDirect, toc, installedGeneration)
                        }
                        engine!!.setCtdbHandoff(proven ?: sessionProbe?.handoff)
                    }
                } catch (_: java.io.IOException) {
                    presentation.toast("无法初始化校验暂存，继续原始抓轨")
                }
            }
            // Capture only on the exclusive worker, then pass the same immutable snapshot to JNI.
            var evaluation: org.open2352.player.rip.secure.CacheEvaluationBinding? = null
            val taskBudget = org.open2352.player.rip.secure.NativeTaskBudget()
            val worker = engine!!
            worker.setTaskBudget(taskBudget)
            val probeExtents = toc.tracks.mapIndexedNotNull { index, track ->
                if (track.audio) org.open2352.player.rip.secure.CacheProbeExtent(track.startLba, track.endLba, index) else null
            }.toList()
            // Independent of cache qualification: fast whole-disc capture has the same
            // exclusive loan. A cancelled request is not evidence of a different medium.
            sessionProbe?.let { probe ->
                worker.setSessionPreflight {
                    probe.run(drive) {
                        if (worker.isCancelled()) throw ScsiException("Session probe cancelled", fault = ScsiFault.CANCELLED)
                        sameLoanMedium(currentJob)
                    }
                }
            }
            engine!!.setSecurePreflight {
                if (worker.isCancelled()) return@setSecurePreflight org.open2352.player.rip.secure.TrackQualityReport(2, 12, 0, 0, 1)
                if (!sameLoanMedium(currentJob))
                    return@setSecurePreflight org.open2352.player.rip.secure.TrackQualityReport(2, 17, 0, 0, 1)
                evaluation = cacheEvaluations.evaluate(org.open2352.player.rip.secure.CacheEvaluationRequest(
                    drive, mediaGeneration, probeExtents, taskBudget,
                    { if (playback.toc() === toc && playback.driveForRip() === drive)
                        playback.speedSnapshot()?.generation ?: request else -1L }, worker::isCancelled))
                evaluation?.localProbe?.let(worker::recordCacheProbe)
                if (evaluation?.localProbe?.assessment?.termination in listOf(8, 10, 11, 17))
                    mainHandler.post { invalidateLoan(currentJob) }
                if (!sameLoanMedium(currentJob))
                    org.open2352.player.rip.secure.TrackQualityReport(2, 17, 0, 0, 1)
                else evaluation?.preflight(mediaGeneration, org.open2352.player.rip.secure.PublicationPolicy.AllowLocalConsistency)
                    ?: if (evaluation == null) org.open2352.player.rip.secure.TrackQualityReport(2, 0, 0, 0, 1) else null
            }
            val comparison = currentJob.options.mode == org.open2352.player.rip.secure.ExtractionMode.ComparisonUnverified
            blockedMessage = if (comparison) context.getString(R.string.rip_mode_comparison_detail) else null
            presentation.blockedStatus(blockedMessage)
            engine!!.setSecureReaderFactory { begin, end ->
                val currentGeneration = {
                    if (playback.toc() === toc && playback.driveForRip() === drive)
                        playback.speedSnapshot()?.generation ?: request else -1L
                }
                org.open2352.player.rip.secure.NativeTrackReader(drive, mediaGeneration, currentGeneration,
                    currentJob.options.mode, begin, end, evaluation, org.open2352.player.rip.secure.PublicationPolicy.AllowLocalConsistency, taskBudget)
            }
            engine!!.start()
            presentation.started(playback.state()!!)
            // Allocation is not publication. Do not announce "saved" before preflight or writer completion.
        }
    }

    private fun publishProgress(candidate: Job, index: Int) {
        if (index !in candidate.toc.tracks.indices) return
        playback.updateRipProgress(candidate.drive, candidate.toc.tracks[index].number,
            candidate.toc.trackCount(), candidate.totalPercent)
    }

    private fun listener(candidate: Job) = object : RipEngine.Listener {
        override fun onTrackRecovery(index: Int, recovering: Boolean) { accepts(candidate) }
        override fun onTrackQuality(index: Int, report: org.open2352.player.rip.secure.TrackQualityReport) {
            accepts(candidate) // Quality remains in persistent status and worker diagnostics, not toasts.
        }
        override fun onJobResult(result: org.open2352.player.rip.RipJobResult) {
            // Keep the handoff on the originating job even if the UI is now displaying another disc.
            candidate.result = result
        }
        override fun onMediaInvalidated() = invalidateLoan(candidate)
        override fun onWarning(message: String?) {
            if (accepts(candidate) && visible) {
                presentation.toast(message)
            }
        }

        override fun onTrackStart(index: Int, total: Int) {
            if (!accepts(candidate)) return
            publishProgress(candidate, index)
            if (index >= 0 && index < rows().size) {
                candidate.fractions[index] = 0f
                rows()[index].frac = 0f
                presentation.rowsChanged()
                presentation.scrollToTrack(index)
            }
        }

        override fun onTrackProgress(index: Int, trackPercent: Int, totalPercent: Int) {
            if (!accepts(candidate)) return
            candidate.totalPercent = totalPercent.coerceIn(0, 100)
            publishProgress(candidate, index)
            if (index >= 0 && index < rows().size) {
                candidate.fractions[index] = trackPercent / 100f
                rows()[index].frac = trackPercent / 100f
                presentation.rowsChanged()
            }
            presentation.progress(
                totalPercent / 100f,
                totalSeconds * totalPercent / 100,
                totalSeconds
            )
        }

        override fun onTrackDone(index: Int, outFile: File?, ok: Boolean, error: String?) {
            if (!accepts(candidate)) return
            if (index >= 0 && index < rows().size) {
                val row = rows()[index]
                row.frac = -1f
                candidate.fractions[index] = -1f
                if (ok) {
                    candidate.savedCodecs[index] = candidate.options.format
                    row.savedCodec = candidate.options.format
                }
                presentation.rowsChanged()
            }
        }

        override fun onBlocked(report: org.open2352.player.rip.secure.TrackQualityReport) {
            if (!accepts(candidate)) return
            candidate.blocked = true
            candidate.acceptsCallbacks = false
            playback.clearRipProgress(candidate.drive)
            ripping = false
            exitMode()
            blockedMessage = context.getString(R.string.rip_blocked_cache)
            presentation.blockedStatus(blockedMessage)
        }

        override fun onTerminated(summary: RipSummary) {
            if (candidate.terminal) return
            val refreshCurrent = currentIdentity(candidate) &&
                (!candidate.blocked || (!candidate.cancelRequested && !summary.cancelled))
            val errors = candidate.result?.takeIf { it.normallyCompleted }?.audioErrors
            val errorCounts = errors?.takeIf {
                refreshCurrent && candidate.finishedNormally && !candidate.blocked &&
                    !candidate.cancelRequested && !summary.cancelled && it.observedLbas.isNotEmpty()
            }?.let { it.observedLbas.size to it.correctedLbas.size }
            val presentationGeneration = startGeneration
            candidate.terminal = true
            synchronized(borrowedDrives) { borrowedDrives.remove(candidate.drive) }
            playback.releaseRipDrive(candidate.drive)
            candidate.result?.verificationJobId?.let { id ->
                verificationMedia = playback.speedSnapshot()?.takeIf { snapshot ->
                    refreshCurrent && !candidate.cancelRequested && !summary.cancelled &&
                        snapshot.generation == candidate.installedGeneration && albumSession.toc === candidate.toc &&
                        sameLoanMedium(candidate)
                }?.let { VerificationMedia(id, candidate.toc, candidate.drive, it) }
                org.open2352.player.rip.verification.jobs.VerificationJobs.enqueue(context, id)
            }
            if (job === candidate) {
                job = null
                engine = null
                ripping = false
                onWorkerIdle()
                fun canPresent() = job == null && startGeneration == presentationGeneration &&
                    currentMediaIdentity(candidate)
                if (refreshCurrent && canPresent()) {
                    playback.state()?.let { presentation.applyState(it) }
                }
                // Presentation can synchronously throw or invalidate the session. Ownership is
                // already released; recheck identity/cancellation after the state refresh.
                if (errorCounts != null && canPresent() && !candidate.cancelRequested && !summary.cancelled) {
                    if (visible) presentation.audioErrorSummary(errorCounts.first, errorCounts.second)
                    else {
                        pendingErrors = errorCounts
                        pendingErrorToc = candidate.toc
                        pendingErrorDrive = candidate.drive
                    }
                }
            }
        }

        override fun onFinished(summary: RipSummary) {
            if (summary.cancelled) {
                if (accepts(candidate)) {
                    candidate.acceptsCallbacks = false
                    playback.clearRipProgress(candidate.drive)
                    ripping = false
                    exitMode()
                    presentation.toast(context.getString(R.string.toast_rip_stopped_fmt, summary.succeeded))
                }
            } else onAllDone(summary.succeeded, summary.failed)
        }

        override fun onAllDone(okCount: Int, failCount: Int) {
            if (!accepts(candidate)) return
            candidate.finishedNormally = true
            candidate.acceptsCallbacks = false
            playback.clearRipProgress(candidate.drive)
            ripping = false
            exitMode()
            if (failCount > 0) {
                presentation.toast(context.getString(R.string.toast_rip_partial_fmt, okCount, failCount))
            } else {
                presentation.toast(context.getString(
                    R.string.toast_rip_done_fmt,
                    okCount,
                    candidate.options.format
                ))
            }
        }
    }

    private fun cancelWorker() {
        blockedMessage = null
        pendingErrors = null
        presentation.blockedStatus(null)
        val current = job ?: return
        current.acceptsCallbacks = false
        playback.clearRipProgress(current.drive)
        current.fractions.fill(-1f)
        if (!current.cancelRequested) {
            current.cancelRequested = true
            engine?.cancel()
        }
    }

    private fun abort() {
        cancelWorker()
        ripping = false
        for (row in rows()) {
            if (row.frac >= 0f) {
                row.frac = -1f
            }
        }
        exitMode()
        val savedCount = rows().count { row -> row.savedCodec != null }
        presentation.toast(if (savedCount > 0) {
            context.getString(R.string.toast_rip_stopped_fmt, savedCount)
        } else {
            context.getString(R.string.toast_rip_stopped)
        })
    }

    /** Session cancellation is silent, unlike stop, but must clear active row progress. */
    fun cancelSession() {
        ctdbMediaChanged(null)
        startAllowed = false
        startGeneration++
        cancelWorker()
        for (row in rows()) row.frac = -1f
        presentation.rowsChanged()
        if (ripping || ripMode) {
            ripping = false
            ripMode = false
            presentation.cancelledMode()
        }
    }

    /** Cancel only this Activity's rip engine, never its service-owned playback engine. */
    fun onDestroyed() {
        destroyed = true
        ctdbMediaChanged(null)
        visible = false
        cancelDeferredStart()
        startAllowed = false
        startGeneration++
        cancelWorker()
    }
}
