package org.open2352.player.engine

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.open2352.player.scsi.Drive
import org.open2352.player.scsi.DriveSpeedSnapshot
import org.open2352.player.scsi.ScsiException
import org.open2352.player.scsi.SessionProof
import org.open2352.player.scsi.Toc
import org.open2352.player.usb.BotTransport
import java.util.Random

/** CD reader and AudioTrack workers; callbacks are posted to the main thread. */
open class CdPlayer(l: Listener?) {
    interface Listener {
        fun onState(state: Int)
        fun onTrackList(toc: Toc?)
        fun onProgress(trackIndex: Int, secInTrack: Int, trackTotalSec: Int)
        fun onTrackChanged(trackIndex: Int)
        fun onError(message: String?)
        fun onPlaybackPositionStatus(unverified: Boolean) {}
    }

    private val listener: Listener
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ctrl = java.lang.Object()
    // Only audio publication/flush owns this lock; never block on it under ctrl.
    private val audioPublication = java.util.concurrent.locks.ReentrantLock()
    private var flushPending = false
    @Volatile private var audioOwnershipFailure: Throwable? = null

    private fun withAudioSink(action: (AudioSink) -> Unit) {
        audioPublication.lock()
        try { audioTrack?.let(action) }
        finally { audioPublication.unlock() }
    }

    private fun flushAudioIfAvailable() {
        if (!audioPublication.tryLock()) return
        try {
            while (true) {
                val at = synchronized(ctrl) {
                    if (!flushPending) return
                    flushPending = false
                    audioTrack
                }
                at?.pause()
                at?.flush()
            }
        } finally { audioPublication.unlock() }
    }
    private val ring = PcmRingBuffer(RING_CAPACITY)
    @Volatile open var state: Int = STATE_IDLE
        protected set
    @Volatile private var released = false
    @Volatile private var playRequest = false
    @Volatile private var endOfDiscData = false
    @Volatile private var playMode = MODE_SEQUENCE
    private val random = Random()
    private var shuffleOrder: IntArray? = null
    private var shufflePos = -1
    private var transport: BotTransport? = null
    open var drive: Drive? = null
        protected set
    @Volatile open var toc: Toc? = null
        protected set
    @Volatile open var speedSnapshot: DriveSpeedSnapshot? = null
        protected set
    @Volatile private var discWatchThread: Thread? = null
    private var readThread: Thread? = null
    @Volatile private var readerStopping = false
    private var audioThread: Thread? = null
    private var audioTrack: AudioSink? = null
    private var audioSinkFactory: () -> AudioSink = { AudioTrackSink.create() }

    /** Configure before workers are published. */
    fun setAudioSinkFactory(factory: () -> AudioSink) = synchronized(ctrl) {
        check(audioTrack == null && readThread == null && audioThread == null)
        audioSinkFactory = factory
    }
    @Volatile private var readLba = 0
    @Volatile private var baseLba = 0
    @Volatile private var playedBytes = 0L
    @Volatile private var prebuffered = false
    @Volatile open var currentTrackIndex = -1
        protected set
    @Volatile private var connectionGeneration = 0L
    private var playbackReaderFactory: ((Drive, Toc, Long) -> org.open2352.player.rip.secure.PlaybackReader)? = null
    @Volatile private var activePlaybackReader: org.open2352.player.rip.secure.PlaybackReader? = null

    /** Configure before connection/worker publication, never while reading. */
    @Synchronized open fun setPlaybackReaderFactory(factory: (Drive, Toc, Long) -> org.open2352.player.rip.secure.PlaybackReader) {
        check(readThread == null)
        playbackReaderFactory = factory
    }

    // Optional, memory-only grant. Never request or restore consent on a USB worker.
    private var sessionRevision: (() -> Long?)? = null
    internal fun setSessionProbe(revision: () -> Long?) {
        check(connectionGeneration == 0L && !released && sessionRevision == null)
        sessionRevision = revision
    }

    @Volatile private var idleSessionWorker: Thread? = null
    internal val sessionProbeBusy: Boolean get() = idleSessionWorker != null

    /** Called by the service under its reservation lock, never by a network worker.
     * A stopped UI is not enough: reject even apparently idle playback threads until
     * their ownership has ended. Reconnect/eject and release retain their barriers. */
    internal fun requestIdleSession(expected: Toc, revision: Long,
                                    complete: (org.open2352.player.scsi.SessionProof) -> Unit): Boolean = synchronized(ctrl) {
        val d = drive ?: return false
        val id = connectionGeneration
        fun current() = !released && connectionGeneration == id && drive === d && toc === expected &&
            speedSnapshot?.generation == id && state == STATE_READY && !playRequest
        if (!current() || id <= 0 || revision <= 0 || sessionRevision?.invoke() != revision ||
            sessionProbeBusy || readThread != null || audioThread != null || sinkConstructions.isNotEmpty() ||
            discWatchThread != null || ejectThread?.isAlive == true || audioOwnershipFailure != null ||
            !org.open2352.player.scsi.SessionInfo.candidate(expected.discSnapshot) ||
            expected.hasSingleSessionProof(id, revision)) return false
        val worker = Thread({
            var proof = SessionProof.SKIPPED
            var watchGeneration: Long? = null
            var canPoll = true
            try {
                synchronized(connectionLifecycle) {
                    if (!current()) return@Thread
                    proof = try {
                        d.probeSingleSession(expected.discSnapshot, ::current) { sessionRevision?.invoke() == revision }
                    } catch (failure: ScsiException) {
                        // A lost/unsafe backend is not a newly inserted disc.
                        canPoll = failure.sessionInvalidation() == ScsiException.SessionInvalidation.MEDIA_REVALIDATION
                        if (failure.fault == org.open2352.player.scsi.ScsiFault.CANCELLED)
                            SessionProof.SKIPPED else SessionProof.STALE
                    }
                    synchronized(ctrl) {
                        if (!current()) return@Thread
                        if (proof == SessionProof.STALE) {
                            invalidateMedia(d)
                            if (canPoll) watchGeneration = connectionGeneration
                        } else if (proof == SessionProof.SINGLE) bindSession(d, expected, id, revision)
                    }
                }
            } finally {
                synchronized(ctrl) {
                    idleSessionWorker = null
                    if (!released && drive === d && connectionGeneration == watchGeneration && toc == null &&
                        discWatchThread == null && audioOwnershipFailure == null && connectionCleanupFailures.isEmpty()) {
                        startDiscWatcher()
                    }
                    mainHandler.post {
                        if (current() && sessionRevision?.invoke() == revision) complete(proof)
                    }
                }
            }
        }, "cd-session")
        idleSessionWorker = worker
        try { worker.start(); true } catch (_: RuntimeException) { idleSessionWorker = null; false }
    }

    /** Called off the UI thread after initialization, before TOC publication and
     * outside ctrl. Only an independent format-1 read plus layout recheck is proof. */
    private fun probeSession(d: Drive, t: Toc, identity: Long, current: () -> Boolean): Long? {
        val authorized = sessionRevision ?: return null
        if (identity <= 0 || !current()) return null
        val revision = authorized()?.takeIf { it > 0 } ?: return null
        val result = d.probeSingleSession(t.discSnapshot, current) { authorized() == revision }
        if (!current()) return null
        if (result == SessionProof.STALE) {
            throw ScsiException("Disc layout changed during TOC acquisition", fault = org.open2352.player.scsi.ScsiFault.PROTOCOL)
        }
        return revision.takeIf { result == SessionProof.SINGLE && authorized() == revision }
    }

    /** The TOC may outlive its player. Do not let retained album data pin the USB backend. */
    private fun bindSession(d: Drive, t: Toc, identity: Long, revision: Long?) {
        if (revision == null || sessionRevision?.invoke() != revision) return
        val owner = java.lang.ref.WeakReference(this)
        val source = java.lang.ref.WeakReference(d)
        t.bindSingleSession(identity, revision) {
            val live = owner.get()
            val original = source.get()
            live != null && original != null && !live.released && live.connectionGeneration == identity &&
                live.drive === original && live.toc === t && live.speedSnapshot?.generation == identity &&
                live.sessionRevision?.invoke() == revision
        }
    }

