package org.open2352.player.ui.ripping

import android.content.Context
import android.content.Intent
import android.os.Handler
import org.open2352.player.R
import org.open2352.player.engine.CdPlayer
import org.open2352.player.rip.RipEngine
import org.open2352.player.rip.RipSummary
import org.open2352.player.scsi.Drive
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
        observer = null
        presentation = Detached
        busy = { driveOccupied }
        beforeBegin = { false }
        onWorkerIdle = {}
        outputAccess = null
        visible = false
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
    private class Job(val toc: Toc, val options: RipOptions, val drive: Drive) {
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
    val driveOccupied: Boolean get() = job != null || synchronized(borrowedDrives) {
        playback.driveForRip()?.let { borrowedDrives.contains(it) } == true
    }
    companion object {
        private val borrowedDrives = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Drive, Boolean>())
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

    private fun validStart(): Boolean {
        val snapshot = pendingStart ?: return false
        return playback.toc() === snapshot.toc && playback.driveForRip() === snapshot.drive &&
            playback.speedSnapshot()?.generation == snapshot.speedGeneration && options == snapshot.options &&
            snapshot.rows.size == rows().size && rows().indices.all { rows()[it] === snapshot.rows[it] } &&
            options.speed in intArrayOf(0, 4, 8, 16, 24, 32, 48)
    }

    fun onVisible() {
        if (destroyed) return
        visible = true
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

    fun commitOptions(committed: RipOptions) {
        options = committed
        ripConfirmed = true
    }

    fun appliedOptions() {
        presentation.toast(context.getString(R.string.toast_job_set_fmt, options.jobLine(context)))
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
            val currentJob = Job(toc, options, drive)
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
            val mediaGeneration = playback.speedSnapshot()?.generation ?: request
            currentJob.mediaGeneration = mediaGeneration
            // Capture only on the exclusive worker, then pass the same immutable snapshot to JNI.
            var evaluation: org.open2352.player.rip.secure.CacheEvaluationBinding? = null
            val taskBudget = org.open2352.player.rip.secure.NativeTaskBudget()
            val worker = engine!!
            worker.setTaskBudget(taskBudget)
            val probeExtents = toc.tracks.mapIndexedNotNull { index, track ->
                if (track.audio) org.open2352.player.rip.secure.CacheProbeExtent(track.startLba, track.endLba, index) else null
            }.toList()
            engine!!.setSecurePreflight {
                if (worker.isCancelled()) return@setSecurePreflight org.open2352.player.rip.secure.TrackQualityReport(2, 12, 0, 0, 1)
                if (playback.toc() !== toc || playback.driveForRip() !== drive ||
                    (playback.speedSnapshot()?.generation ?: request) != mediaGeneration)
                    return@setSecurePreflight org.open2352.player.rip.secure.TrackQualityReport(2, 17, 0, 0, 1)
                evaluation = cacheEvaluations.evaluate(org.open2352.player.rip.secure.CacheEvaluationRequest(
                    drive, mediaGeneration, probeExtents, taskBudget,
                    { if (playback.toc() === toc && playback.driveForRip() === drive)
                        playback.speedSnapshot()?.generation ?: request else -1L }, worker::isCancelled))
                evaluation?.localProbe?.let(worker::recordCacheProbe)
                if (evaluation?.localProbe?.assessment?.termination in listOf(8, 10, 11, 17))
                    mainHandler.post { playback.invalidateRipMedia(drive) }
                if (playback.toc() !== toc || playback.driveForRip() !== drive ||
                    (playback.speedSnapshot()?.generation ?: request) != mediaGeneration)
                    org.open2352.player.rip.secure.TrackQualityReport(2, 17, 0, 0, 1)
                else evaluation?.preflight(mediaGeneration, org.open2352.player.rip.secure.PublicationPolicy.AllowLocalConsistency)
                    ?: if (evaluation == null) org.open2352.player.rip.secure.TrackQualityReport(2, 0, 0, 0, 1) else null
            }
            val comparison = currentJob.options.mode == org.open2352.player.rip.secure.ExtractionMode.ComparisonUnverified
            blockedMessage = if (comparison) context.getString(R.string.rip_mode_comparison) else null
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
            if (accepts(candidate)) candidate.result = result
        }
        override fun onMediaInvalidated() {
            // Even a presentation-cancelled job must invalidate its own loan, never a replacement.
            playback.invalidateRipMedia(candidate.drive)
        }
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
        visible = false
        startAllowed = false
        startGeneration++
        cancelWorker()
    }
}