    @Volatile private var unverifiedPositionIdentity: Pair<Long, Int>? = null
    val playbackPositionUnverified: Boolean
        get() = unverifiedPositionIdentity == Pair(connectionGeneration, seekGen)

    /** Called under ctrl only after this segment's PCM publication. */
    private fun publishPositionStatus(unverified: Boolean) {
        val identity = Pair(connectionGeneration, seekGen)
        val changed = playbackPositionUnverified != unverified
        unverifiedPositionIdentity = if (unverified) identity else null
        if (changed) mainHandler.post {
            if (!released && identity == Pair(connectionGeneration, seekGen))
                listener.onPlaybackPositionStatus(playbackPositionUnverified)
        }
    }

    private var seekGen = 0
    private var lastProgressMs = 0L

    init {
        if (l == null) throw IllegalArgumentException("listener == null")
        listener = l
    }

    @Volatile private var releaseThread: Thread? = null
    private val retirementComplete = java.util.concurrent.CountDownLatch(1)

    class RetirementOutcome internal constructor(val backendClosed: Boolean, failures: List<Throwable>) {
        val failures: List<Throwable> = java.util.Collections.unmodifiableList(ArrayList(failures))
        internal val allowsReconnect: Boolean get() = backendClosed && failures.isEmpty()
    }

    @Volatile var retirementOutcome: RetirementOutcome? = null
        private set
    private var retirementAncestor: CdPlayer? = null
    private var retirementDependencyBound = false

    /** Metadata only: bind before publication; late startup cannot replace this dependency. */
    internal fun bindRetirementDependency(previous: CdPlayer?) = synchronized(ctrl) {
        if (!released && !retirementDependencyBound) {
            retirementAncestor = previous
            retirementDependencyBound = true
        }
    }
    private var retirementErrorPosted = false
    private val connectionCleanupFailures = ArrayList<Throwable>()

    /** Exists from construction, before any service can expose this identity as retiring. */
    private fun awaitRetirement() {
        var interrupted = false
        while (true) {
            try { retirementComplete.await(); break }
            catch (_: InterruptedException) { interrupted = true }
        }
        if (interrupted) Thread.currentThread().interrupt()
    }

    open fun connectAfterRelease(previous: CdPlayer?, mgr: UsbManager?, dev: UsbDevice?) {
        bindRetirementDependency(previous)
        val ancestor: CdPlayer?
        val identity = synchronized(ctrl) {
            if (released) return
            ancestor = retirementAncestor
            speedSnapshot = null
            ++connectionGeneration
        }
        val proceed = {
            ancestor?.awaitRetirement()
            synchronized(ctrl) {
                if (!released && connectionGeneration == identity) {
                    val outcome = ancestor?.retirementOutcome
                    if (ancestor == null || outcome?.allowsReconnect == true) connect(mgr, dev)
                    else if (!retirementErrorPosted) {
                        retirementErrorPosted = true
                        publishState(STATE_ERROR)
                        postError("Backend retirement failed: " + (outcome?.failures?.joinToString("; ") { it.toString() }
                            ?.takeIf { it.isNotEmpty() } ?: "backend closure unconfirmed"))
                    }
                }
            }
        }
        if (ancestor == null || ancestor.retirementComplete.count == 0L) proceed()
        else {
            val handoff = Thread({ proceed() }, "cd-reconnect-handoff")
            synchronized(ctrl) {
                if (released || connectionGeneration != identity) return
                connectWorkers.add(handoff)
                handoff.start()
            }
        }
    }

    private val connectionLifecycle = Any()
    private val connectWorkers = mutableListOf<Thread>()
    // Detached watcher ownership remains visible until actual return or terminal retirement.
    private val retirementParticipants = mutableListOf<Thread>()

    open fun connect(mgr: UsbManager?, dev: UsbDevice?) {
        val identity = synchronized(ctrl) {
            if (released) return
            speedSnapshot = null
            ++connectionGeneration
        }
        val worker = Thread({
            synchronized(connectionLifecycle) {
                fun current() = !released && connectionGeneration == identity
                if (!current()) return@Thread
                if (synchronized(ctrl) { connectionCleanupFailures.isNotEmpty() || audioOwnershipFailure != null }) {
                    reportUnsafeConnection(identity, audioOwnershipFailure?.toString())
                    return@Thread
                }
                val cleanupCount = synchronized(ctrl) { connectionCleanupFailures.size }
                try { disconnectBackend(identity) } catch (failure: Throwable) {
                    synchronized(ctrl) {
                        // closeConnection records its own attempt; other disconnect stages do not.
                        if (connectionCleanupFailures.size == cleanupCount) connectionCleanupFailures.add(failure)
                    }
                    reportUnsafeConnection(identity)
                    return@Thread
                }
                if (!current()) return@Thread
                publishState(STATE_CONNECTING)
                var tr: BotTransport? = null
                var d: Drive? = null
                var installed = false
                var connectionFailure: ScsiException? = null
                try {
                    tr = BotTransport(mgr, dev)
                    d = Drive(tr)
                    dev?.let { d.captureUsbMetadata(it.vendorId, it.productId, it.deviceId) }
                    val t = d.beforeSnapshotInstalled {
                        inquiryWithRecovery(d, tr)
                        if (!current()) return@Thread
                        try { d.spinUp() } catch (e: ScsiException) {
                            if (e.invalidatesMediaSession()) throw e
                        }
                        d.waitReady(45)
                        if (!current()) return@Thread
                        d.setSpeedX(8)
                        // Speed setup may acknowledge a reset: verify readiness after it too.
                        d.waitReady(45)
                        publishState(STATE_READING_TOC)
                        d.readToc()
                    }
                    // Outside initialization: speed-query UA must invalidate, not be acknowledged.
                    val speed = d.querySpeedSnapshot(identity)
                    val proof = probeSession(d, t, identity, ::current)
                    synchronized(ctrl) {
                        if (!current()) return@Thread
                        bindSession(d, t, identity, proof)
                        speedSnapshot = speed
                        transport = tr; drive = d; toc = t; installed = true
                        val lba = if (t.trackCount() > 0) t.getTrack(0).startLba else 0
                        readLba = lba; baseLba = lba; currentTrackIndex = -1
                        postTrackList(t)
                        publishState(STATE_READY)
                    }
                } catch (e: ScsiException) {
                    connectionFailure = e
                    if (e is BotTransport.UnsafeConstructionCleanup) {
                        synchronized(ctrl) { connectionCleanupFailures.add(e.cleanupFailure) }
                    } else synchronized(ctrl) {
                        if (current() && isNoDisc(e) && d != null) {
                            transport = tr; drive = d; toc = null; currentTrackIndex = -1; installed = true
                            publishState(STATE_NO_DISC)
                            startDiscWatcher()
                        }
                    }
                } catch (failure: Throwable) {
                    synchronized(ctrl) { connectionCleanupFailures.add(failure) }
                } finally {
                    // Retain obsolete cleanup faults too, but select a terminal notification only
                    // after unpublished ownership is resolved. Early returns also run this block.
                    if (!installed) closeUninstalledBackend(d, tr)
                    synchronized(ctrl) {
                        if (connectionCleanupFailures.isNotEmpty()) {
                            reportUnsafeConnection(identity, connectionFailure?.message)
                        } else if (!installed && connectionFailure != null && current()) {
                            publishState(STATE_ERROR)
                            postError("连接光驱失败: " + connectionFailure?.message)
                        }
                    }
                }
            }
        }, "cd-connect")
        synchronized(ctrl) {
            if (released || connectionGeneration != identity) return
            connectWorkers.add(worker)
            worker.start()
        }
    }

    open fun playTrack(index: Int) {
        val t = toc
        if (released || audioOwnershipFailure != null || t == null || index < 0 || index >= t.trackCount()) return
        if (state != STATE_READY && state != STATE_PLAYING && state != STATE_PAUSED) return
        if (!ensureThreads()) return
        synchronized(ctrl) {
            seekLocked(t.getTrack(index).startLba)
            playRequest = true
            currentTrackIndex = index
            if (playMode == MODE_SHUFFLE) shuffleSyncToLocked(index)
            ctrl.notifyAll()
        }
        flushAudioIfAvailable()
        publishState(STATE_PLAYING)
        postTrackChanged(index)
    }

    open fun play() {
        if (released) return
        if (state == STATE_PAUSED) { resume(); return }
        if (state != STATE_READY) return
        playTrack(if (currentTrackIndex >= 0) currentTrackIndex else 0)
    }

    open val positionSeconds: Int
        get() = synchronized(ctrl) {
            val t = toc
            val index = currentTrackIndex
            if (t == null || index < 0 || index >= t.trackCount()) return@synchronized 0
            Math.max(0, ((baseLba + playedBytes / SECTOR_SIZE - t.getTrack(index).startLba) / SECTORS_PER_SEC).toInt())
        }

    open fun pause() {
        if (state != STATE_PLAYING) return
        synchronized(ctrl) { playRequest = false; ctrl.notifyAll() }
        withAudioSink { it.pause() }
        publishState(STATE_PAUSED)
    }

    open fun resume() {
        if (state != STATE_PAUSED || released || audioOwnershipFailure != null) return
        if (!ensureThreads()) return
        synchronized(ctrl) { playRequest = true; ctrl.notifyAll() }
        withAudioSink { it.play() }
        publishState(STATE_PLAYING)
    }

    /** Stop the reader and prove actual termination before handing Drive to another owner. */
    open fun awaitPlaybackStopped(): Boolean {
        if (Thread.currentThread().isInterrupted) return false
        if (Looper.myLooper() == Looper.getMainLooper() && synchronized(ctrl) {
                listOf(readThread, audioThread).any { it?.isAlive == true }
            }) return false
        val audio: Thread?
        val reader = synchronized(ctrl) {
            audio = audioThread
            playRequest = false
            readerStopping = true
            seekGen++
            ctrl.notifyAll()
            readThread
        }
        activePlaybackReader?.cancel()
        ring.abortAndClear()
        if (reader === Thread.currentThread() || audio === Thread.currentThread()) return false
        try {
            val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(1)
            val constructions = synchronized(ctrl) { sinkConstructions.toList() }
            for (construction in constructions) {
                if (construction.caller === Thread.currentThread()) return false
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0 || !construction.complete.await(remaining, java.util.concurrent.TimeUnit.NANOSECONDS)) {
                    synchronized(ctrl) {
                        if (audioOwnershipFailure == null) audioOwnershipFailure =
                            IllegalStateException("Playback construction deadline exhausted; ownership unsafe")
                    }
                    return false
                }
            }
            for (worker in listOfNotNull(reader, audio).distinct()) {
                val remaining = deadline - System.nanoTime()
                if (worker.isAlive && remaining > 0) worker.join(maxOf(1L, java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(remaining)))
                if (worker.isAlive) {
                    synchronized(ctrl) {
                        if (audioOwnershipFailure == null) audioOwnershipFailure =
                            IllegalStateException("Playback worker join deadline exhausted; ownership unsafe")
                    }
                    return false
                }
            }
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
        }
        ring.reset()
        return reader?.isAlive != true && audio?.isAlive != true && audioOwnershipFailure == null
    }

    open fun stopPlayback() {
        if (state != STATE_PLAYING && state != STATE_PAUSED) return
        synchronized(ctrl) {
            playRequest = false
            var lba = baseLba
            val t = toc
            if (t != null && currentTrackIndex >= 0 && currentTrackIndex < t.trackCount()) lba = t.getTrack(currentTrackIndex).startLba
            seekLocked(lba)
            ctrl.notifyAll()
        }
        flushAudioIfAvailable()
        publishState(STATE_READY)
    }

    open fun seekTo(secInTrack: Int) {
        val t = toc
        if (released || audioOwnershipFailure != null || t == null) return
        if (state != STATE_PLAYING && state != STATE_PAUSED) return
        val idx = if (currentTrackIndex >= 0) currentTrackIndex else 0
        val tr = t.getTrack(idx)
        var lba = tr.startLba + secInTrack * SECTORS_PER_SEC
        if (lba >= tr.endLba) lba = tr.endLba - 1
        if (lba < tr.startLba) lba = tr.startLba
        if (!ensureThreads()) return
        synchronized(ctrl) { seekLocked(lba) }
        flushAudioIfAvailable()
    }

    open fun next() {
        val t = toc ?: return
        if (playMode == MODE_SHUFFLE) {
            val idx = synchronized(ctrl) { shuffleNextLocked(t.trackCount()) }
            playTrack(idx)
            return
        }
        val idx = if (currentTrackIndex < 0) 0 else currentTrackIndex + 1
        if (idx < t.trackCount()) playTrack(idx)
    }

    open fun prev() {
        val t = toc ?: return
        val idx = currentTrackIndex
        if (idx >= 0 && idx < t.trackCount() && (state == STATE_PLAYING || state == STATE_PAUSED)) {
            val playedSec = ((baseLba + playedBytes / SECTOR_SIZE - t.getTrack(idx).startLba) / SECTORS_PER_SEC).toInt()
            if (playedSec >= 3) { seekTo(0); return }
        }
        if (playMode == MODE_SHUFFLE) {
            val target = synchronized(ctrl) {
                ensureShuffleOrderLocked(t.trackCount())
                if (shufflePos > 0) shuffleOrder!![shufflePos - 1] else if (idx >= 0 && idx < t.trackCount()) idx else 0
            }
            playTrack(target)
            return
        }
        playTrack(Math.max(0, idx - 1))
    }

    private var ejectThread: Thread? = null

    open fun eject() {
        val d: Drive
        val identity: Long
        synchronized(ctrl) {
            d = drive ?: return
            if (released || ejectThread?.isAlive == true) return
            identity = ++connectionGeneration
            speedSnapshot = null
        }
        if (state == STATE_PLAYING || state == STATE_PAUSED) stopPlayback()
        synchronized(ctrl) { toc = null; currentTrackIndex = -1; shuffleOrder = null; shufflePos = -1 }
        publishState(STATE_NO_DISC)
        val worker = Thread({
            synchronized(connectionLifecycle) {
                val watcher = synchronized(ctrl) { val old = discWatchThread; discWatchThread = null; old }
                if (!awaitPlaybackStopped()) return@Thread
                joinQuietly(watcher)
                if (released || connectionGeneration != identity || drive !== d) return@Thread
                try { d.eject() } catch (e: ScsiException) {
                    if (!released && connectionGeneration == identity) postError("弹出失败: " + e.message)
                }
                synchronized(ctrl) {
                    if (drive === d && !released && connectionGeneration == identity) startDiscWatcher()
                }
            }
        }, "cd-eject")
        synchronized(ctrl) {
            if (released || connectionGeneration != identity) return
            ejectThread = worker; worker.start()
        }
    }

    /** Identity-only invalidation; does not close or interrupt a loan worker's backend. */
    open fun invalidateMedia(drive: Drive) {
        val identity = synchronized(ctrl) {
            if (released || this.drive !== drive) return
            connectionGeneration++
            seekGen++
            speedSnapshot = null
            toc = null
            currentTrackIndex = -1
            playRequest = false
            ctrl.notifyAll()
            connectionGeneration
        }
        ring.abortAndClear()
        mainHandler.post {
            if (!released && connectionGeneration == identity && toc == null) {
                listener.onTrackList(null)
                publishState(STATE_NO_DISC)
            }
        }
    }

    open fun release() {
        synchronized(ctrl) {
            if (released) return
            released = true; connectionGeneration++
            speedSnapshot = null
        }
        activePlaybackReader?.cancel()
        val watcher = synchronized(ctrl) { val old = discWatchThread; discWatchThread = null; old }
        synchronized(ctrl) { playRequest = false; ctrl.notifyAll() }
        ring.abortAndClear()
        val reader = synchronized(ctrl) { readThread }
        val audio = synchronized(ctrl) { audioThread }
        val constructions = synchronized(ctrl) { sinkConstructions.toList() }
        val connections = synchronized(ctrl) {
            (connectWorkers.toList() + listOfNotNull(ejectThread, idleSessionWorker) + retirementParticipants).distinct()
        }
        val cleanup = {
            val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(1)
            for (construction in constructions) {
                var interrupted = false
                try {
                    val remaining = deadline - System.nanoTime()
                    if (remaining <= 0 || !construction.complete.await(remaining, java.util.concurrent.TimeUnit.NANOSECONDS)) {
                        synchronized(ctrl) {
                            if (audioOwnershipFailure == null) audioOwnershipFailure =
                                IllegalStateException("Playback construction retirement deadline exhausted; ownership unsafe")
                        }
                    }
                } catch (_: InterruptedException) { interrupted = true }
                while (construction.complete.count != 0L) {
                    try { construction.complete.await() }
                    catch (_: InterruptedException) { interrupted = true }
                }
                if (interrupted) Thread.currentThread().interrupt()
            }
            val workers = connections + listOfNotNull(reader, audio, watcher)
            for (worker in workers) {
                if (worker === Thread.currentThread()) continue
                try {
                    val remaining = deadline - System.nanoTime()
                    if (worker.isAlive && remaining > 0)
                        worker.join(maxOf(1L, java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(remaining)))
                } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
                if (worker.isAlive) synchronized(ctrl) {
                    if (audioOwnershipFailure == null) audioOwnershipFailure =
                        IllegalStateException("Playback retirement join deadline exhausted; ownership unsafe")
                }
                // Timeout is only a diagnostic: this owned continuation still proves actual return.
                joinQuietly(worker)
            }
            val ancestor = synchronized(ctrl) { retirementAncestor }
            ancestor?.awaitRetirement()
            val failures = synchronized(ctrl) { ArrayList(connectionCleanupFailures) }
            audioOwnershipFailure?.let { failures.add(it) }
            val connectionClosed = failures.isEmpty()
            var backendClosed = false
            try {
                backendClosed = finishRelease(failures) && connectionClosed
            } catch (failure: Throwable) {
                failures.add(failure)
            } finally {
                if (ancestor != null) {
                    val inherited = ancestor.retirementOutcome
                    backendClosed = backendClosed && inherited?.backendClosed == true
                    inherited?.failures?.let { failures.addAll(it) }
                }
                audioOwnershipFailure?.let { failures.add(it) }
                retirementOutcome = RetirementOutcome(backendClosed, failures.distinct())
                retirementComplete.countDown()
            }
        }
        // Cleanup is always owned: neither a lock-state observation nor worker absence
        // proves that the next sink/backend call will return within the caller's budget.
        run {
            val worker = Thread({ cleanup() }, "cd-release")
            releaseThread = worker
            try { worker.start() } catch (failure: Throwable) {
                // Workers may still own the backend: never attempt unsafe closure or authorize reopen.
                retirementOutcome = RetirementOutcome(false, listOf(failure))
                // No cleanup worker means no actual completion proof; retain the barrier.
            }
            if (!Thread.currentThread().isInterrupted && Looper.myLooper() != Looper.getMainLooper()) {
                try {
                    worker.join(1000)
                    if (worker.isAlive) synchronized(ctrl) {
                        if (audioOwnershipFailure == null) audioOwnershipFailure =
                            IllegalStateException("Playback retirement join deadline exhausted; ownership unsafe")
                    }
                } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
            }
            return
        }
    }

    private fun finishRelease(failures: MutableList<Throwable>): Boolean {
        synchronized(ctrl) { readThread = null; audioThread = null }
        audioPublication.lock()
        try {
            val at = synchronized(ctrl) { val old = audioTrack; audioTrack = null; old }
            if (at != null) disposeSink(at, failures)
        } finally { audioPublication.unlock() }
        var backendClosed = false
        try { closeConnection(); backendClosed = true } catch (failure: Throwable) { failures.add(failure) }
        toc = null
        try { publishState(STATE_IDLE) } catch (failure: Throwable) { failures.add(failure) }
        return backendClosed
    }

    open fun setPlayMode(mode: Int) {
        if (mode < MODE_SEQUENCE || mode > MODE_SHUFFLE) throw IllegalArgumentException("invalid play mode: $mode")
        synchronized(ctrl) {
            if (playMode == mode) return
            playMode = mode
            val t = toc
            if (mode == MODE_SHUFFLE) {
                shuffleOrder = null
                shufflePos = -1
                if (t != null && currentTrackIndex >= 0 && currentTrackIndex < t.trackCount()) {
                    ensureShuffleOrderLocked(t.trackCount())
                    shuffleSyncToLocked(currentTrackIndex)
                }
            }
            if (endOfDiscData && t != null && readLba < rangeEndLocked(t)) endOfDiscData = false
            ctrl.notifyAll()
        }
    }
    open fun getPlayMode(): Int = playMode

    /** Caller holds ctrl; deliberately does not change playRequest or autoplay. */
    private fun seekLocked(lba: Int) {
        seekGen++
        unverifiedPositionIdentity = null
        val positionIdentity = Pair(connectionGeneration, seekGen)
        mainHandler.post {
            if (!released && positionIdentity == Pair(connectionGeneration, seekGen))
                listener.onPlaybackPositionStatus(playbackPositionUnverified)
        }
        ring.abortAndClear()
        readLba = lba
        baseLba = lba
        playedBytes = 0
        endOfDiscData = false
        prebuffered = false
        ring.reset()
        flushPending = true
        ctrl.notifyAll()
    }

    private class SinkConstruction {
        val caller = Thread.currentThread()
        val complete = java.util.concurrent.CountDownLatch(1)
    }
    private val sinkConstructions = mutableListOf<SinkConstruction>()

    private fun ensureThreads(): Boolean {
        val snapshot: RangeSnapshot
        val factory: () -> AudioSink
        val reservation: SinkConstruction
        synchronized(ctrl) {
            if (released || audioOwnershipFailure != null || sessionProbeBusy) return false
            if (audioTrack != null) {
                if (readThread == null) { readerStopping = false; readThread = Thread(readerRunnable, "cd-reader"); readThread!!.start() }
                if (audioThread == null) { audioThread = Thread(audioRunnable, "cd-audio"); audioThread!!.start() }
                return true
            }
            if (readThread == null && audioThread == null) readerStopping = false
            snapshot = rangeSnapshotLocked()
            factory = audioSinkFactory
            reservation = SinkConstruction()
            sinkConstructions.add(reservation)
        }
        try {
            audioPublication.lock()
            try {
                val needsSink = synchronized(ctrl) { audioTrack == null && snapshotCurrentLocked(snapshot) }
                if (needsSink) {
                    val created = factory()
                    val installed = synchronized(ctrl) {
                        if (snapshotCurrentLocked(snapshot) && audioOwnershipFailure == null && audioTrack == null) {
                            audioTrack = created
                            true
                        } else false
                    }
                    if (!installed) {
                        val failures = ArrayList<Throwable>()
                        disposeSink(created, failures)
                        synchronized(ctrl) { connectionCleanupFailures.addAll(failures) }
                        return false
                    }
                }
                synchronized(ctrl) {
                    if (!snapshotCurrentLocked(snapshot) || audioTrack == null || audioOwnershipFailure != null) return false
                    if (readThread == null) { readerStopping = false; readThread = Thread(readerRunnable, "cd-reader"); readThread!!.start() }
                    if (audioThread == null) { audioThread = Thread(audioRunnable, "cd-audio"); audioThread!!.start() }
                    return true
                }
            } finally { audioPublication.unlock() }
        } catch (failure: Throwable) {
            synchronized(ctrl) { if (audioOwnershipFailure == null) audioOwnershipFailure = failure }
            if (!released) fail("Audio sink construction failure: $failure")
            return false
        } finally {
            synchronized(ctrl) {
                reservation.complete.countDown()
                sinkConstructions.remove(reservation)
                ctrl.notifyAll()
            }
        }
    }

    /** Caller owns audioPublication, never ctrl; release is attempted even if stop fails. */
    private fun disposeSink(sink: AudioSink, failures: MutableList<Throwable>) {
        for (operation in listOf<() -> Unit>({ sink.stop() }, { sink.release() })) {
            try { operation() } catch (failure: Throwable) {
                failures.add(failure)
                synchronized(ctrl) { if (audioOwnershipFailure == null) audioOwnershipFailure = failure }
            }
        }
    }

    private val readerRunnable = Runnable {
      try {
       while (true) {
        var playbackReader: org.open2352.player.rip.secure.PlaybackReader? = null
        var readerGeneration = -1
        var terminalFailure: Throwable? = null
        var terminalIdentity = synchronized(ctrl) { Triple(connectionGeneration, seekGen, playMode) }
        var pauseOnFailure = false
        var removedMedia: Pair<Drive, Long>? = null
        fun pump() {
            while (true) {
                synchronized(ctrl) {
                    while (!released && !readerStopping && !playRequest) {
                        try { ctrl.wait() } catch (_: InterruptedException) {}
                    }
                    if (released || readerStopping) return
                }
                val t = toc
                val d = drive
                if (t == null || d == null) { sleepMs(100); continue }
                if (endOfDiscData) { sleepMs(200); continue }
                if (ring.freeSpace() < READ_SECTORS * SECTOR_SIZE) { sleepMs(20); continue }
                val gen: Int
                val lba: Int
                val sectors: Int
                val ringEpoch: Long
                val mediaIdentity: Long
                synchronized(ctrl) {
                    ringEpoch = ring.epoch()
                    mediaIdentity = connectionGeneration
                    gen = seekGen
                    lba = readLba
                    sectors = Math.min(READ_SECTORS, rangeEndLocked(t) - lba)
                    terminalIdentity = Triple(mediaIdentity, gen, playMode)
                }
                if (sectors <= 0) {
                    synchronized(ctrl) { endOfDiscData = true; ctrl.notifyAll() }
                    continue
                }
                try {
                    val factory = playbackReaderFactory
                    if (playbackReader == null && factory != null) {
                        playbackReader = factory(d, t, connectionGeneration)
                        activePlaybackReader = playbackReader
                        if (released || readerStopping) playbackReader.cancel()
                    }
                    if (playbackReader != null && readerGeneration != gen) {
                        playbackReader.reset()
                        readerGeneration = gen
                    }
                    val queued = ring.available() / SECTOR_SIZE
                    // No audio is consumed until prebuffering completes. Allow the same
                    // bounded preparation window for every prebuffer read, not only the first.
                    // Native publication reserves 100ms; USB remains capped at 5000ms.
                    val exhaustion = System.nanoTime() / 1_000_000L +
                        if (!prebuffered) 5100L else queued * 1000L / SECTORS_PER_SEC
                    val data = playbackReader?.read(lba, sectors, queued, exhaustion)
                        ?: d.readCd(lba, sectors)
                    // A verified reader may omit a bounded frame tail only on the block that
                    // ends the playback range; anything else is a short read.
                    val omitted = if (data == null) -1 else sectors * SECTOR_SIZE - data.size
                    val tailOk = playbackReader != null && lba + sectors == synchronized(ctrl) { rangeEndLocked(t) } &&
                        omitted % 4 == 0 &&
                        omitted / 4 <= org.open2352.player.rip.secure.NativePlaybackReader.MAXIMUM_TAIL_SHORTFALL_FRAMES
                    if (data == null || omitted < 0 || (omitted != 0 && !tailOk))
                        throw ScsiException("READ CD 返回长度不符", fault = org.open2352.player.scsi.ScsiFault.SHORT_DATA)
                    synchronized(ctrl) {
                        if (released || readerStopping) return
                        if (gen == seekGen && mediaIdentity == connectionGeneration && drive === d && toc === t &&
                            ring.writeIfCurrent(data, ringEpoch)) {
                            readLba = lba + sectors
                            publishPositionStatus(playbackReader?.positionUnverified == true)
                        }
                    }
                } catch (_: InterruptedException) {
                    // seek/stop aborted the ring; reevaluate.
                } catch (e: ScsiException) {
                    if (synchronized(ctrl) { terminalIdentity != Triple(connectionGeneration, seekGen, playMode) }) {
                        terminalFailure = e
                        return
                    }
                    if (!released && e.invalidatesMediaSession()) {
                        // Capture only this playback worker's invalidation. Generic invalidation
                        // is also used by extraction and must not launch competing drive I/O.
                        synchronized(ctrl) {
                            if (!released && drive === d && connectionGeneration == mediaIdentity) {
                                invalidateMedia(d)
                                removedMedia = Pair(d, connectionGeneration)
                            }
                        }
                    }
                    terminalFailure = e
                    pauseOnFailure = playbackReader != null
                    return
                }
            }
        }
        try { pump() } catch (failure: Throwable) {
            terminalFailure = failure
        } finally {
            try { playbackReader?.workerFinished() }
            catch (cleanupFailure: Throwable) {
                synchronized(ctrl) {
                    connectionCleanupFailures.add(cleanupFailure)
                    if (audioOwnershipFailure == null) audioOwnershipFailure = cleanupFailure
                }
                if (terminalFailure == null) terminalFailure = cleanupFailure
                else if (terminalFailure !== cleanupFailure) terminalFailure!!.addSuppressed(cleanupFailure)
                pauseOnFailure = false
                terminalIdentity = synchronized(ctrl) { Triple(connectionGeneration, seekGen, playMode) }
            }
            try {
                val failure = terminalFailure
                val claimed = synchronized(ctrl) {
                    if (failure != null && !released && (audioOwnershipFailure != null || terminalIdentity == Triple(connectionGeneration, seekGen, playMode))) {
                        terminalIdentity = Triple(connectionGeneration, seekGen, playMode)
                        playRequest = false
                        state = if (pauseOnFailure) STATE_PAUSED else STATE_ERROR
                        ctrl.notifyAll()
                        rangeSnapshotLocked()
                    } else null
                }
                if (failure != null && claimed != null) {
                    try {
                        audioPublication.lock()
                        try {
                            val sink = synchronized(ctrl) { if (snapshotCurrentLocked(claimed)) audioTrack else null }
                            sink?.pause()
                        } finally { audioPublication.unlock() }
                    } catch (cleanupFailure: Throwable) {
                        synchronized(ctrl) {
                            connectionCleanupFailures.add(cleanupFailure)
                            if (audioOwnershipFailure == null) audioOwnershipFailure = cleanupFailure
                            playRequest = false
                            state = STATE_ERROR
                            terminalIdentity = Triple(connectionGeneration, seekGen, playMode)
                            ctrl.notifyAll()
                        }
                        if (failure !== cleanupFailure) failure.addSuppressed(cleanupFailure)
                        pauseOnFailure = false
                    }
                    val event = synchronized(ctrl) {
                        if (!released && terminalIdentity == Triple(connectionGeneration, seekGen, playMode)) {
                            if (!pauseOnFailure) { ring.abortAndClear(); ring.reset() }
                            Pair(rangeSnapshotLocked(), state)
                        } else null
                    }
                    if (event != null) mainHandler.post {
                        if (!released && synchronized(ctrl) { playbackEventCurrentLocked(event.first) }) {
                            listener.onState(event.second)
                            listener.onError("Playback reader terminated: " + failure.toString() +
                                failure.suppressed.joinToString("") { "; cleanup: $it" })
                        }
                    }
                }
            } finally { activePlaybackReader = null }
        }
        val retryCurrent = synchronized(ctrl) {
            val retry = terminalFailure != null && terminalIdentity != Triple(connectionGeneration, seekGen, playMode) &&
                !released && !readerStopping && playRequest && audioOwnershipFailure == null
            if (!retry && readThread === Thread.currentThread()) readThread = null
            retry
        }
        if (!retryCurrent) {
            removedMedia?.let { (removedDrive, identity) ->
                synchronized(ctrl) {
                    // Native cleanup has returned; no further drive commands come from
                    // this reader. Reconnect/eject/release own any newer generation.
                    if (!released && !readerStopping && drive === removedDrive &&
                        connectionGeneration == identity && toc == null &&
                        audioOwnershipFailure == null && connectionCleanupFailures.isEmpty() &&
                        discWatchThread == null) startDiscWatcher()
                }
            }
            break
        }
       }
      } finally {
          synchronized(ctrl) {
              if (readThread === Thread.currentThread()) readThread = null
              ctrl.notifyAll()
          }
      }
    }

    private val audioRunnable = Runnable {
        val buf = ByteArray(AUDIO_CHUNK)
        var off = 0
        var len = 0
        var genAtRead = -1
        var rangeAtRead: RangeSnapshot? = null
        try {
            while (true) {
                synchronized(ctrl) {
                    while (!released && !readerStopping && !playRequest) {
                        try { ctrl.wait() } catch (_: InterruptedException) {}
                    }
                    if (released || readerStopping) return@Runnable
                }
                if (!prebuffered) {
                    val enough = ring.available() >= PREBUFFER_BYTES || (endOfDiscData && ring.available() > 0)
                    if (!enough) { sleepMs(50); continue }
                    audioPublication.lock()
                    try {
                        flushAudioIfAvailable()
                        val at = synchronized(ctrl) {
                            if (!playRequest || released || readerStopping) null
                            else { prebuffered = true; audioTrack }
                        }
                        at?.play()
                    } finally { audioPublication.unlock() }
                }
                if (off >= len) {
                    synchronized(ctrl) {
                        genAtRead = seekGen
                        rangeAtRead = rangeSnapshotLocked()
                        len = ring.readIfCurrent(buf, ring.epoch())
                        if (len == 0 && prebuffered && !endOfDiscData && playRequest) {
                            playRequest = false
                            publishState(STATE_PAUSED)
                            postError("Audio buffer underrun; no PCM correction or silent fill applied")
                            ctrl.notifyAll()
                        }
                    }
                    if (len == 0 && !playRequest) withAudioSink { it.pause() }
                    if (len <= 0) {
                        len = 0
                        synchronized(ctrl) {
                            if (endOfDiscData && playRequest && !released && !readerStopping) {
                                try { ctrl.wait() } catch (_: InterruptedException) {}
                            }
                        }
                        continue
                    }
                    off = 0
                }
                val stale = synchronized(ctrl) { genAtRead != seekGen }
                if (stale) { off = 0; len = 0; continue }
                val at = audioTrack
                if (at == null) { off = 0; len = 0; continue }
                val w: Int
                audioPublication.lock()
                try {
                    flushAudioIfAvailable()
                    if (synchronized(ctrl) { genAtRead != seekGen || released || readerStopping }) {
                        off = 0; len = 0; continue
                    }
                    // Pause does not invalidate dequeued bytes or a partial-write remainder.
                    if (synchronized(ctrl) { !playRequest }) continue
                    w = at.write(buf, off, len - off)
                    synchronized(ctrl) {
                        if (rangeAtRead?.let { snapshotCurrentLocked(it) } == true && w > 0) playedBytes += w
                    }
                    // A seek that arrived inside write completes its flush only after old write returns.
                    flushAudioIfAvailable()
                } finally { audioPublication.unlock() }
                if (w < 0) { if (!released) fail("AudioTrack 写入失败: $w"); return@Runnable }
                if (w == 0) { sleepMs(5); continue }
                off += w
                maybeReportProgress()
                if (off >= len && endOfDiscData && ring.available() == 0) {
                    val snapshot = rangeAtRead ?: continue
                    if (synchronized(ctrl) { snapshotCurrentLocked(snapshot) } && waitDrain(at, snapshot)) handleRangeEnd(snapshot)
                }
            }
        } catch (failure: Throwable) {
            synchronized(ctrl) { if (audioOwnershipFailure == null) audioOwnershipFailure = failure }
            if (!released) fail("Audio sink failure: $failure")
        } finally { synchronized(ctrl) { audioThread = null } }
    }

    private fun maybeReportProgress() {
        val event = synchronized(ctrl) {
            val now = System.currentTimeMillis()
            if (now - lastProgressMs < PROGRESS_INTERVAL_MS) return
            val t = toc ?: return
            if (state != STATE_PLAYING) return
            // The range end is exclusive: a fully played range must not be attributed to
            // the following track, or repeat/shuffle lose their range before handleRangeEnd.
            val rangeEnd = rangeEndLocked(t)
            val lba = (baseLba + (playedBytes / SECTOR_SIZE).toInt()).let {
                if (rangeEnd > baseLba && it >= rangeEnd) rangeEnd - 1 else it
            }
            val idx = trackIndexAt(t, lba)
            if (idx < 0) return
            val tr = t.getTrack(idx)
            val seconds = maxOf(0, (lba - tr.startLba) / SECTORS_PER_SEC)
            val total = tr.durationSeconds()
            val changed = idx != currentTrackIndex
            currentTrackIndex = idx
            lastProgressMs = now
            ProgressEvent(rangeSnapshotLocked(), idx, seconds, total, changed)
        }
        mainHandler.post {
            if (!released && synchronized(ctrl) { snapshotCurrentLocked(event.identity) }) {
                if (event.changed) listener.onTrackChanged(event.track)
                listener.onProgress(event.track, event.seconds, event.total)
            }
        }
    }

    private data class ProgressEvent(val identity: RangeSnapshot, val track: Int,
                                     val seconds: Int, val total: Int, val changed: Boolean)

    private fun waitDrain(at: AudioSink, snapshot: RangeSnapshot): Boolean {
        val target = synchronized(ctrl) {
            if (!snapshotCurrentLocked(snapshot)) return false
            playedBytes
        }
        val deadline = android.os.SystemClock.elapsedRealtime() + 5000
        while (true) {
            if (!playRequest || !synchronized(ctrl) { snapshotCurrentLocked(snapshot) }) return false
            val played = audioPublication.run {
                lock()
                try { (at.playbackHeadPosition.toLong() and 0xffffffffL) * 4L }
                finally { unlock() }
            }
            if (!playRequest || !synchronized(ctrl) { snapshotCurrentLocked(snapshot) }) return false
            if (played >= target) return true
            if (android.os.SystemClock.elapsedRealtime() >= deadline) {
                audioOwnershipFailure = IllegalStateException("Audio hardware drain deadline exhausted; ownership unsafe")
                synchronized(ctrl) { playRequest = false; ctrl.notifyAll() }
                fail("Audio hardware drain deadline exhausted; not drained")
                return false
            }
            sleepMs(100)
        }
    }

    private fun rangeEndLocked(t: Toc): Int {
        if ((playMode == MODE_REPEAT_ONE || playMode == MODE_SHUFFLE) && currentTrackIndex >= 0 && currentTrackIndex < t.trackCount())
            return t.getTrack(currentTrackIndex).endLba
        // Only contiguous confirmed audio tracks may share playback history.
        val first = t.tracks.indexOfFirst { it.audio && baseLba >= it.startLba && baseLba < it.endLba }
        if (first < 0) return baseLba
        var end = t.getTrack(first).endLba
        for (index in first + 1 until t.trackCount()) {
            val next = t.getTrack(index)
            if (!next.audio || next.startLba != end) break
            end = next.endLba
        }
        return end
    }

    private data class RangeSnapshot(val seek: Int, val media: Long, val backend: Drive?,
        val disc: Toc?, val start: Int, val end: Int, val track: Int, val mode: Int)

    private fun rangeSnapshotLocked() = RangeSnapshot(seekGen, connectionGeneration, drive, toc,
        baseLba, toc?.let { rangeEndLocked(it) } ?: -1, currentTrackIndex, playMode)

    private fun snapshotCurrentLocked(snapshot: RangeSnapshot) = !readerStopping && playbackEventCurrentLocked(snapshot)

    private fun playbackEventCurrentLocked(snapshot: RangeSnapshot) = !released &&
        snapshot.seek == seekGen && snapshot.media == connectionGeneration && snapshot.backend === drive &&
        snapshot.disc === toc && snapshot.start == baseLba && snapshot.track == currentTrackIndex &&
        snapshot.mode == playMode && snapshot.end == (toc?.let { rangeEndLocked(it) } ?: -1)

    private fun handleRangeEnd() = handleRangeEnd(synchronized(ctrl) { rangeSnapshotLocked() })

    private fun handleRangeEnd(snapshot: RangeSnapshot) {
        var nextIdx = -1
        synchronized(ctrl) {
            if (!snapshotCurrentLocked(snapshot) || !playRequest) return
            val t = toc
            if (t != null && t.trackCount() > 0) {
                when (playMode) {
                    MODE_SEQUENCE, MODE_REPEAT_ALL -> {
                        nextIdx = t.tracks.indexOfFirst { it.audio && it.startLba >= snapshot.end }
                        if (nextIdx < 0 && playMode == MODE_REPEAT_ALL) nextIdx = t.tracks.indexOfFirst { it.audio }
                    }
                    MODE_REPEAT_ONE -> if (currentTrackIndex >= 0 && currentTrackIndex < t.trackCount()) nextIdx = currentTrackIndex
                    MODE_SHUFFLE -> nextIdx = shuffleNextLocked(t.trackCount())
                }
                if (nextIdx >= 0) {
                    seekLocked(t.getTrack(nextIdx).startLba)
                    currentTrackIndex = nextIdx
                    playRequest = true
                    ctrl.notifyAll()
                }
            }
        }
        if (nextIdx >= 0) postTrackChanged(nextIdx)
        else {
            mainHandler.post {
                synchronized(ctrl) {
                    if (state == STATE_PLAYING && snapshotCurrentLocked(snapshot)) {
                        playRequest = false
                        val t = toc
                        val start = if (t != null && currentTrackIndex in 0 until t.trackCount())
                            t.getTrack(currentTrackIndex).startLba else baseLba
                        seekLocked(start)
                        publishState(STATE_READY)
                    }
                }
                flushAudioIfAvailable()
            }
        }
    }

    private fun ensureShuffleOrderLocked(count: Int) {
        if (count <= 0) return
        if (shuffleOrder == null || shuffleOrder!!.size != count) {
            shuffleOrder = IntArray(count)
            for (i in 0 until count) shuffleOrder!![i] = i
            reshuffleLocked(-1)
        }
    }
    private fun reshuffleLocked(avoidFirst: Int) {
        for (i in shuffleOrder!!.size - 1 downTo 1) {
            val j = random.nextInt(i + 1)
            val tmp = shuffleOrder!![i]
            shuffleOrder!![i] = shuffleOrder!![j]
            shuffleOrder!![j] = tmp
        }
        if (avoidFirst >= 0 && shuffleOrder!!.size > 1 && shuffleOrder!![0] == avoidFirst) {
            val tmp = shuffleOrder!![0]
            shuffleOrder!![0] = shuffleOrder!![1]
            shuffleOrder!![1] = tmp
        }
        shufflePos = -1
    }
    private fun shuffleNextLocked(count: Int): Int {
        ensureShuffleOrderLocked(count)
        if (shuffleOrder == null || shuffleOrder!!.isEmpty()) return 0
        shufflePos++
        if (shufflePos >= shuffleOrder!!.size) { reshuffleLocked(currentTrackIndex); shufflePos = 0 }
        return shuffleOrder!![shufflePos]
    }
    private fun shuffleSyncToLocked(idx: Int) {
        val t = toc ?: return
        ensureShuffleOrderLocked(t.trackCount())
        if (shufflePos >= 0 && shufflePos < shuffleOrder!!.size && shuffleOrder!![shufflePos] == idx) return
        var cur = -1
        for (i in shuffleOrder!!.indices) if (shuffleOrder!![i] == idx) { cur = i; break }
        if (cur < 0) return
        var target = shufflePos + 1
        if (target >= shuffleOrder!!.size) target = 0
        if (cur == target) { shufflePos = target; return }
        val v = shuffleOrder!![cur]
        if (cur < target) {
            System.arraycopy(shuffleOrder, cur + 1, shuffleOrder, cur, target - cur - 1)
            shuffleOrder!![target - 1] = v
            shufflePos = target - 1
        } else {
            System.arraycopy(shuffleOrder, target, shuffleOrder, target + 1, cur - target)
            shuffleOrder!![target] = v
            shufflePos = target
        }
    }

    private fun fail(msg: String) {
        synchronized(ctrl) { playRequest = false; ctrl.notifyAll() }
        ring.abortAndClear()
        ring.reset()
        publishState(STATE_ERROR)
        postError(msg)
    }
    private fun disconnect() {
        val failure = java.util.concurrent.atomic.AtomicReference<Throwable>()
        val worker: Thread
        synchronized(ctrl) {
            if (released) return
            speedSnapshot = null
            val identity = ++connectionGeneration
            worker = Thread({
                try { synchronized(connectionLifecycle) { disconnectBackend(identity) } }
                catch (problem: Throwable) { failure.set(problem) }
            }, "cd-disconnect")
            connectWorkers.add(worker)
            worker.start()
        }
        try {
            if (!Thread.currentThread().isInterrupted) worker.join(1000)
        } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        if (worker.isAlive) {
            deferDisconnectRetirement("Disconnect caller deadline/interrupt; ownership unsafe")
            return
        }
        failure.get()?.let { throw it }
    }

    private fun deferDisconnectRetirement(reason: String) {
        synchronized(ctrl) {
            if (audioOwnershipFailure == null) audioOwnershipFailure = IllegalStateException(reason)
            playRequest = false; readerStopping = true; seekGen++; ctrl.notifyAll()
        }
        // No caller wait here: release owns all retained participants and the actual barrier.
        val interrupted = Thread.currentThread().isInterrupted
        Thread.currentThread().interrupt()
        try { release() } finally { if (!interrupted) Thread.interrupted() }
    }

    private fun disconnectBackend(identity: Long) {
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(1)
        val watcher = synchronized(ctrl) {
            if (released) return
            if (connectionGeneration == identity) speedSnapshot = null
            val old = discWatchThread; discWatchThread = null
            if (old != null) retirementParticipants.add(old)
            old
        }
        if (!awaitPlaybackStopped()) {
            deferDisconnectRetirement("Disconnect playback termination unconfirmed; ownership unsafe")
            return
        }
        try {
            if (watcher === Thread.currentThread()) {
                deferDisconnectRetirement("Disconnect owns current watcher; ownership unsafe")
                return
            }
            val remaining = deadline - System.nanoTime()
            if (watcher?.isAlive == true && remaining > 0)
                watcher.join(maxOf(1L, java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(remaining)))
            if (watcher?.isAlive == true) {
                deferDisconnectRetirement("Disconnect watcher deadline exhausted; ownership unsafe")
                return
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            deferDisconnectRetirement("Interrupted disconnect watcher retirement; ownership unsafe")
            return
        }
        synchronized(ctrl) { retirementParticipants.remove(watcher) }
        ring.reset()
        synchronized(ctrl) {
            readLba = 0; baseLba = 0; playedBytes = 0; endOfDiscData = false; prebuffered = false
            toc = null; currentTrackIndex = -1; shuffleOrder = null; shufflePos = -1
        }
        val acquired = try {
            audioPublication.tryLock(maxOf(0L, deadline - System.nanoTime()), java.util.concurrent.TimeUnit.NANOSECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!acquired) {
            deferDisconnectRetirement("Disconnect audio publication deadline/interrupt; ownership unsafe")
            return
        }
        try {
            if (released) return
            val at = synchronized(ctrl) { audioTrack }
            if (at != null) {
                val failures = ArrayList<Throwable>()
                for (operation in listOf<() -> Unit>({ at.pause() }, { at.flush() })) {
                    try { operation() } catch (failure: Throwable) { failures.add(failure) }
                }
                if (failures.isNotEmpty()) {
                    synchronized(ctrl) {
                        if (audioOwnershipFailure == null) audioOwnershipFailure = failures.first()
                        connectionCleanupFailures.addAll(failures)
                    }
                    throw failures.first()
                }
            }
        } finally { audioPublication.unlock() }
        if (released) return // The owned release worker now holds backend closure authority.
        closeConnection()
        publishState(STATE_IDLE)
    }
    private var unsafeErrorGeneration = Long.MIN_VALUE
    private fun reportUnsafeConnection(identity: Long, primary: String? = null) = synchronized(ctrl) {
        if (!released && connectionGeneration == identity && unsafeErrorGeneration != identity) {
            unsafeErrorGeneration = identity
            publishState(STATE_ERROR)
            postError("Unsafe backend cleanup: " + listOfNotNull(primary,
                connectionCleanupFailures.joinToString("; ") { it.toString() }).joinToString("; "))
        }
    }

    private fun closeUninstalledBackend(d: Drive?, tr: BotTransport?) {
        try { if (d != null) d.close() else tr?.close() }
        catch (failure: Throwable) { synchronized(ctrl) { connectionCleanupFailures.add(failure) } }
    }

    private fun closeConnection() {
        val backend = synchronized(ctrl) {
            val old = drive
            val tr = transport
            drive = null; transport = null
            Pair(old, tr)
        }
        try { if (backend.first != null) backend.first!!.close() else backend.second?.close() }
        catch (failure: Throwable) {
            synchronized(ctrl) { connectionCleanupFailures.add(failure) }
            throw failure
        }
    }
    private fun inquiryWithRecovery(d: Drive, backend: org.open2352.player.scsi.ScsiTransport) {
        try { d.inquiry(); return } catch (failure: ScsiException) {
            val transportFailure = failure.cause as? ScsiException ?: failure
            if (failure.fault != org.open2352.player.scsi.ScsiFault.TRANSPORT ||
                transportFailure.transportStage != org.open2352.player.scsi.TransportFailureStage.CBW) throw failure
            try { backend.resetRecovery() } catch (recovery: Throwable) {
                if (recovery !== failure) recovery.addSuppressed(failure)
                throw recovery
            }
            d.inquiry()
        }
    }

    private fun startDiscWatcher() {
        val identity = connectionGeneration
        val t = Thread({ discWatchLoop(Thread.currentThread(), identity) }, "cd-discwatch")
        synchronized(ctrl) { discWatchThread = t }
        t.start()
    }
    private fun stopDiscWatcher() { synchronized(ctrl) { discWatchThread = null } }
    private fun watchAlive(self: Thread): Boolean = synchronized(ctrl) { !released && discWatchThread === self }
    private fun discWatchLoop(self: Thread, identity: Long) {
        var insertionStage = "WAIT_READY"
        while (watchAlive(self) && connectionGeneration == identity) {
            val d = drive ?: return
            try {
                val t = d.beforeSnapshotInstalled {
                insertionStage = "WAIT_READY"
                d.waitReady(3)
                if (!watchAlive(self) || connectionGeneration != identity || drive !== d) return
                insertionStage = "SPIN_UP"
                try { d.spinUp() } catch (se: ScsiException) {
                    if (se.invalidatesMediaSession() || se.fault != org.open2352.player.scsi.ScsiFault.COMMAND) throw se
                    Log.w(TAG, "放盘后 spinUp 被拒绝: " + se.message)
                }
                insertionStage = "SET_SPEED"
                d.setSpeedX(8)
                insertionStage = "READ_TOC"
                d.readToc()
                }
                insertionStage = "QUERY_SPEED"
                val speed = d.querySpeedSnapshot(identity)
                val proof = probeSession(d, t, identity) {
                    watchAlive(self) && connectionGeneration == identity && drive === d
                }
                synchronized(ctrl) {
                    if (released || discWatchThread !== self || connectionGeneration != identity || drive !== d) return
                    bindSession(d, t, identity, proof)
                    toc = t
                    speedSnapshot = speed
                    val lba = if (t.trackCount() > 0) t.getTrack(0).startLba else 0
                    readLba = lba; baseLba = lba; currentTrackIndex = -1; discWatchThread = null
                    postTrackList(t)
                    publishState(STATE_READY)
                }
                return
            } catch (e: ScsiException) {
                if (!watchAlive(self) || connectionGeneration != identity || drive !== d) return
                // No snapshot exists in this watcher. A completed media-change TUR at
                // the readiness boundary needs a fresh readiness round, not worker exit.
                val pendingMediumChange = insertionStage == "WAIT_READY" && toc == null &&
                    e.fault == org.open2352.player.scsi.ScsiFault.COMMAND &&
                    e.senseKey() == 6 && e.asc() == 0x28 && e.ascq() == 0
                if (e.invalidatesMediaSession() && !isNoDisc(e) && !pendingMediumChange) {
                    invalidateMedia(d)
                    synchronized(ctrl) { if (discWatchThread === self) discWatchThread = null }
                    return
                }
                val polling = pendingMediumChange || (e.fault == org.open2352.player.scsi.ScsiFault.COMMAND &&
                    e.senseKey() == 2 && e.asc() in listOf(0x3A, 0x04))
                if (!polling) {
                    synchronized(ctrl) {
                        if (released || discWatchThread !== self || connectionGeneration != identity || drive !== d) return
                        discWatchThread = null
                        speedSnapshot = null
                        // Cancellation ends this worker, but is not a media-change notification.
                        fail("读取碟片信息失败: " + e.message)
                    }
                    return
                }
                sleepMs(1500)
            }
        }
    }
    private fun publishState(s: Int) {
        if (state == s) return
        state = s
        val generation = connectionGeneration
        val playbackSeek = synchronized(ctrl) {
            if (s == STATE_PLAYING || s == STATE_PAUSED || s == STATE_ERROR) Pair(seekGen, playMode) else null
        }
        mainHandler.post { if (generation == connectionGeneration && synchronized(ctrl) {
            playbackSeek == null || playbackSeek == Pair(seekGen, playMode)
        }) listener.onState(s) }
    }
    private fun postTrackList(t: Toc) {
        val generation = connectionGeneration
        mainHandler.post { if (!released && generation == connectionGeneration && toc === t) listener.onTrackList(t) }
    }
    private fun postTrackChanged(index: Int) {
        val identity = synchronized(ctrl) { Triple(connectionGeneration, seekGen, playMode) }
        mainHandler.post { if (!released && synchronized(ctrl) {
            identity == Triple(connectionGeneration, seekGen, playMode)
        }) listener.onTrackChanged(index) }
    }
    private fun postError(msg: String) {
        val identity = synchronized(ctrl) { Triple(connectionGeneration, seekGen, playMode) }
        mainHandler.post { if (!released && synchronized(ctrl) {
            identity == Triple(connectionGeneration, seekGen, playMode)
        }) listener.onError(msg) }
    }

    companion object {
        private const val TAG = "CdPlayer"
        const val STATE_IDLE = 0
        const val STATE_CONNECTING = 1
        const val STATE_READING_TOC = 2
        const val STATE_READY = 3
        const val STATE_PLAYING = 4
        const val STATE_PAUSED = 5
        const val STATE_ERROR = 6
        const val STATE_NO_DISC = 7
        const val MODE_SEQUENCE = 0
        const val MODE_REPEAT_ALL = 1
        const val MODE_REPEAT_ONE = 2
        const val MODE_SHUFFLE = 3
        private const val SECTOR_SIZE = 2352
        private const val SECTORS_PER_SEC = 75
        private const val READ_SECTORS = 16
        private const val RING_CAPACITY = 300 * SECTOR_SIZE
        private const val PREBUFFER_BYTES = 150 * SECTOR_SIZE
        private const val AUDIO_CHUNK = 16384
        private const val PROGRESS_INTERVAL_MS = 250L
        private fun trackIndexAt(t: Toc, lba: Int): Int {
            for (i in 0 until t.trackCount()) {
                val tr = t.getTrack(i)
                if (lba >= tr.startLba && lba < tr.endLba) return i
            }
            return -1
        }
        private fun effectiveLeadOut(t: Toc): Int {
            if (t.leadOutLba > 0) return t.leadOutLba
            var max = 0
            for (i in 0 until t.trackCount()) {
                val tr = t.getTrack(i)
                if (tr.endLba > max) max = tr.endLba
                if (tr.startLba > max) max = tr.startLba
            }
            return max
        }
        private fun isNoDisc(e: ScsiException): Boolean = e.senseKey() == 2 && e.asc() == 0x3A
        private fun joinQuietly(t: Thread?) {
            if (t == null || t === Thread.currentThread()) return
            var interrupted = false
            while (t.isAlive) {
                try { t.join() } catch (_: InterruptedException) { interrupted = true }
            }
            if (interrupted) Thread.currentThread().interrupt()
        }
        private fun sleepMs(ms: Long) {
            try { Thread.sleep(ms) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        }
    }
}
