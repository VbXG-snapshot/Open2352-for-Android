package org.open2352.player.engine

import android.media.AudioTrack
import android.os.Looper
import java.lang.reflect.*
import java.util.Collections
import java.util.Random
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicReference
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.open2352.player.scsi.*
import org.robolectric.*
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [CdPlayerTest.AudioBoundary::class])
@LooperMode(LooperMode.Mode.PAUSED)
class CdPlayerTest {
    class Gate {
        val entered = CountDownLatch(1); val proceed = CountDownLatch(1)
        fun block() { entered.countDown(); try { assertTrue("boundary timeout", proceed.await(5, TimeUnit.SECONDS)) } catch (e: InterruptedException) { throw AssertionError(e) } }
        fun await() { assertTrue("boundary not entered", entered.await(5, TimeUnit.SECONDS)) }
    }
    @Implements(AudioTrack::class)
    class AudioBoundary {
        @Implementation protected fun __constructor__(stream: Int, rate: Int, channels: Int, encoding: Int, size: Int, mode: Int) { assertEquals(44100, rate); assertEquals(32768, size); calls.add("new") }
        @Implementation protected fun play() { controlMonitor?.let { assertFalse("Audio play held ctrl during I/O", Thread.holdsLock(it)) }; calls.add("play") }
        @Implementation protected fun pause() { calls.add("pause") }
        @Implementation protected fun flush() { calls.add("flush") }
        @Implementation protected fun stop() { calls.add("stop"); stopFailure?.let { throw it } }
        @Implementation protected fun release() { calls.add("release"); releaseFailure?.let { throw it } }
        @Implementation protected fun write(b: ByteArray, o: Int, n: Int): Int {
            val g = writeGate; if (g != null) { writeGate = null; g.block() }; if (failWrite) return -6
            val w = minOf(n, writeLimit); bytes.add(b.copyOfRange(o, o + w)); calls.add("write:$o:$n:$w"); return w
        }
        @Implementation protected fun getPlaybackHeadPosition(): Int { headAction?.invoke(); calls.add("head"); val g = headGate; if (g != null) { headGate = null; g.block() }; return head }
        companion object {
            @JvmField val calls: MutableList<String> = Collections.synchronizedList(ArrayList())
            @JvmField val bytes: MutableList<ByteArray> = Collections.synchronizedList(ArrayList())
            @JvmField var controlMonitor: Any? = null
            @JvmField var headAction: (() -> Unit)? = null
            @JvmField @Volatile var writeGate: Gate? = null; @JvmField @Volatile var headGate: Gate? = null
            @JvmField @Volatile var writeLimit = Int.MAX_VALUE; @JvmField @Volatile var head = Int.MAX_VALUE; @JvmField @Volatile var failWrite = false
            @JvmField @Volatile var stopFailure: RuntimeException? = null
            @JvmField @Volatile var releaseFailure: RuntimeException? = null
            @JvmStatic @Implementation protected fun getMinBufferSize(r: Int, c: Int, e: Int): Int = 128
        }
    }
    inner class FakeDrive : Drive(null) {
        val reads: MutableList<String> = Collections.synchronizedList(ArrayList())
        @Volatile var readGate: Gate? = null; @Volatile var readyGate: Gate? = null; @Volatile var closes = 0; @Volatile var empty = false
        @Volatile var worker: Thread? = null; lateinit var disc: Toc
        var readFailure: ScsiException? = null
        var readyFailure: ScsiException? = null
        override fun readCd(l: Int, n: Int): ByteArray { readFailure?.let { throw it }; worker = Thread.currentThread(); reads.add("$l:$n"); val g = readGate; if (g != null) { readGate = null; g.block() }; return ByteArray(n * 2352) { l.toByte() } }
        override fun waitReady(timeout: Int) {
            val watcher = Thread.currentThread(); watcher.setUncaughtExceptionHandler { _, e -> recordWorkerFailure(e) }; if (!workers.contains(watcher)) workers.add(watcher)
            readyFailure?.let { throw it }
            assertEquals(3, timeout); worker = Thread.currentThread(); val g = readyGate; if (g != null) { readyGate = null; g.block() }; if (empty) throw ScsiException("empty")
        }
        @Volatile var ejectGate: Gate? = null
        override fun eject() { ejectGate?.block() }
        override fun spinUp() {}
        override fun setSpeedX(x: Int) { assertEquals(8, x) }
        @Volatile var speedGate: Gate? = null
        override fun querySpeedSnapshot(generation: Long): DriveSpeedSnapshot {
            worker = Thread.currentThread()
            speedGate?.block()
            return DriveSpeedSnapshot(generation, 5644, 1411, SpeedSource.MODE_SENSE_10)
        }
        @Volatile var tocGate: Gate? = null
        override fun readToc(): Toc { tocGate?.block(); return disc }
        override fun close() { closes++ }
    }
    class Events : CdPlayer.Listener {
        val values = arrayListOf<String>()
        fun add(s: String) { assertSame(Looper.getMainLooper(), Looper.myLooper()); values.add(s) }
        override fun onState(s: Int) { add("state:$s") }
        override fun onTrackList(t: Toc?) { add(if (t == null) "toc:null" else "toc:${t.trackCount()}") }
        override fun onTrackChanged(i: Int) { add("track:$i") }
        override fun onProgress(i: Int, s: Int, n: Int) { add("progress:$i:$s:$n") }
        override fun onError(s: String?) { add("error:$s") }
    }
    lateinit var p: CdPlayer; lateinit var events: Events; lateinit var d: FakeDrive
    val workers: MutableList<Thread> = Collections.synchronizedList(ArrayList()); val gates = arrayListOf<Gate>(); val workerFailure = AtomicReference<Throwable>()
    fun recordWorkerFailure(failure: Throwable) { synchronized(workerFailure) { val first = workerFailure.get(); if (first == null) workerFailure.set(failure) else if (first !== failure) first.addSuppressed(failure) } }
    fun assertWorkersSucceeded() { workerFailure.get()?.let { throw AssertionError("worker failed", it) } }
    fun worker(name: String, action: () -> Unit): Thread {
        val t = Thread({ try { action() } catch (failure: Throwable) { recordWorkerFailure(failure) } }, name); workers.add(t); t.start(); return t
    }
    @Test fun physicalRemovalRestartsInsertionWatcherAfterReaderCleanup() = physicalRemovalHandoff(false)
    @Test fun physicalRemovalDoesNotRestartWatcherAfterNewGeneration() = physicalRemovalHandoff(true)

    private fun physicalRemovalHandoff(superseded: Boolean) {
        ready(toc(300)); d.disc = toc(450)
        set("state", CdPlayer.STATE_PLAYING); set("playRequest", true)
        val cleanup = gate(); val readyGate = gate(); d.readyGate = readyGate
        p.setPlaybackReaderFactory { _, _, _ -> object : org.open2352.player.rip.secure.PlaybackReader {
            override fun read(lba: Int, sectors: Int, queuedSectors: Int, exhaustionMilliseconds: Long): ByteArray {
                throw ScsiException("physical removal", fault = ScsiFault.REMOVED)
            }
            override fun reset() {}
            override fun cancel() {}
            override fun workerFinished() { cleanup.block() }
        } }
        val reader = run("readerRunnable", "physical-removal-reader")
        cleanup.await()
        assertNull("No watcher may read while old reader cleanup owns drive", get("discWatchThread"))
        if (superseded) p.invalidateMedia(d)
        cleanup.proceed.countDown()
        reader.join(5000); assertFalse(reader.isAlive)
        if (superseded) {
            assertNull("Stale reader must not take over a newer media generation", get("discWatchThread"))
            assertEquals(1L, readyGate.entered.count)
            return
        }
        readyGate.await()
        val watcher = get("discWatchThread") as Thread
        readyGate.proceed.countDown(); watcher.join(5000)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertSame(d.disc, p.toc)
        assertEquals(CdPlayer.STATE_READY, p.state)
        assertWorkersSucceeded()
    }

    @Test fun initialInquiryCbwFailureRecoversOnceBeforeRetry() {
        val calls = arrayListOf<String>()
        val backend = object : ScsiTransport {
            override fun execute(cdb: ByteArray?, dataOut: ByteArray?, dataInLen: Int, timeoutMs: Int): ByteArray? = null
            override fun resetRecovery() { calls.add("reset") }
            override fun close() {}
        }
        val drive = object : Drive(null) {
            override fun inquiry(): String {
                calls.add("inquiry")
                if (calls.size == 1) throw ScsiException("CBW failed", fault = ScsiFault.TRANSPORT).also {
                    it.transportStage = TransportFailureStage.CBW
                }
                return "Optical drive"
            }
        }
        call("inquiryWithRecovery", arrayOf(Drive::class.java, ScsiTransport::class.java), drive, backend)
        assertEquals(listOf("inquiry", "reset", "inquiry"), calls)
    }
    @Before fun setup() {
        AudioBoundary.controlMonitor = null
        AudioBoundary.headAction = null
        AudioBoundary.calls.clear(); AudioBoundary.bytes.clear(); AudioBoundary.writeGate = null; AudioBoundary.headGate = null; AudioBoundary.writeLimit = Int.MAX_VALUE; AudioBoundary.head = Int.MAX_VALUE; AudioBoundary.failWrite = false
        AudioBoundary.stopFailure = null
        AudioBoundary.releaseFailure = null
        events = Events(); p = CdPlayer(events); d = FakeDrive()
    }
    @After fun cleanup() {
        try {
            set("released", true); set("playRequest", false); synchronized(get("ctrl")!!) { (get("ctrl") as java.lang.Object).notifyAll() }; ring().abortAndClear(); for (g in gates) g.proceed.countDown()
            for (t in workers) { t.join(5000); if (t.isAlive) { t.interrupt(); t.join(5000) }; if (t.isAlive) recordWorkerFailure(AssertionError("worker leaked: ${t.name}")) }
        } finally {
            try { if (get("readThread") === Thread.currentThread()) set("readThread", null); if (get("audioThread") === Thread.currentThread()) set("audioThread", null); set("released", false); p.release() } finally { assertWorkersSucceeded() }
        }
    }
    fun get(n: String): Any? { val f = CdPlayer::class.java.getDeclaredField(n); f.isAccessible = true; return f.get(p) }
    fun set(n: String, v: Any?) { val f = CdPlayer::class.java.getDeclaredField(n); f.isAccessible = true; f.set(p, v) }
    fun call(n: String, types: Array<Class<*>>, vararg args: Any?): Any? {
        val m = CdPlayer::class.java.getDeclaredMethod(n, *types); m.isAccessible = true
        try { return m.invoke(p, *args) } catch (e: InvocationTargetException) { val cause = e.cause; if (cause is Error) throw cause; if (cause is Exception) throw cause; throw AssertionError(cause) }
    }
    fun call(n: String) { call(n, emptyArray()) }
    fun ring() = get("ring") as PcmRingBuffer
    fun gate(): Gate = Gate().also { gates.add(it) }
    fun until(condition: () -> Boolean) { val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5); while (!condition() && System.nanoTime() < end) Thread.yield(); assertTrue("condition deadline", condition()) }
    fun run(field: String, name: String): Thread { val r = get(field) as Runnable; return worker(name) { r.run() } }
    fun toc(vararg lengths: Int): Toc {
        val t = Toc.parse(byteArrayOf(0, 18, 1, 1, 0, 0, 1, 0, 0, 0, 0, 100, 0, 0, -86, 0, 0, 0, 0, 101)); t.tracks.clear(); var l = 100
        for (i in lengths.indices) { t.tracks.add(Toc.Track(i + 1, l, l + lengths[i], true)); l += lengths[i] }; t.leadOutLba = l; return t
    }
    fun ready(t: Toc) { set("toc", t); set("drive", d); set("state", CdPlayer.STATE_READY); set("currentTrackIndex", 0); set("baseLba", 100); set("readLba", 100) }
    fun noThreads() { set("readThread", Thread.currentThread()); set("audioThread", Thread.currentThread()) }
    fun audio() { noThreads(); call("ensureThreads") }
    @Test fun reviewPauseAfterDequeuePreservesExactPcm() = assertPauseRetainsPendingPcm(1)
    @Test fun reviewPauseAfterPartialWritePreservesExactRemainder() = assertPauseRetainsPendingPcm(2)

    private fun assertPauseRetainsPendingPcm(writeBoundary: Int) {
        ready(toc(1))
        audio()
        set("readThread", null)
        set("audioThread", null)
        set("state", CdPlayer.STATE_PLAYING)
        set("playRequest", true)
        set("prebuffered", true)
        set("endOfDiscData", true)
        val expected = ByteArray(2352) { (it * 7 + 3).toByte() }
        ring().write(expected, 0, expected.size)
        AudioBoundary.writeLimit = 64
        val boundary = gate()
        val locks = java.util.concurrent.atomic.AtomicInteger()
        val publication = object : java.util.concurrent.locks.ReentrantLock() {
            override fun lock() {
                if (Thread.currentThread().name == "pause-pcm-audio" && locks.incrementAndGet() == writeBoundary) boundary.block()
                super.lock()
            }
        }
        set("audioPublication", publication)
        val speaker = run("audioRunnable", "pause-pcm-audio")
        set("audioThread", speaker)
        boundary.await()
        p.pause()
        boundary.proceed.countDown()
        until { speaker.state == Thread.State.WAITING || !speaker.isAlive }
        assertTrue(speaker.isAlive)
        set("readThread", Thread.currentThread())
        p.resume()
        until { synchronized(AudioBoundary.bytes) { AudioBoundary.bytes.sumOf { it.size } } == expected.size || p.state == CdPlayer.STATE_READY || !speaker.isAlive }
        val actual = synchronized(AudioBoundary.bytes) { AudioBoundary.bytes.fold(ByteArray(0)) { all, part -> all + part } }
        assertArrayEquals("Pause discarded pending PCM", expected, actual)
        set("readThread", null)
        worker("pause-pcm-handoff") { assertTrue(p.awaitPlaybackStopped()) }.join(5000)
    }

    @Test fun reviewReaderConstructionFailureIsOwned() = assertOwnedReaderFailure("construction")
    @Test fun reviewReaderReadFailureIsOwned() = assertOwnedReaderFailure("read")
    @Test fun reviewReaderCleanupFailureIsOwnedAndPoisonsBorrow() = assertOwnedReaderFailure("cleanup")

    private fun assertOwnedReaderFailure(site: String) {
        ready(toc(16))
        val marker = IllegalStateException("reader-$site-marker")
        val completed = java.util.concurrent.atomic.AtomicInteger()
        p.setPlaybackReaderFactory { _, _, _ ->
            if (site == "construction") throw UnsatisfiedLinkError("reader-construction-marker")
            object : org.open2352.player.rip.secure.PlaybackReader {
                override fun read(lba: Int, sectors: Int, queuedSectors: Int, exhaustionMilliseconds: Long): ByteArray {
                    if (site == "read") throw marker
                    synchronized(get("ctrl")!!) { set("readerStopping", true) }
                    return ByteArray(sectors * 2352)
                }
                override fun reset() {}
                override fun cancel() {}
                override fun workerFinished() { completed.incrementAndGet(); if (site == "cleanup") throw marker }
            }
        }
        set("playRequest", true)
        val thread = run("readerRunnable", "owned-reader-failure")
        thread.join(5000)
        assertFalse(thread.isAlive)
        assertWorkersSucceeded()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, events.values.count { it.startsWith("error:") && it.contains("reader-$site-marker") })
        if (site != "construction") assertEquals(1, completed.get())
        if (site == "cleanup") {
            assertNotNull(get("audioOwnershipFailure"))
            worker("cleanup-failure-borrow") { assertFalse(p.awaitPlaybackStopped()) }.join(5000)
        }
    }

    @Test fun obsoleteReaderFailureServicesReplacementSeekWithExactPcm() = assertObsoleteReaderReplacement(false)
    @Test fun obsoleteReaderCleanupFailureTerminatesCurrentRequestWithoutRestart() = assertObsoleteReaderReplacement(true)

    private fun assertObsoleteReaderReplacement(cleanupFails: Boolean) {
        ready(toc(32))
        audio()
        set("readThread", null); set("audioThread", null)
        val blocked = gate()
        val cleanup = gate()
        val constructions = java.util.concurrent.atomic.AtomicInteger()
        val finalizations = java.util.concurrent.atomic.AtomicInteger()
        val requests = Collections.synchronizedList(ArrayList<Int>())
        val marker = IllegalStateException("unsafe-old-reader-cleanup")
        p.setPlaybackReaderFactory { _, _, _ ->
            val attempt = constructions.incrementAndGet()
            object : org.open2352.player.rip.secure.PlaybackReader {
                override fun read(lba: Int, sectors: Int, queuedSectors: Int, exhaustionMilliseconds: Long): ByteArray {
                    requests.add(lba)
                    if (attempt == 1) { blocked.block(); throw IllegalStateException("obsolete-decoding") }
                    return ByteArray(sectors * 2352) { (it * 7 + 3).toByte() }
                }
                override fun reset() {}
                override fun cancel() {}
                override fun workerFinished() {
                    finalizations.incrementAndGet()
                    if (attempt == 1) { cleanup.block(); if (cleanupFails) throw marker }
                }
            }
        }
        set("state", CdPlayer.STATE_PLAYING); set("playRequest", true)
        val reader = run("readerRunnable", "replacement-reader")
        set("readThread", reader)
        blocked.await()
        synchronized(get("ctrl")!!) { call("seekLocked", arrayOf(Int::class.javaPrimitiveType!!), 116) }
        blocked.proceed.countDown(); cleanup.await()
        assertEquals("No replacement before actual old cleanup", 1, constructions.get())
        cleanup.proceed.countDown()
        if (cleanupFails) {
            reader.join(5000)
            assertEquals("Unsafe cleanup cannot leave phantom PLAYING", CdPlayer.STATE_ERROR, p.state)
            assertFalse(get("playRequest") as Boolean)
            assertSame(marker, get("audioOwnershipFailure"))
            assertEquals(1, constructions.get())
            worker("unsafe-replacement-borrow") { assertFalse(p.awaitPlaybackStopped()) }.join(5000)
        } else {
            until { ring().available() == 16 * 2352 || !reader.isAlive }
            assertEquals("Replacement range must actually read", listOf(100, 116), requests.toList())
            until { get("endOfDiscData") == true }
            val speaker = run("audioRunnable", "replacement-exact-pcm-audio")
            set("audioThread", speaker)
            until { synchronized(AudioBoundary.bytes) { AudioBoundary.bytes.sumOf { it.size } } == 16 * 2352 }
            val actual = synchronized(AudioBoundary.bytes) { AudioBoundary.bytes.fold(ByteArray(0)) { all, part -> all + part } }
            assertArrayEquals(ByteArray(16 * 2352) { (it * 7 + 3).toByte() }, actual)
            assertEquals(CdPlayer.STATE_PLAYING, p.state)
            assertEquals(2, constructions.get())
            assertEquals(1, finalizations.get())
        }
    }

    @Test fun progressPayloadComputedBeforeSeekCannotAcquireReplacementIdentity() {
        val disc = toc(150, 150)
        val payload = gate()
        disc.tracks[0] = object : Toc.Track(1, 100, 250, true) {
            override fun durationSeconds(): Int { payload.block(); return 2 }
        }
        ready(disc); set("state", CdPlayer.STATE_PLAYING)
        val report = worker("old-progress-payload") { call("maybeReportProgress") }
        payload.await()
        val seek = worker("replacement-progress-seek") {
            synchronized(get("ctrl")!!) {
                call("seekLocked", arrayOf(Int::class.javaPrimitiveType!!), 250)
                set("currentTrackIndex", 1)
            }
        }
        until { seek.state == Thread.State.BLOCKED || !seek.isAlive }
        payload.proceed.countDown(); report.join(5000); seek.join(5000)
        assertWorkersSucceeded()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertFalse("Old payload was relabeled as current: ${events.values}", events.values.any { it.startsWith("progress:0:") })
        assertEquals(1, p.currentTrackIndex)
    }

    @Test fun terminalPauseIoCannotOverwriteSeekStartedAfterTerminalClaim() {
        ready(toc(32))
        val pause = gate()
        p.setAudioSinkFactory { object : AudioSink {
            override fun play() {}
            override fun pause() { pause.block() }
            override fun flush() {}
            override fun stop() {}
            override fun release() {}
            override fun write(data: ByteArray, offset: Int, length: Int) = length
            override val playbackHeadPosition: Int get() = Int.MAX_VALUE
        } }
        audio(); set("readThread", null); set("audioThread", null)
        p.setPlaybackReaderFactory { _, _, _ -> object : org.open2352.player.rip.secure.PlaybackReader {
            override fun read(lba: Int, sectors: Int, queuedSectors: Int, exhaustionMilliseconds: Long): ByteArray {
                if (lba == 100) throw IllegalStateException("old-terminal")
                return ByteArray(sectors * 2352) { 42 }
            }
            override fun reset() {}
            override fun cancel() {}
            override fun workerFinished() {}
        } }
        set("state", CdPlayer.STATE_PLAYING); set("playRequest", true)
        val reader = run("readerRunnable", "terminal-pause-race"); set("readThread", reader)
        pause.await()
        synchronized(get("ctrl")!!) {
            call("seekLocked", arrayOf(Int::class.javaPrimitiveType!!), 116)
            set("state", CdPlayer.STATE_PLAYING); set("playRequest", true)
        }
        pause.proceed.countDown()
        until { p.state != CdPlayer.STATE_PLAYING || (get("readLba") as Int) > 116 || !reader.isAlive }
        assertEquals("Old terminal I/O overwrote replacement state", CdPlayer.STATE_PLAYING, p.state)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertFalse(events.values.any { it.contains("old-terminal") })
    }

    @Test fun reviewQueuedPlaybackCallbacksRejectModeRangeReplacement() {
        ready(toc(150, 150))
        set("state", CdPlayer.STATE_PLAYING)
        call("postError", arrayOf(String::class.java), "obsolete-range")
        call("maybeReportProgress")
        p.setPlayMode(CdPlayer.MODE_REPEAT_ONE)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue("Old callbacks survived mode/range replacement: ${events.values}", events.values.isEmpty())
    }

    @Test fun reviewQueuedPlaybackCallbacksRejectSameMediaSeek() {
        ready(toc(150, 150))
        set("state", CdPlayer.STATE_PLAYING)
        call("postTrackChanged", arrayOf(Int::class.javaPrimitiveType!!), 0)
        call("postError", arrayOf(String::class.java), "obsolete-playback")
        call("maybeReportProgress")
        call("publishState", arrayOf(Int::class.javaPrimitiveType!!), CdPlayer.STATE_PAUSED)
        synchronized(get("ctrl")!!) { call("seekLocked", arrayOf(Int::class.javaPrimitiveType!!), 175) }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue("Old playback callbacks survived seek: ${events.values}", events.values.isEmpty())
        call("postTrackChanged", arrayOf(Int::class.javaPrimitiveType!!), 0)
        call("postError", arrayOf(String::class.java), "current-playback")
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("track:0", "error:current-playback"), events.values)
    }

    @Test fun reviewConstructionRetirementWaitsForOperationNotExecutorLifetime() {
        ready(toc(16))
        val blocked = gate()
        val sink = IndependentSink()
        val executor = Executors.newSingleThreadExecutor()
        p.setAudioSinkFactory { blocked.block(); sink }
        noThreads()
        val future = executor.submit { call("ensureThreads") }
        blocked.await()
        set("readThread", null)
        set("audioThread", null)
        try {
            p.release()
            assertEquals(1L, retirementLatch(p).count)
            assertEquals(0, d.closes)
            blocked.proceed.countDown()
            future.get(5, TimeUnit.SECONDS)
            assertTrue("Completed construction stranded on live executor", retirementLatch(p).await(700, TimeUnit.MILLISECONDS))
            assertFalse(executor.isShutdown)
            assertEquals(1, d.closes)
            assertTrue(p.retirementOutcome!!.allowsReconnect)
        } finally { blocked.proceed.countDown(); executor.shutdownNow(); executor.awaitTermination(5, TimeUnit.SECONDS) }
    }

    @Test fun reviewMixedAudioTailDrainsBeforeNextRegionAndResetsHistory() {
        val disc = toc(19, 16)
        disc.tracks[1] = Toc.Track(3, 150, 166, true)
        disc.leadOutLba = 166
        ready(disc)
        audio()
        set("readThread", null)
        set("audioThread", null)
        val history = Collections.synchronizedList(mutableListOf<String>())
        p.setPlaybackReaderFactory { _, _, _ -> object : org.open2352.player.rip.secure.PlaybackReader {
            override fun read(lba: Int, sectors: Int, queuedSectors: Int, exhaustionMilliseconds: Long): ByteArray {
                org.open2352.player.rip.secure.PlaybackAudioRanges(disc).containing(lba, sectors)
                history.add("read:$lba:$sectors")
                return ByteArray(sectors * 2352) { lba.toByte() }
            }
            override fun reset() { history.add("reset") }
            override fun cancel() {}
            override fun workerFinished() {}
        } }
        set("state", CdPlayer.STATE_PLAYING)
        set("playRequest", true)
        val reader = run("readerRunnable", "mixed-integration-reader")
        set("readThread", reader)
        until { get("endOfDiscData") == true }
        val speaker = run("audioRunnable", "mixed-integration-audio")
        set("audioThread", speaker)
        until { synchronized(history) { history.contains("read:150:16") } || !speaker.isAlive }
        until { synchronized(AudioBoundary.bytes) { AudioBoundary.bytes.sumOf { it.size } } == 35 * 2352 || !speaker.isAlive }
        val expected = ByteArray(16 * 2352) { 100 } + ByteArray(3 * 2352) { 116 } + ByteArray(16 * 2352) { 150.toByte() }
        val actual = synchronized(AudioBoundary.bytes) { AudioBoundary.bytes.fold(ByteArray(0)) { all, part -> all + part } }
        assertArrayEquals(expected, actual)
        assertEquals(listOf("reset", "read:100:16", "read:116:3", "reset", "read:150:16"), history)
        worker("mixed-integration-handoff") { assertTrue(p.awaitPlaybackStopped()) }.join(5000)
    }

    @Test fun reviewMixedAudioTailClipsReadsBeforeDataGap() {
        val disc = toc(19, 16)
        disc.tracks[1] = Toc.Track(3, 150, 166, true)
        disc.leadOutLba = 166
        ready(disc)
        val reads = Collections.synchronizedList(mutableListOf<String>())
        val reader = object : org.open2352.player.rip.secure.PlaybackReader {
            override fun read(lba: Int, sectors: Int, queuedSectors: Int, exhaustionMilliseconds: Long): ByteArray {
                org.open2352.player.rip.secure.PlaybackAudioRanges(disc).containing(lba, sectors)
                reads.add("$lba:$sectors")
                return ByteArray(sectors * 2352) { lba.toByte() }
            }
            override fun reset() {}
            override fun cancel() {}
            override fun workerFinished() {}
        }
        p.setPlaybackReaderFactory { _, _, _ -> reader }
        set("playRequest", true)
        val thread = run("readerRunnable", "mixed-tail-reader")
        set("readThread", thread)
        until { get("endOfDiscData") == true || !thread.isAlive }
        assertEquals(listOf("100:16", "116:3"), reads)
        assertEquals(19 * 2352, ring().available())
        worker("mixed-tail-handoff") { assertTrue(p.awaitPlaybackStopped()) }.join(5000)
    }

    @Test fun workerCollectorPropagatesEveryThrowableToJUnit() {
        val failures = arrayOf<Throwable>(AssertionError("deliberate reader assertion"), IllegalStateException("deliberate audio exception"), Error("deliberate drain error"))
        for (i in failures.indices) { val expected = failures[i]; val completed = CountDownLatch(1); val t = worker("collector-check-$i") { try { throw expected } finally { completed.countDown() } }; assertTrue(completed.await(5, TimeUnit.SECONDS)); t.join(5000); assertFalse(t.isAlive) }
        try { assertWorkersSucceeded(); fail("worker Throwable was lost") } catch (captured: AssertionError) { assertSame(failures[0], captured.cause); assertArrayEquals(arrayOf(failures[1], failures[2]), captured.cause!!.suppressed) }
        workerFailure.set(null)
    }
    @Test fun nativePlaybackUnderrunPausesRatherThanBlockingAndCallingItSuccessfulPcm() {
        ready(toc(160))
        audio()
        set("playRequest", true)
        set("state", CdPlayer.STATE_PLAYING)
        set("prebuffered", true)
        val thread = run("audioRunnable", "cd-audio")
        set("audioThread", thread)
        until { p.state == CdPlayer.STATE_PAUSED || !thread.isAlive }
        assertEquals(CdPlayer.STATE_PAUSED, p.state)
        assertEquals(0L, get("playedBytes"))
        assertTrue(AudioBoundary.bytes.isEmpty())
        synchronized(get("ctrl")!!) { /* Wait for error publication in the same state transition. */ }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue(events.values.any { it.startsWith("error:") && it.contains("underrun") })
        set("readThread", null)
        worker("underrun-handoff") { assertTrue(p.awaitPlaybackStopped()) }.join(5000)
    }

    @Test fun nativePlaybackBorrowWaitsForNativeFinalizationAfterCancelledCallback() {
        ready(toc(32))
        val callback = gate()
        val finalization = gate()
        val cancelled = CountDownLatch(1)
        val reader = object : org.open2352.player.rip.secure.PlaybackReader {
            override fun read(lba: Int, sectors: Int, queuedSectors: Int, exhaustionMilliseconds: Long): ByteArray {
                callback.block()
                return ByteArray(sectors * 2352)
            }
            override fun reset() {}
            override fun cancel() { cancelled.countDown() }
            override fun workerFinished() { finalization.block() }
        }
        p.setPlaybackReaderFactory { _, _, _ -> reader }
        set("playRequest", true)
        val thread = run("readerRunnable", "cd-reader")
        set("readThread", thread)
        callback.await()
        val borrowed = CountDownLatch(1)
        val handoff = worker("native-drain-handoff") { assertTrue(p.awaitPlaybackStopped()); borrowed.countDown() }
        assertTrue(cancelled.await(5, TimeUnit.SECONDS))
        assertEquals(1L, borrowed.count)
        callback.proceed.countDown()
        finalization.await()
        assertEquals("Native cleanup must precede lease grant", 1L, borrowed.count)
        finalization.proceed.countDown()
        handoff.join(5000)
        assertEquals(0L, borrowed.count)
    }

    @Test fun nativePlaybackShortResponsePausesAndDoesNotAdvanceOrEmitPartialBytes() {
        ready(toc(32))
        val reader = object : org.open2352.player.rip.secure.PlaybackReader {
            override fun read(lba: Int, sectors: Int, queuedSectors: Int, exhaustionMilliseconds: Long) = ByteArray(2351)
            override fun reset() {}
            override fun cancel() {}
            override fun workerFinished() {}
        }
        p.setPlaybackReaderFactory { _, _, _ -> reader }
        set("playRequest", true)
        val thread = run("readerRunnable", "cd-reader")
        thread.join(5000)
        assertEquals(CdPlayer.STATE_PAUSED, p.state)
        assertEquals(100, get("readLba"))
        assertEquals(0, ring().available())
    }

    @Test fun nativePlaybackVerifiedTailShortfallAtRangeEndIsPublishedWithoutPausing() {
        ready(toc(32))
        val reader = object : org.open2352.player.rip.secure.PlaybackReader {
            override fun read(lba: Int, sectors: Int, queuedSectors: Int, exhaustionMilliseconds: Long) =
                ByteArray(sectors * 2352 - if (lba + sectors == 132) 120 else 0)
            override fun reset() {}
            override fun cancel() {}
            override fun workerFinished() {}
        }
        p.setPlaybackReaderFactory { _, _, _ -> reader }
        set("playRequest", true)
        set("state", CdPlayer.STATE_PLAYING)
        val thread = run("readerRunnable", "cd-reader")
        set("readThread", thread)
        until { get("endOfDiscData") == true || !thread.isAlive }
        assertEquals(CdPlayer.STATE_PLAYING, p.state)
        assertEquals(132, get("readLba"))
        assertEquals(32 * 2352 - 120, ring().available())
        worker("tail-handoff") { assertTrue(p.awaitPlaybackStopped()) }.join(5000)
    }

    @Test fun nativePlaybackShortResponseBeyondTailCapPauses() {
        ready(toc(32))
        val reader = object : org.open2352.player.rip.secure.PlaybackReader {
            override fun read(lba: Int, sectors: Int, queuedSectors: Int, exhaustionMilliseconds: Long) =
                ByteArray(sectors * 2352 - if (lba + sectors == 132) 589 * 4 else 0)
            override fun reset() {}
            override fun cancel() {}
            override fun workerFinished() {}
        }
        p.setPlaybackReaderFactory { _, _, _ -> reader }
        set("playRequest", true)
        val thread = run("readerRunnable", "cd-reader")
        thread.join(5000)
        assertEquals(CdPlayer.STATE_PAUSED, p.state)
        assertEquals(116, get("readLba"))
        assertEquals(16 * 2352, ring().available())
    }

    @Test fun nativePlaybackSeekWhileReadBlockedDiscardsOldPcmWithoutPausingNewRequest() {
        ready(toc(48))
        val entered = gate()
        val reader = object : org.open2352.player.rip.secure.PlaybackReader {
            var first = true
            override fun read(lba: Int, sectors: Int, queuedSectors: Int, exhaustionMilliseconds: Long): ByteArray {
                if (first) {
                    first = false
                    entered.block()
                    throw ScsiException("obsolete deadline", fault = ScsiFault.DEADLINE)
                }
                return ByteArray(sectors * 2352) { lba.toByte() }
            }
            override fun reset() {}
            override fun cancel() {}
            override fun workerFinished() {}
        }
        p.setPlaybackReaderFactory { _, _, _ -> reader }
        set("playRequest", true)
        set("state", CdPlayer.STATE_PLAYING)
        val thread = run("readerRunnable", "cd-reader")
        set("readThread", thread)
        entered.await()
        synchronized(get("ctrl")!!) { call("seekLocked", arrayOf(Int::class.javaPrimitiveType!!), 132) }
        entered.proceed.countDown()
        until { ring().available() == 16 * 2352 || !thread.isAlive }
        assertEquals(CdPlayer.STATE_PLAYING, p.state)
        assertEquals(16 * 2352, ring().available())
        worker("seek-handoff") { assertTrue(p.awaitPlaybackStopped()) }.join(5000)
    }

    @Test fun nativePlaybackQueueStopsReadingAtFourSecondsWithoutConsumer() {
        ready(toc(400))
        val type = Class.forName("org.open2352.player.rip.secure.PlaybackReader")
        val calls = Collections.synchronizedList(mutableListOf<Int>())
        val reader = Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
            when (method.name) {
                "getPositionUnverified" -> false
                "read" -> {
                    calls.add(args!![0] as Int)
                    ByteArray((args[1] as Int) * 2352)
                }
                else -> null
            }
        }
        val factory: (Drive, Toc, Long) -> Any = { _, _, _ -> reader }
        p.javaClass.getMethod("setPlaybackReaderFactory", kotlin.jvm.functions.Function3::class.java).invoke(p, factory)
        set("playRequest", true)
        val thread = run("readerRunnable", "cd-reader")
        set("readThread", thread)
        until { ring().available() >= 288 * 2352 }
        assertEquals(300 * 2352, ring().capacity())
        assertTrue(ring().available() <= 300 * 2352)
        worker("queue-handoff") { assertTrue(p.awaitPlaybackStopped()) }.join(5000)
        assertTrue(calls.size <= 18)
    }

    @Test fun playbackPositionProvenanceFollowsPublishedSegmentAndClearsOnSeek() {
        ready(toc(400))
        p.setPlaybackReaderFactory { _, _, _ ->
            object : org.open2352.player.rip.secure.PlaybackReader {
                override val positionUnverified = true
                override fun read(lba: Int, sectors: Int, queuedSectors: Int, exhaustionMilliseconds: Long) = ByteArray(sectors * 2352)
                override fun reset() {}
                override fun cancel() {}
                override fun workerFinished() {}
            }
        }
        set("playRequest", true)
        val thread = run("readerRunnable", "position-status-reader")
        set("readThread", thread)
        until { ring().available() >= 288 * 2352 }
        assertTrue(p.playbackPositionUnverified)
        worker("position-status-stop") { assertTrue(p.awaitPlaybackStopped()) }.join(5000)
        synchronized(get("ctrl")!!) { call("seekLocked", arrayOf(Int::class.javaPrimitiveType!!), 120) }
        assertFalse(p.playbackPositionUnverified)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun prebufferReadsKeepPreparationBudgetAfterFirstChunk() {
        ready(toc(400))
        val budgets = Collections.synchronizedList(mutableListOf<Long>())
        p.setPlaybackReaderFactory { _, _, _ ->
            object : org.open2352.player.rip.secure.PlaybackReader {
                override fun read(lba: Int, sectors: Int, queuedSectors: Int, exhaustionMilliseconds: Long): ByteArray {
                    budgets.add(exhaustionMilliseconds - System.nanoTime() / 1_000_000L)
                    return ByteArray(sectors * 2352)
                }
                override fun reset() {}
                override fun cancel() {}
                override fun workerFinished() {}
            }
        }
        set("playRequest", true)
        val thread = run("readerRunnable", "prebuffer-budget-reader")
        set("readThread", thread)
        until { ring().available() >= 288 * 2352 }
        worker("prebuffer-budget-stop") { assertTrue(p.awaitPlaybackStopped()) }.join(5000)
        assertTrue(budgets.size >= 3)
        assertTrue("Third prebuffer read must not use a draining queue deadline", budgets[2] >= 4900L)
    }

    @Test fun unfinishedPlaybackCleanupBlocksResumeAndPreservesCause() {
        ready(toc(160))
        val original = ScsiException("partial READ CD", fault = ScsiFault.TRANSPORT)
        val quarantine = ScsiException("unfinished transport", -1, null, original, -1, -1, ScsiFault.RECOVERY)
        var constructions = 0
        p.setPlaybackReaderFactory { _, _, _ ->
            constructions++
            object : org.open2352.player.rip.secure.PlaybackReader {
                override fun read(lba: Int, sectors: Int, queuedSectors: Int, exhaustionMilliseconds: Long): ByteArray = throw original
                override fun reset() {}
                override fun cancel() {}
                override fun workerFinished() { throw quarantine }
            }
        }
        set("playRequest", true)
        val thread = run("readerRunnable", "quarantined-reader")
        thread.join(5000)
        assertFalse(thread.isAlive)
        assertSame(quarantine, get("audioOwnershipFailure"))
        assertSame(original, (get("audioOwnershipFailure") as Throwable).cause)
        assertEquals(CdPlayer.STATE_ERROR, p.state)
        assertEquals(100, get("readLba"))
        assertEquals(0, ring().available())
        p.resume()
        assertEquals(1, constructions)
        worker("quarantine-borrow") { assertFalse(p.awaitPlaybackStopped()) }.join(5000)
    }

    @Test fun nativePlaybackFailurePausesWithoutSkippingFailedRange() {
        ready(toc(160))
        val type = try { Class.forName("org.open2352.player.rip.secure.PlaybackReader") } catch (_: ClassNotFoundException) { null }
        assertNotNull("Separate playback reader missing", type)
        val calls = Collections.synchronizedList(mutableListOf<String>())
        val reader = Proxy.newProxyInstance(type!!.classLoader, arrayOf(type)) { _, method, args ->
            calls.add(method.name)
            when (method.name) {
                "read" -> throw ScsiException("bounded playback failure", fault = ScsiFault.DEADLINE)
                else -> null
            }
        }
        val factory: (Drive, Toc, Long) -> Any = { _, _, _ -> reader }
        p.javaClass.getMethod("setPlaybackReaderFactory", kotlin.jvm.functions.Function3::class.java).invoke(p, factory)
        set("playRequest", true)
        val thread = run("readerRunnable", "cd-reader")
        thread.join(5000)
        assertFalse(thread.isAlive)
        assertEquals(100, get("readLba"))
        assertEquals(0, ring().available())
        assertEquals(CdPlayer.STATE_PAUSED, p.state)
        assertEquals(1, calls.count { it == "read" })
        assertEquals(1, calls.count { it == "workerFinished" })
    }

    @Test fun nativePlaybackExactBytesResetOnSeekAndWorkerFinishesBeforeHandoff() {
        ready(toc(32))
        val type = try { Class.forName("org.open2352.player.rip.secure.PlaybackReader") } catch (_: ClassNotFoundException) { null }
        assertNotNull("Separate playback reader missing", type)
        val calls = Collections.synchronizedList(mutableListOf<String>())
        val reader = Proxy.newProxyInstance(type!!.classLoader, arrayOf(type)) { _, method, args ->
            calls.add(method.name)
            when (method.name) {
                "getPositionUnverified" -> false
                "read" -> ByteArray((args!![1] as Int) * 2352) { i -> ((args[0] as Int) + i).toByte() }
                else -> null
            }
        }
        val factory: (Drive, Toc, Long) -> Any = { _, _, _ -> reader }
        p.javaClass.getMethod("setPlaybackReaderFactory", kotlin.jvm.functions.Function3::class.java).invoke(p, factory)
        set("playRequest", true)
        val thread = run("readerRunnable", "cd-reader")
        set("readThread", thread)
        until { ring().available() == 32 * 2352 }
        val actual = ByteArray(32 * 2352)
        assertEquals(actual.size, ring().read(actual, 0, actual.size))
        assertArrayEquals(ByteArray(16 * 2352) { (100 + it).toByte() } + ByteArray(16 * 2352) { (116 + it).toByte() }, actual)
        synchronized(get("ctrl")!!) { call("seekLocked", arrayOf(Int::class.javaPrimitiveType!!), 100) }
        until { synchronized(calls) { calls.count { it == "reset" } >= 2 } && ring().available() == 32 * 2352 }
        val handoff = worker("native-handoff") { assertTrue(p.awaitPlaybackStopped()) }
        handoff.join(5000)
        assertFalse(handoff.isAlive)
        assertEquals(1, calls.count { it == "workerFinished" })
    }

    @Test fun stage3InvalidationAndReleaseClearPublishedSpeedEvidence() {
        ready(toc(75))
        val speed = CdPlayer::class.java.methods.firstOrNull { it.name == "getSpeedSnapshot" }
        assertNotNull("Media speed snapshot is missing", speed)
        val field = CdPlayer::class.java.getDeclaredField("speedSnapshot").apply { isAccessible = true }
        field.set(p, DriveSpeedSnapshot(0, 5644, 1411, SpeedSource.MODE_SENSE_10))
        p.invalidateMedia(d)
        assertNull(speed!!.invoke(p))
        field.set(p, DriveSpeedSnapshot(1, 5644, 1411, SpeedSource.MODE_SENSE_10))
        p.release()
        assertNull(speed.invoke(p))
    }
    @Test fun stage3EjectImmediatelyClearsReportedSpeedBeforeUsbReturns() {
        ready(toc(75)); d.disc = toc(150)
        set("speedSnapshot", DriveSpeedSnapshot(0, 5644, 1411, SpeedSource.MODE_SENSE_10))
        val blocked = gate(); d.ejectGate = blocked
        p.eject(); blocked.await()
        assertNull(p.speedSnapshot)
        assertNull(p.toc)
        p.release(); blocked.proceed.countDown()
    }
    @Test fun stage3DiscWatcherPublishesOnlyCurrentWorkerEvidence() {
        ready(toc(75))
        d.disc = toc(150)
        call("startDiscWatcher")
        until { get("discWatchThread") == null }
        assertNotNull(p.speedSnapshot)
        assertEquals(5644L, p.speedSnapshot!!.maximumReadKbps)
        assertEquals(0L, p.speedSnapshot!!.generation)
        assertEquals("cd-discwatch", d.worker!!.name)
    }
    @Test fun stage3LateQueryCannotRestoreInvalidatedEvidence() {
        ready(toc(75))
        d.disc = toc(150)
        val blocked = gate()
        d.speedGate = blocked
        call("startDiscWatcher")
        blocked.await()
        p.invalidateMedia(d)
        blocked.proceed.countDown()
        workers.toList().forEach { it.join(5000) }
        assertNull(p.speedSnapshot)
        assertNull(p.toc)
    }
    @Test fun reviewWatcherStopsProtocolQuery() = assertWatcherTerminal(ScsiFault.PROTOCOL)
    @Test fun reviewWatcherStopsFailedRecoveryQuery() = assertWatcherTerminal(ScsiFault.RECOVERY)
    @Test fun reviewWatcherStopsTransportQuery() = assertWatcherTerminal(ScsiFault.TRANSPORT)
    @Test fun reviewWatcherStopsDeadlineQuery() = assertWatcherTerminal(ScsiFault.DEADLINE)
    @Test fun reviewWatcherStopsUnknownQuery() = assertWatcherTerminal(ScsiFault.UNKNOWN)
    @Test fun reviewWatcherStopsCancelledQueryWithoutMediaNotification() = assertWatcherTerminal(ScsiFault.CANCELLED)

    private fun assertWatcherTerminal(fault: ScsiFault) {
        val commands: MutableList<Int> = Collections.synchronizedList(ArrayList())
        val blocked = gate()
        val marker = ScsiException("watcher-$fault-marker", fault = fault).apply {
            if (fault == ScsiFault.RECOVERY) addSuppressed(ScsiException("failed recovery trigger", fault = ScsiFault.PROTOCOL))
        }
        val transport = object : ScsiTransport {
            override fun execute(cdb: ByteArray?, dataOut: ByteArray?, dataInLen: Int, timeoutMs: Int): ByteArray? {
                val opcode = cdb!![0].toInt() and 255; commands.add(opcode)
                if (opcode == 0x5a) { blocked.block(); throw marker }
                return if (opcode == 0x43) byteArrayOf(0,18,1,1,0,0,1,0,0,0,0,100,0,0,-86,0,0,0,0,-81) else ByteArray(dataInLen)
            }
            override fun resetRecovery() { fail("Watcher must not recover a terminal query") }
            override fun close() {}
        }
        ready(toc(75)); set("drive", Drive(transport, { 0L }, {}))
        set("speedSnapshot", DriveSpeedSnapshot(0,5644,1411,SpeedSource.MODE_SENSE_10))
        call("startDiscWatcher"); blocked.await()
        val watcher = get("discWatchThread") as Thread
        workers.add(watcher); watcher.setUncaughtExceptionHandler { _, error -> recordWorkerFailure(error) }
        blocked.proceed.countDown(); watcher.join(1800)
        assertEquals("No command after failing query", listOf(0,0x1b,0xbb,0x43,0x5a), commands)
        assertFalse("Terminal watcher must terminate", watcher.isAlive)
        assertNull(p.speedSnapshot)
        assertEquals(CdPlayer.STATE_ERROR,p.state)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1,events.values.count { it.startsWith("error:") && it.contains(marker.message!!) })
        if (fault == ScsiFault.CANCELLED) {
            assertEquals(0L,get("connectionGeneration"))
            assertFalse("Cancellation is not media invalidation",events.values.contains("toc:null"))
        }
    }

    @Test @Config(shadows = [ConnectBoundary::class])
    fun reviewBlockedReconnectClearsEvidenceBeforeRetirement() {
        ready(toc(75)); set("speedSnapshot",DriveSpeedSnapshot(0,5644,1411,SpeedSource.MODE_SENSE_10))
        set("playRequest",true)
        val blocked = gate(); d.readGate = blocked
        val reader = run("readerRunnable","review-reconnect-reader"); set("readThread",reader); blocked.await()
        try {
            p.connect(null,null)
            assertNull("Reconnect must clear old speed before waiting for reader",p.speedSnapshot)
        } finally { blocked.proceed.countDown(); reader.join(5000); joinConnections() }
    }

    @Test @Config(shadows = [ConnectBoundary::class])
    fun reviewFailedReconnectCannotRetainOldEvidence() {
        ready(toc(75)); set("speedSnapshot",DriveSpeedSnapshot(0,5644,1411,SpeedSource.MODE_SENSE_10))
        ConnectBoundary.tocFailure = ScsiException("failed reconnect")
        try { p.connect(null,null); joinConnections(); assertEquals(CdPlayer.STATE_ERROR,p.state); assertNull(p.speedSnapshot) }
        finally { ConnectBoundary.tocFailure = null }
    }

    @Test @Config(shadows = [ConnectBoundary::class])
    fun reviewNoDiscReconnectCannotRetainOldEvidence() {
        ready(toc(75)); set("speedSnapshot",DriveSpeedSnapshot(0,5644,1411,SpeedSource.MODE_SENSE_10))
        ConnectBoundary.tocFailure = ScsiException("no disc",2,byteArrayOf(0x72,2,0x3a,0,0,0,0,0))
        ConnectBoundary.failureOpcode = 0; ConnectBoundary.commandFailure = ConnectBoundary.tocFailure
        try {
            p.connect(null,null); joinConnections()
            assertEquals(CdPlayer.STATE_NO_DISC,p.state); assertNull(p.speedSnapshot)
        } finally {
            (get("discWatchThread") as? Thread)?.let { workers.add(it) }
            call("stopDiscWatcher"); ConnectBoundary.tocFailure = null; ConnectBoundary.commandFailure = null; ConnectBoundary.failureOpcode = -1
        }
    }

    @Test fun reviewDisconnectClearsEvidenceBeforeBlockedRetirement() {
        ready(toc(75)); set("speedSnapshot",DriveSpeedSnapshot(0,5644,1411,SpeedSource.MODE_SENSE_10)); set("playRequest",true)
        val blocked = gate(); d.readGate = blocked
        val reader = run("readerRunnable","review-disconnect-reader"); set("readThread",reader); blocked.await()
        val closer = worker("review-disconnect") { call("disconnect") }
        try { until { get("connectionGeneration") == 1L }; assertNull(p.speedSnapshot) }
        finally { blocked.proceed.countDown(); reader.join(5000); closer.join(5000) }
    }

    @Test @Config(shadows = [ConnectBoundary::class])
    fun reviewLateWatcherQueryCannotRestoreEvidenceAfterReconnect() {
        ready(toc(75)); d.disc = toc(150)
        val blocked = gate(); d.speedGate = blocked
        call("startDiscWatcher"); blocked.await()
        val watcher = get("discWatchThread") as Thread
        try {
            p.connect(null,null)
            assertNull(p.speedSnapshot)
            blocked.proceed.countDown(); watcher.join(5000); joinConnections()
            assertNotNull(p.speedSnapshot)
            assertEquals(1L,p.speedSnapshot!!.generation)
            assertNull("Replacement query had no device speed report",p.speedSnapshot!!.maximumReadKbps)
        } finally { blocked.proceed.countDown(); watcher.join(5000); joinConnections() }
    }

    @Test fun reviewWatcherKeepsNoDiscAndNotReadyPolling() {
        for (asc in listOf(0x3a,0x04)) {
            val commands: MutableList<Int> = Collections.synchronizedList(ArrayList())
            val secondReady = gate()
            val transport = object : ScsiTransport {
                override fun execute(cdb: ByteArray?, dataOut: ByteArray?, dataInLen: Int, timeoutMs: Int): ByteArray? {
                    val opcode = cdb!![0].toInt() and 255; commands.add(opcode)
                    if (commands.size == 1) throw ScsiException("poll",2,byteArrayOf(0x72,2,asc.toByte(),0,0,0,0,0))
                    if (commands.size == 2) secondReady.block()
                    return if (opcode == 0x43) byteArrayOf(0,18,1,1,0,0,1,0,0,0,0,100,0,0,-86,0,0,0,0,-81) else ByteArray(dataInLen)
                }
                override fun resetRecovery() { fail("No recovery for readiness polling") }
                override fun close() {}
            }
            // Constant time plus an interrupted-free immediate pause makes Drive readiness
            // retry once on NOT READY; NO DISC retries at the watcher boundary instead.
            set("drive",Drive(transport,{0L},{})); set("state",CdPlayer.STATE_NO_DISC)
            call("startDiscWatcher"); secondReady.await()
            val watcher = get("discWatchThread") as Thread; workers.add(watcher)
            watcher.setUncaughtExceptionHandler { _, error -> recordWorkerFailure(error) }
            secondReady.proceed.countDown(); watcher.join(5000); assertFalse(watcher.isAlive)
            assertEquals(listOf(0,0,0x1b,0xbb,0x43,0x5a,0x1a,0xac),commands)
            assertEquals(CdPlayer.STATE_READY,p.state)
        }
    }

    @Test fun discWatcherAcknowledgesInsertedMediumChangeBeforePublishingNewToc() {
        val commands = arrayListOf<Int>()
        val backend = object : ScsiTransport {
            override fun execute(cdb: ByteArray?, dataOut: ByteArray?, dataInLen: Int, timeoutMs: Int): ByteArray? {
                val opcode = cdb!![0].toInt() and 255
                commands.add(opcode)
                if (commands.size == 1) throw ScsiException("medium changed", 1,
                    byteArrayOf(0x72, 6, 0x28, 0, 0, 0, 0, 0))
                return if (opcode == 0x43) byteArrayOf(0,18,1,1,0,0,1,0,0,0,0,100,0,0,-86,0,0,0,0,-81) else ByteArray(dataInLen)
            }
            override fun resetRecovery() { fail("Completed medium-change command does not require BOT reset") }
            override fun close() {}
        }
        set("drive", Drive(backend, { 0L }, {}))
        set("state", CdPlayer.STATE_NO_DISC)
        call("startDiscWatcher")
        val watcher = get("discWatchThread") as? Thread
        watcher?.let { workers.add(it); it.join(5000); assertFalse(it.isAlive) }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(CdPlayer.STATE_READY, p.state)
        assertNotNull(p.toc)
        assertEquals(listOf(0,0,0x1b,0xbb,0x43,0x5a,0x1a,0xac), commands)
        assertTrue(events.values.contains("toc:1"))
    }

    @Test fun discWatcherKeepsPollingWhenMediumChangeArrivesAtReadyDeadline() {
        var now = 0L
        val commands = arrayListOf<Int>()
        val backend = object : ScsiTransport {
            override fun execute(cdb: ByteArray?, dataOut: ByteArray?, dataInLen: Int, timeoutMs: Int): ByteArray? {
                val opcode = cdb!![0].toInt() and 255
                commands.add(opcode)
                if (commands.size == 1) {
                    now = 3_000_000_000L
                    throw ScsiException("medium changed at readiness boundary", 1,
                        byteArrayOf(0x72, 6, 0x28, 0, 0, 0, 0, 0))
                }
                return if (opcode == 0x43) byteArrayOf(0,18,1,1,0,0,1,0,0,0,0,100,0,0,-86,0,0,0,0,-81) else ByteArray(dataInLen)
            }
            override fun resetRecovery() { fail("Completed medium-change status needs no BOT reset") }
            override fun close() {}
        }
        set("drive", Drive(backend, { now }, {}))
        set("state", CdPlayer.STATE_NO_DISC)
        call("startDiscWatcher")
        val watcher = get("discWatchThread") as? Thread
        watcher?.let { workers.add(it); it.join(5000); assertFalse(it.isAlive) }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(CdPlayer.STATE_READY, p.state)
        assertNotNull(p.toc)
        assertEquals(listOf(0,0,0x1b,0xbb,0x43,0x5a,0x1a,0xac), commands)
    }

    private fun joinConnections() {
        @Suppress("UNCHECKED_CAST")
        val connections = synchronized(get("ctrl")!!) { (get("connectWorkers") as List<Thread>).toList() }
        for (connection in connections) { connection.join(5000); assertFalse(connection.isAlive) }
    }

    @Test fun listenerNullPreservesIllegalArgument() { try { CdPlayer(null); fail() } catch (e: IllegalArgumentException) { assertEquals("listener == null", e.message) } }
    @Test fun volatilePublicationAndSeparateControlMonitor() {
        assertNotSame(p, get("ctrl")); for (n in arrayOf("state", "released", "playRequest", "endOfDiscData", "playMode", "toc", "discWatchThread", "readLba", "baseLba", "playedBytes", "prebuffered", "currentTrackIndex")) assertTrue(n, Modifier.isVolatile(CdPlayer::class.java.getDeclaredField(n).modifiers))
        for (n in arrayOf("seekGen", "shufflePos", "readThread", "audioThread")) assertFalse(n, Modifier.isVolatile(CdPlayer::class.java.getDeclaredField(n).modifiers)); assertFalse(Modifier.isSynchronized(CdPlayer::class.java.getMethod("pause").modifiers))
    }
    @Test fun pauseSeekDoesNotAutoplayClampsAndFlushes() {
        ready(toc(750)); audio(); set("state", CdPlayer.STATE_PLAYING); set("playRequest", true); p.pause(); p.seekTo(99)
        assertEquals(849, get("readLba")); assertEquals(849, get("baseLba")); assertEquals(0L, get("playedBytes")); assertEquals(false, get("playRequest")); assertEquals(CdPlayer.STATE_PAUSED, p.state)
        assertEquals(listOf("new", "pause", "pause", "flush"), AudioBoundary.calls); p.seekTo(-1); assertEquals(100, get("readLba")); assertFalse(AudioBoundary.calls.contains("play"))
    }
    @Test @Config(shadows = [ConnectBoundary::class])
    fun blockedAudioPublicationKeepsServiceLoanLockFreeAndPreventsReplacementOpen() {
        ready(toc(750)); audio(); set("state", CdPlayer.STATE_READY); set("playRequest", true); set("prebuffered", true)
        ring().write(ByteArray(2352), 0, 2352)
        val blocked = gate(); AudioBoundary.writeGate = blocked
        val audio = run("audioRunnable", "loan-blocked-audio"); set("audioThread", audio); set("readThread", null); blocked.await()
        val service = Robolectric.buildService(org.open2352.player.ui.PlayerService::class.java).create().get()
        org.open2352.player.ui.PlayerService::class.java.getDeclaredField("player").apply { isAccessible = true }.set(service, p)
        authorizeRipLoan(service)
        val result = AtomicReference<Boolean>()
        ConnectBoundary.opened = 0
        val loan = worker("audio-service-loan") { result.set(service.borrowDriveForRip(d)) }
        try {
            until { get("readerStopping") == true }
            synchronized(service) { assertSame(p, service.getPlayer()) }
            service.connectDevice(null)
            assertEquals(0, ConnectBoundary.opened)
            assertNull(result.get())
            blocked.proceed.countDown(); loan.join(5000); audio.join(5000)
            assertEquals(true, result.get())
            service.releaseRipDrive(d)
        } finally { blocked.proceed.countDown(); loan.join(5000); service.onDestroy() }
    }

    @Test @Config(shadows=[ConnectBoundary::class])
    fun timedOutBorrowCannotReconnectAfterActualReaderRetires() {
        ready(toc(750)); set("playRequest",true); ConnectBoundary.opened=0
        val blocked=gate(); d.readGate=blocked
        val reader=run("readerRunnable","poisoned-native"); set("readThread",reader); blocked.await()
        val loan=worker("poisoned-loan") { assertFalse(p.awaitPlaybackStopped()) }
        try {
            loan.join(2000); assertFalse(loan.isAlive); assertWorkersSucceeded()
            blocked.proceed.countDown(); reader.join(5000)
            p.connect(null,null); joinConnections()
            assertEquals("Unsafe ownership must poison direct reopen",0,ConnectBoundary.opened)
        } finally { blocked.proceed.countDown() }
    }

    @Test fun disconnectBlockedSinkCleanupRemainsOwnedBeyondCallerBudget() {
        ready(toc(750)); val blocked=gate()
        val sink=object : AudioSink {
            override fun play() {}; override fun pause() { blocked.block() }; override fun flush() {}
            override fun stop() {}; override fun release() {}
            override fun write(data: ByteArray,offset: Int,length: Int)=length
            override val playbackHeadPosition=0
        }
        p.setAudioSinkFactory { sink }; audio(); set("readThread",null); set("audioThread",null)
        val closer=worker("finite-blocked-sink-disconnect") { call("disconnect") }; blocked.await()
        try {
            closer.join(1500); assertFalse(closer.isAlive)
            assertEquals(0,d.closes); assertEquals(1L,retirementLatch(p).count)
            blocked.proceed.countDown()
            assertTrue(retirementLatch(p).await(5,TimeUnit.SECONDS))
            assertEquals(1,d.closes); assertFalse(p.retirementOutcome!!.allowsReconnect)
        } finally { blocked.proceed.countDown(); closer.join(5000) }
    }

    @Test fun interruptedDisconnectDuringWatcherJoinReturnsWithOwnedBarrier() {
        ready(toc(750)); val blocked=gate(); d.readyGate=blocked
        call("startDiscWatcher"); blocked.await(); val watcher=get("discWatchThread") as Thread
        val preserved=AtomicReference<Boolean>()
        val closer=worker("late-interrupted-watcher-disconnect") { call("disconnect"); preserved.set(Thread.currentThread().isInterrupted) }
        try {
            until { get("discWatchThread") == null && get("readerStopping") == true && closer.state == Thread.State.WAITING || closer.state == Thread.State.TIMED_WAITING }
            closer.interrupt(); closer.join(1500)
            assertFalse("Watcher retirement made interrupted caller unbounded",closer.isAlive)
            assertEquals(true,preserved.get()); assertEquals(0,d.closes)
            assertEquals(1L,retirementLatch(p).count); assertNotNull(get("audioOwnershipFailure"))
            blocked.proceed.countDown(); watcher.join(5000)
            assertTrue(retirementLatch(p).await(5,TimeUnit.SECONDS))
            assertEquals(1,d.closes); assertFalse(p.retirementOutcome!!.allowsReconnect)
        } finally { blocked.proceed.countDown(); closer.join(5000) }
    }

    @Test fun disconnectFinalAudioReservationHasFiniteCallerAndActualBarrier() {
        ready(toc(750)); audio(); set("readThread",null); set("audioThread",null)
        val blocked=gate(); val publication=get("audioPublication") as java.util.concurrent.locks.ReentrantLock
        val reservation=worker("final-disconnect-reservation") { publication.lock(); try { blocked.block() } finally { publication.unlock() } }; blocked.await()
        val closer=worker("finite-final-lock-disconnect") { call("disconnect") }
        try {
            closer.join(1600)
            assertFalse("Final publication lock made disconnect caller unbounded",closer.isAlive)
            assertEquals(0,d.closes); assertEquals(1L,retirementLatch(p).count)
            assertNotNull(get("audioOwnershipFailure"))
            synchronized(get("ctrl")!!) { assertSame(d,p.drive) }
            blocked.proceed.countDown(); reservation.join(5000)
            assertTrue(retirementLatch(p).await(5,TimeUnit.SECONDS))
            assertEquals(1,d.closes); assertFalse(p.retirementOutcome!!.allowsReconnect)
        } finally { blocked.proceed.countDown(); closer.join(5000) }
    }

    @Test fun releaseAcquisitionRaceCannotUseLockStateAsOwnershipProof() {
        ready(toc(750)); audio(); set("readThread",null); set("audioThread",null)
        val acquisition=gate(); val observed=java.util.concurrent.atomic.AtomicInteger()
        val lock=object : java.util.concurrent.locks.ReentrantLock() {
            override fun isLocked(): Boolean { observed.incrementAndGet(); return false }
            override fun lock() { acquisition.block(); super.lock() }
        }
        set("audioPublication",lock)
        val closer=worker("release-acquisition-race") { p.release() }; acquisition.await()
        try {
            closer.join(1600)
            assertFalse("Acquisition race entered caller-owned cleanup",closer.isAlive)
            assertEquals("Lock-state observation cannot authorize cleanup",0,observed.get())
            assertEquals(0,d.closes); assertEquals(1L,retirementLatch(p).count)
            acquisition.proceed.countDown()
            assertTrue(retirementLatch(p).await(5,TimeUnit.SECONDS)); assertEquals(1,d.closes)
        } finally { acquisition.proceed.countDown(); closer.join(5000) }
    }

    @Test fun releaseWithoutWorkersStillOwnsBlockedCleanupAndFiniteCaller() {
        ready(toc(750)); val blocked=gate(); val stops=java.util.concurrent.atomic.AtomicInteger(); val releases=java.util.concurrent.atomic.AtomicInteger()
        val sink=object : AudioSink {
            override fun play() {}; override fun pause() {}; override fun flush() {}
            override fun stop() { stops.incrementAndGet(); blocked.block() }
            override fun release() { releases.incrementAndGet() }
            override fun write(data: ByteArray,offset: Int,length: Int)=length
            override val playbackHeadPosition=0
        }
        p.setAudioSinkFactory { sink }; audio(); set("readThread",null); set("audioThread",null)
        val closer=worker("workerless-finite-release") { p.release() }
        blocked.await()
        try {
            closer.join(1600)
            assertFalse("Check-then-cleanup release caller became unbounded",closer.isAlive)
            assertNotSame(closer,get("releaseThread")); assertEquals(0,d.closes)
            assertEquals(0,releases.get()); assertEquals(1L,retirementLatch(p).count)
            p.release(); blocked.proceed.countDown()
            assertTrue(retirementLatch(p).await(5,TimeUnit.SECONDS))
            assertEquals(1,stops.get()); assertEquals(1,releases.get()); assertEquals(1,d.closes)
            assertFalse(p.retirementOutcome!!.allowsReconnect)
        } finally { blocked.proceed.countDown(); closer.join(5000) }
    }

    @Test fun blockedWriteStopThenReleaseNeverClosesSinkOrBackendMidCall() {
        ready(toc(750)); val sink=IndependentSink(); p.setAudioSinkFactory { sink }; audio()
        set("state",CdPlayer.STATE_PLAYING); set("playRequest",true); set("prebuffered",true)
        ring().write(ByteArray(2352),0,2352)
        val blocked=gate(); sink.blocked=blocked
        val audio=run("audioRunnable","cleanup-blocked-write"); set("audioThread",audio); set("readThread",null); blocked.await()
        try {
            p.stopPlayback(); p.release()
            assertEquals(0,d.closes); assertFalse(sink.calls.contains("release")); assertFalse(sink.calls.contains("flush"))
            assertEquals(1L,retirementLatch(p).count)
            blocked.proceed.countDown(); audio.join(5000)
            assertTrue(retirementLatch(p).await(5,TimeUnit.SECONDS))
            assertEquals(0L,get("playedBytes"))
            assertTrue(sink.calls.indexOf("write-exit") < sink.calls.indexOf("release"))
            assertEquals(1,sink.calls.count { it == "stop" }); assertEquals(1,sink.calls.count { it == "release" })
            assertEquals(1,d.closes)
        } finally { blocked.proceed.countDown() }
    }

    @Test fun blockedWriteDisconnectSerializesPauseFlushBeforeBackendClosure() {
        ready(toc(750)); val sink=IndependentSink(); p.setAudioSinkFactory { sink }; audio()
        set("state",CdPlayer.STATE_PLAYING); set("playRequest",true); set("prebuffered",true)
        ring().write(ByteArray(2352),0,2352)
        val blocked=gate(); sink.blocked=blocked
        val audio=run("audioRunnable","disconnect-blocked-write"); set("audioThread",audio); set("readThread",null); blocked.await()
        val closer=worker("serialized-write-disconnect") { call("disconnect") }
        try {
            until { get("readerStopping") == true }
            assertEquals(0,d.closes); assertFalse(sink.calls.contains("flush"))
            blocked.proceed.countDown(); closer.join(5000); audio.join(5000); assertWorkersSucceeded()
            assertTrue(sink.calls.indexOf("write-exit") < sink.calls.indexOf("flush"))
            assertEquals(0L,get("playedBytes")); assertEquals(1,d.closes)
        } finally { blocked.proceed.countDown(); closer.join(5000) }
    }

    @Test fun blockedSinkFactoryCannotAuthorizeServiceBorrow() {
        ready(toc(750)); val blocked=gate(); val sink=IndependentSink()
        p.setAudioSinkFactory { blocked.block(); sink }; noThreads()
        val construction=worker("borrow-sink-construction") { call("ensureThreads") }; blocked.await()
        set("readThread",null); set("audioThread",null)
        val service=Robolectric.buildService(org.open2352.player.ui.PlayerService::class.java).create().get()
        org.open2352.player.ui.PlayerService::class.java.getDeclaredField("player").apply { isAccessible=true }.set(service,p)
        val result=AtomicReference<Boolean>()
        val loan=worker("construction-service-loan") { result.set(service.borrowDriveForRip(d)) }
        try {
            loan.join(2000); assertFalse(loan.isAlive)
            synchronized(service) { assertSame(p,service.getPlayer()) }
            assertEquals("In-flight construction authorized backend loan",false,result.get())
            assertEquals(0,d.closes)
        } finally { blocked.proceed.countDown(); construction.join(5000); loan.join(5000); service.onDestroy() }
    }

    @Test fun thrownSinkFactoryHasOwnedFailureWithoutLeakedReservation() {
        ready(toc(750)); val failure=IllegalStateException("factory-failure")
        p.setAudioSinkFactory { throw failure }; noThreads()
        call("ensureThreads")
        assertSame(failure,get("audioOwnershipFailure"))
        assertEquals(CdPlayer.STATE_ERROR,p.state)
        assertTrue((get("sinkConstructions") as List<*>).isEmpty())
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1,events.values.count { it.startsWith("error:") })
    }

    @Test fun staleSinkCleanupFailuresRemainSingleOwnedRetirementFailures() {
        ready(toc(750)); val blocked=gate()
        val stopFailure=IllegalStateException("stale-stop"); val releaseFailure=IllegalStateException("stale-release")
        val sink=object : AudioSink {
            override fun play() {}; override fun pause() {}; override fun flush() {}
            override fun stop() { throw stopFailure }; override fun release() { throw releaseFailure }
            override fun write(data: ByteArray,offset: Int,length: Int)=length
            override val playbackHeadPosition=0
        }
        p.setAudioSinkFactory { blocked.block(); sink }; noThreads()
        val construction=worker("stale-failing-construction") { call("ensureThreads") }; blocked.await()
        set("readThread",null); set("audioThread",null)
        try {
            p.release(); blocked.proceed.countDown(); construction.join(5000)
            assertTrue(retirementLatch(p).await(5,TimeUnit.SECONDS)); assertWorkersSucceeded()
            assertEquals(listOf(stopFailure,releaseFailure),p.retirementOutcome!!.failures)
            assertFalse(p.retirementOutcome!!.allowsReconnect)
        } finally { blocked.proceed.countDown() }
    }

    @Test fun releaseCleanupCannotOvertakeReservedSinkCall() {
        ready(toc(750)); val sink=IndependentSink(); p.setAudioSinkFactory { sink }; audio()
        set("readThread",null); set("audioThread",null)
        val blocked=gate(); val publication=get("audioPublication") as java.util.concurrent.locks.ReentrantLock
        val reservation=worker("reserved-sink-call") { publication.lock(); try { blocked.block() } finally { publication.unlock() } }
        blocked.await()
        val release=worker("reserved-sink-release") { p.release() }
        try {
            until { get("released") == true }
            release.join(2000)
            assertFalse("Reserved sink I/O made release caller unbounded",release.isAlive)
            assertFalse("Release overtook reserved sink I/O",sink.calls.contains("release"))
            assertEquals(0,d.closes)
            blocked.proceed.countDown(); reservation.join(5000); release.join(5000)
            assertTrue(retirementLatch(p).await(5,TimeUnit.SECONDS))
            assertEquals(1,sink.calls.count { it == "release" }); assertEquals(1,d.closes)
        } finally { blocked.proceed.countDown(); release.join(5000) }
    }

    @Test fun releaseDuringBlockedConstructionRetainsBarrierUntilStaleDisposal() {
        ready(toc(750)); val blocked=gate(); val sink=IndependentSink()
        p.setAudioSinkFactory { blocked.block(); sink }; noThreads()
        val construction=worker("release-sink-construction") { call("ensureThreads") }; blocked.await()
        set("readThread",null); set("audioThread",null)
        try {
            p.release()
            assertEquals(0,d.closes); assertEquals(1L,retirementLatch(p).count)
            blocked.proceed.countDown(); construction.join(5000)
            assertTrue(retirementLatch(p).await(5,TimeUnit.SECONDS))
            assertEquals(1,sink.calls.count { it == "release" }); assertNull(get("audioTrack"))
        } finally { blocked.proceed.countDown() }
    }

    @Test fun blockedSinkFactoryLeavesControlResponsiveAndRetiresStaleSink() {
        ready(toc(750)); val blocked=gate(); val sink=IndependentSink()
        p.setAudioSinkFactory { blocked.block(); sink }
        noThreads()
        val construction=worker("blocked-sink-construction") { call("ensureThreads") }
        blocked.await()
        val control=worker("construction-control-probe") { synchronized(get("ctrl")!!) { set("connectionGeneration",1L) } }
        try {
            control.join(500)
            assertFalse("Factory holds control monitor",control.isAlive)
            blocked.proceed.countDown(); construction.join(5000)
            assertNull(get("audioTrack"))
            assertEquals(1,sink.calls.count { it == "release" })
        } finally { blocked.proceed.countDown(); control.join(5000); construction.join(5000) }
    }

    @Test fun interruptedDisconnectReturnsBeforeActualRetirementWithInterruptPreserved() {
        ready(toc(750)); set("playRequest",true)
        val blocked=gate(); d.readGate=blocked
        val reader=run("readerRunnable","interrupt-disconnect-reader"); set("readThread",reader); blocked.await()
        val preserved=AtomicReference<Boolean>()
        val closer=worker("finite-interrupted-disconnect") { Thread.currentThread().interrupt(); call("disconnect"); preserved.set(Thread.currentThread().isInterrupted) }
        try {
            closer.join(500)
            assertFalse("Interrupted disconnect waits without a bound",closer.isAlive)
            assertEquals(true,preserved.get()); assertEquals(0,d.closes)
            assertEquals(1L,retirementLatch(p).count)
            blocked.proceed.countDown(); reader.join(5000)
            assertTrue(retirementLatch(p).await(5,TimeUnit.SECONDS))
            assertFalse(p.retirementOutcome!!.allowsReconnect)
        } finally { blocked.proceed.countDown(); closer.join(5000) }
    }

    @Test fun poisonedOwnershipCannotStartFreshPlaybackWorkers() {
        ready(toc(750)); set("playRequest",true)
        val blocked=gate(); d.readGate=blocked
        val reader=run("readerRunnable","poisoned-playback"); set("readThread",reader); blocked.await()
        val loan=worker("poisoned-playback-loan") { assertFalse(p.awaitPlaybackStopped()) }
        try {
            loan.join(2000); assertFalse(loan.isAlive)
            blocked.proceed.countDown(); reader.join(5000)
            p.playTrack(0)
            assertEquals("Poisoned owner started new playback",CdPlayer.STATE_READY,p.state)
            assertNull(get("readThread")); assertNull(get("audioThread"))
        } finally { blocked.proceed.countDown() }
    }

    @Test fun mainReleaseTimeoutPoisonsReplacementButDoesNotCompleteBarrier() {
        ready(toc(750)); set("playRequest",true)
        val blocked=gate(); d.readGate=blocked
        val reader=run("readerRunnable","main-release-timeout"); set("readThread",reader); blocked.await()
        p.release()
        try {
            val deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(2)
            while (get("audioOwnershipFailure") == null && System.nanoTime()<deadline) Thread.yield()
            assertNotNull("Async retirement never records finite join exhaustion",get("audioOwnershipFailure"))
            assertEquals(0,d.closes); assertEquals(1L,retirementLatch(p).count)
            blocked.proceed.countDown()
            assertTrue(retirementLatch(p).await(5,TimeUnit.SECONDS))
            assertFalse(p.retirementOutcome!!.allowsReconnect)
        } finally { blocked.proceed.countDown() }
    }

    @Test fun backgroundReleaseReturnsWithinBudgetWithoutClosingActiveWorker() {
        ready(toc(750)); set("playRequest",true)
        val blocked=gate(); d.readGate=blocked
        val reader=run("readerRunnable","release-native-timeout"); set("readThread",reader); blocked.await()
        val release=worker("bounded-background-release") { p.release() }
        try {
            release.join(2000)
            assertFalse("Release waited indefinitely",release.isAlive)
            assertEquals(0,d.closes)
            assertEquals(1L,retirementLatch(p).count)
            blocked.proceed.countDown()
            assertTrue(retirementLatch(p).await(5,TimeUnit.SECONDS))
            assertFalse(p.retirementOutcome!!.allowsReconnect)
        } finally { blocked.proceed.countDown(); release.join(5000) }
    }

    @Test fun workerJoinDeadlinePoisonsOwnershipButKeepsActualRetirementBarrier() {
        ready(toc(750)); set("playRequest",true)
        val blocked=gate(); d.readGate=blocked
        val reader=run("readerRunnable","timeout-native-boundary"); set("readThread",reader); blocked.await()
        val result=AtomicReference<Boolean>()
        val loan=worker("finite-worker-loan") { result.set(p.awaitPlaybackStopped()) }
        try {
            loan.join(2000)
            assertFalse("Borrow waited indefinitely instead of failing its join budget",loan.isAlive)
            assertEquals(false,result.get())
            assertEquals(0,d.closes)
            p.release()
            assertEquals(1L,retirementLatch(p).count)
            assertEquals(0,d.closes)
            blocked.proceed.countDown(); reader.join(5000)
            assertTrue(retirementLatch(p).await(5,TimeUnit.SECONDS))
            assertTrue(p.retirementOutcome!!.failures.isNotEmpty())
            assertFalse(p.awaitPlaybackStopped())
        } finally { blocked.proceed.countDown(); loan.join(5000) }
    }

    @Test fun seekDuringBlockedAudioWriteDefersFlushAndKeepsControlMonitorFree() {
        ready(toc(750)); audio(); set("state", CdPlayer.STATE_PLAYING); set("playRequest", true)
        set("prebuffered", true)
        ring().write(ByteArray(2352) { 9 }, 0, 2352)
        val blocked = gate(); AudioBoundary.writeGate = blocked
        val audio = run("audioRunnable", "blocked-audio-publication"); set("audioThread", audio); blocked.await()
        try {
            p.seekTo(1)
            synchronized(get("ctrl")!!) { assertEquals(175, get("baseLba")) }
            assertFalse("Flush overtook an in-flight old PCM write", AudioBoundary.calls.contains("flush"))
            blocked.proceed.countDown()
            until { AudioBoundary.calls.contains("flush") }
            val calls = synchronized(AudioBoundary.calls) { AudioBoundary.calls.toList() }
            assertTrue(calls.indexOfFirst { it.startsWith("write:") } < calls.indexOf("flush"))
            assertEquals("Old completion changed new seek position", 0L, get("playedBytes"))
            set("readThread", null)
            worker("publication-handoff") { assertTrue(p.awaitPlaybackStopped()) }.join(5000)
        } finally { blocked.proceed.countDown() }
    }

    @Test fun staleReadGenerationDiscardsUsbPayload() {
        ready(toc(750)); set("playRequest", true); val first = gate(); d.readGate = first; val t = run("readerRunnable", "cd-reader"); first.await(); p.seekTo(1)
        synchronized(get("ctrl")!!) { call("seekLocked", arrayOf(Int::class.javaPrimitiveType!!), 175); set("playRequest", false) }; first.proceed.countDown(); until { t.state == Thread.State.WAITING }
        assertEquals(0, ring().available()); assertEquals(175, get("readLba")); assertEquals(listOf("100:16"), d.reads); assertEquals("cd-reader", d.worker!!.name)
    }
    @Test fun readerNaturalBoundsAcrossAllFourModes() {
        for (mode in 0 until 4) {
            ready(toc(18, 19)); set("playMode", mode); set("playRequest", true); set("endOfDiscData", false); ring().abortAndClear(); ring().reset(); d.reads.clear(); val t = run("readerRunnable", "cd-reader")
            until { try { get("endOfDiscData") as Boolean } catch (e: Exception) { throw AssertionError(e) } }; set("released", true); t.interrupt(); t.join(5000); assertFalse(t.isAlive)
            assertEquals(if (mode < 2) listOf("100:16", "116:16", "132:5") else listOf("100:16", "116:2"), d.reads); assertEquals(if (mode < 2) 137 else 118, get("readLba")); assertNull(get("readThread")); set("released", false)
        }
    }
    @Test fun seededShuffleCycleDoesNotRepeatAndAvoidsPreviousTail() {
        ready(toc(75, 75, 75, 75)); (get("random") as Random).setSeed(1234); set("playMode", CdPlayer.MODE_SHUFFLE); val result = arrayListOf<Int>()
        for (i in 0 until 8) { val next = call("shuffleNextLocked", arrayOf(Int::class.javaPrimitiveType!!), 4) as Int; result.add(next); set("currentTrackIndex", next) }
        assertEquals(listOf(0, 1, 3, 2, 1, 2, 3, 0), result); assertEquals(4, HashSet(result.subList(0, 4)).size); assertNotEquals(result[3], result[4])
    }
    @Test fun queuedRangeEndCannotStopReplacementSeek() {
        ready(toc(750)); audio(); set("state",CdPlayer.STATE_PLAYING); set("playRequest",true)
        call("handleRangeEnd")
        p.seekTo(1)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals("Stale finalization stopped new seek",CdPlayer.STATE_PLAYING,p.state)
        assertEquals(175,get("baseLba"))
        assertEquals(true,get("playRequest"))
    }

    private inner class IndependentSink : AudioSink {
        val calls: MutableList<String> = Collections.synchronizedList(ArrayList())
        var blocked: Gate? = null
        var failWrite = false
        var throwWrite: RuntimeException? = null
        private fun record(name: String) {
            assertFalse("Sink I/O held ctrl",Thread.holdsLock(get("ctrl")!!))
            calls.add(name)
        }
        override fun play() = record("play")
        override fun pause() = record("pause")
        override fun flush() = record("flush")
        override fun stop() = record("stop")
        override fun release() = record("release")
        override fun write(data: ByteArray, offset: Int, length: Int): Int {
            record("write-enter"); blocked?.also { blocked=null; it.block() }
            record("write-exit"); throwWrite?.let { throw it }; return if (failWrite) -6 else minOf(1000,length)
        }
        override val playbackHeadPosition: Int get() { record("head"); return Int.MAX_VALUE }
    }

    @Test fun independentSinkThrownWriteHasOwnedFailureAndPoisonsBorrow() {
        ready(toc(2)); val sink=IndependentSink(); val failure=IllegalStateException("sink-throw")
        sink.throwWrite=failure; p.setAudioSinkFactory { sink }; audio()
        set("state",CdPlayer.STATE_PLAYING); set("playRequest",true); set("endOfDiscData",true)
        ring().write(ByteArray(2352),0,2352)
        val audio=run("audioRunnable","sink-thrown-write"); set("audioThread",audio); audio.join(5000)
        assertEquals("Thrown sink failure escaped without state",CdPlayer.STATE_ERROR,p.state)
        assertWorkersSucceeded(); assertSame(failure,get("audioOwnershipFailure"))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1,events.values.count { it.startsWith("error:") })
        set("readThread",null)
        worker("sink-thrown-loan") { assertFalse(p.awaitPlaybackStopped()) }.join(5000)
    }

    @Test fun independentSinkPauseSerializesBehindBlockedWrite() {
        ready(toc(750)); val sink=IndependentSink(); p.setAudioSinkFactory { sink }; audio()
        set("state",CdPlayer.STATE_PLAYING); set("playRequest",true); set("prebuffered",true)
        ring().write(ByteArray(2352),0,2352)
        val blocked=gate(); sink.blocked=blocked
        val audio=run("audioRunnable","serialized-sink-write"); set("audioThread",audio); blocked.await()
        val pause=worker("serialized-sink-pause") { p.pause() }
        try {
            until { get("playRequest") == false }
            assertFalse("Pause overtook active PCM write",sink.calls.contains("pause"))
            blocked.proceed.countDown(); pause.join(5000)
            assertTrue(sink.calls.indexOf("write-exit") < sink.calls.indexOf("pause"))
        } finally { blocked.proceed.countDown(); pause.join(5000) }
    }

    @Test @Config(shadows=[ConnectBoundary::class])
    fun audioJoinTimeoutKeepsServiceAccessibleAndDeniesReplacement() {
        ready(toc(750)); val sink=IndependentSink(); p.setAudioSinkFactory { sink }; audio()
        set("state",CdPlayer.STATE_READY); set("playRequest",true); set("prebuffered",true)
        ring().write(ByteArray(2352),0,2352)
        val blocked=gate(); sink.blocked=blocked
        val audio=run("audioRunnable","audio-join-timeout"); set("audioThread",audio); set("readThread",null); blocked.await()
        val service=Robolectric.buildService(org.open2352.player.ui.PlayerService::class.java).create().get()
        org.open2352.player.ui.PlayerService::class.java.getDeclaredField("player").apply { isAccessible=true }.set(service,p)
        authorizeRipLoan(service)
        val result=AtomicReference<Boolean>(); ConnectBoundary.opened=0
        val loan=worker("timeout-audio-loan") { result.set(service.borrowDriveForRip(d)) }
        try {
            loan.join(2000); assertFalse(loan.isAlive); assertEquals(false,result.get())
            synchronized(service) { assertSame(p,service.getPlayer()) }
            service.connectDevice(null)
            assertEquals(0,ConnectBoundary.opened); assertEquals(0,d.closes)
            assertEquals(1L,retirementLatch(p).count)
            blocked.proceed.countDown(); audio.join(5000)
            assertTrue(retirementLatch(p).await(5,TimeUnit.SECONDS))
            until { service.getPlayer()?.state == CdPlayer.STATE_ERROR }
            assertEquals(0,ConnectBoundary.opened)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertFalse(p.retirementOutcome!!.allowsReconnect)
        } finally { blocked.proceed.countDown(); loan.join(5000); service.onDestroy() }
    }

    @Test fun independentSinkBlockedFinalWriteCannotFinishReplacementTrack() {
        ready(toc(2,2)); val sink=IndependentSink(); p.setAudioSinkFactory { sink }; audio()
        set("state",CdPlayer.STATE_PLAYING); set("playRequest",true); set("endOfDiscData",true)
        ring().write(ByteArray(2352),0,2352)
        val blocked=gate(); sink.blocked=blocked
        val audio=run("audioRunnable","replacement-track-final-write"); set("audioThread",audio); blocked.await()
        try {
            p.playTrack(1)
            synchronized(get("ctrl")!!) { set("endOfDiscData",true) }
            blocked.proceed.countDown(); until { sink.calls.contains("flush") }
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals(CdPlayer.STATE_PLAYING,p.state); assertEquals(1,p.currentTrackIndex)
            assertEquals(102,get("baseLba")); assertEquals(0L,get("playedBytes"))
            assertFalse(sink.calls.contains("head"))
        } finally { blocked.proceed.countDown() }
    }

    @Test fun independentSinkBlockedFinalWriteCannotFinishNewSeekOrRange() {
        ready(toc(2)); val sink=IndependentSink(); p.setAudioSinkFactory { sink }; audio()
        set("state",CdPlayer.STATE_PLAYING); set("playRequest",true); set("endOfDiscData",true)
        ring().write(ByteArray(4704),0,4704)
        val blocked=gate(); sink.blocked=blocked
        val audio=run("audioRunnable","independent-final-write"); set("audioThread",audio); blocked.await()
        try {
            p.seekTo(0)
            synchronized(get("ctrl")!!) { set("endOfDiscData",true) }
            blocked.proceed.countDown()
            until { sink.calls.contains("flush") }
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals(CdPlayer.STATE_PLAYING,p.state)
            assertEquals(0L,get("playedBytes"))
            assertFalse(sink.calls.contains("head"))
            assertTrue(sink.calls.indexOf("write-exit") < sink.calls.indexOf("flush"))
        } finally { blocked.proceed.countDown() }
    }

    @Test fun independentSinkPartialWritesDrainAndFailureAreObserved() {
        ready(toc(2)); val sink=IndependentSink(); p.setAudioSinkFactory { sink }; audio()
        set("state",CdPlayer.STATE_PLAYING); set("playRequest",true); set("endOfDiscData",true)
        ring().write(ByteArray(4704),0,4704)
        val audio=run("audioRunnable","independent-partials"); set("audioThread",audio)
        until { sink.calls.contains("head") }; until { audio.state == Thread.State.WAITING }
        assertEquals(5,sink.calls.count { it == "write-exit" })
        Shadows.shadowOf(Looper.getMainLooper()).idle(); assertEquals(CdPlayer.STATE_READY,p.state)
        sink.failWrite=true
        synchronized(get("ctrl")!!) {
            set("state",CdPlayer.STATE_PLAYING); set("playRequest",true); set("endOfDiscData",true)
            ring().write(ByteArray(2352),0,2352); (get("ctrl") as java.lang.Object).notifyAll()
        }
        until { p.state == CdPlayer.STATE_ERROR }; audio.join(5000)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue(events.values.any { it.startsWith("error:") && it.contains("-6") })
    }

    @Test fun independentlyInjectableAudioSinkContractExists() {
        val sink = try { Class.forName("org.open2352.player.engine.AudioSink") } catch (_: ClassNotFoundException) { null }
        assertNotNull("Playback still hardwires AudioTrack rather than an independent sink",sink)
        assertTrue(sink!!.isInterface)
        assertNotNull(CdPlayer::class.java.methods.firstOrNull { it.name == "setAudioSinkFactory" })
    }

    @Test fun rangeEndTransitionsAllModesAndSequencePostsStop() {
        for (mode in 0 until 4) {
            ready(toc(75, 75)); set("state", CdPlayer.STATE_PLAYING); set("playRequest", true); set("currentTrackIndex", 1); set("playMode", mode); set("baseLba", 175); (get("random") as Random).setSeed(1234); call("handleRangeEnd")
            assertEquals(CdPlayer.STATE_PLAYING, p.state); Shadows.shadowOf(Looper.getMainLooper()).idle(); assertEquals(if (mode == 0) CdPlayer.STATE_READY else CdPlayer.STATE_PLAYING, p.state)
            assertEquals(if (mode == 1) 100 else if (mode == 2 || mode == 0) 175 else 100, get("baseLba")); if (mode == 0) assertEquals(false, get("playRequest"))
        }
    }
    @Test fun partialAudioWritesRetainOffsetsAndDrainBeforeRangeEnd() {
        ready(toc(2)); audio(); set("state", CdPlayer.STATE_PLAYING); set("playRequest", true); set("endOfDiscData", true); val data = ByteArray(4704) { it.toByte() }; ring().write(data, 0, data.size); AudioBoundary.writeLimit = 1000
        val drain = gate(); AudioBoundary.headGate = drain; val t = run("audioRunnable", "cd-audio"); drain.await(); assertEquals(4704L, get("playedBytes"))
        assertEquals(listOf("write:0:4704:1000", "write:1000:3704:1000", "write:2000:2704:1000", "write:3000:1704:1000", "write:4000:704:704"), AudioBoundary.calls.filter { it.startsWith("write") })
        val actual = ByteArray(4704); var o = 0; for (b in AudioBoundary.bytes) { System.arraycopy(b, 0, actual, o, b.size); o += b.size }
        assertArrayEquals(data, actual); assertEquals(CdPlayer.STATE_PLAYING, p.state); set("released", true); drain.proceed.countDown(); t.join(5000); assertFalse(t.isAlive); assertNull(get("audioThread"))
    }
    @Test fun successfulDrainPostsRangeEndOnlyAfterPlaybackHeadCompletes() {
        ready(toc(2)); audio(); set("state", CdPlayer.STATE_PLAYING); set("playRequest", true); set("endOfDiscData", true); val data = ByteArray(4704); ring().write(data, 0, data.size)
        val drain = gate(); AudioBoundary.headGate = drain; val t = run("audioRunnable", "cd-audio"); drain.await(); assertEquals(4704L, get("playedBytes")); assertEquals(CdPlayer.STATE_PLAYING, p.state)
        Shadows.shadowOf(Looper.getMainLooper()).idle(); assertEquals(CdPlayer.STATE_PLAYING, p.state); drain.proceed.countDown(); until { t.state == Thread.State.WAITING }; assertWorkersSucceeded(); assertEquals(CdPlayer.STATE_PLAYING, p.state)
        Shadows.shadowOf(Looper.getMainLooper()).idle(); assertEquals(CdPlayer.STATE_READY, p.state); assertEquals(false, get("playRequest")); assertEquals(100, get("baseLba"))
    }
    @Test fun prebufferAudioStartDoesNotHoldControlStateLockDuringSinkIo() {
        ready(toc(2)); audio(); AudioBoundary.controlMonitor = get("ctrl")
        set("state", CdPlayer.STATE_PLAYING); set("playRequest", true); set("endOfDiscData", true)
        ring().write(ByteArray(4704),0,4704)
        val blocked = gate(); AudioBoundary.writeGate = blocked
        val audio = run("audioRunnable","prebuffer-lock-check"); set("audioThread",audio)
        try {
            until { blocked.entered.count == 0L || !audio.isAlive }
            assertWorkersSucceeded()
        } finally { blocked.proceed.countDown(); AudioBoundary.controlMonitor = null }
    }

    @Test fun drainDeadlineCannotReportRangeEndOrAuthorizeBackendReuse() {
        ready(toc(2)); audio(); set("state", CdPlayer.STATE_PLAYING); set("playRequest", true)
        set("endOfDiscData", true); ring().write(ByteArray(4704), 0, 4704)
        AudioBoundary.head = 0
        AudioBoundary.headAction = { org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(6)) }
        val thread = run("audioRunnable", "deadline-drain"); set("audioThread", thread)
        try {
            until { p.state == CdPlayer.STATE_ERROR || !thread.isAlive }
            assertEquals(CdPlayer.STATE_ERROR, p.state)
            set("readThread", null)
            worker("unsafe-drain-loan") { assertFalse("Unconfirmed drain granted Drive", p.awaitPlaybackStopped()) }.join(5000)
            p.release()
            (get("releaseThread") as? Thread)?.join(5000)
            assertTrue(p.retirementOutcome!!.failures.isNotEmpty())
        } finally { AudioBoundary.headAction = null }
    }

    @Test fun unsignedPlaybackHeadWidensBeforeMultiplying() {
        set("playRequest", true); set("playedBytes", 0xffffffffL * 4L); AudioBoundary.head = -1; audio(); val t = worker("drain-check") { call("waitDrain", arrayOf(AudioSink::class.java, Class.forName("org.open2352.player.engine.CdPlayer\$RangeSnapshot")), get("audioTrack"), call("rangeSnapshotLocked",emptyArray())) }
        t.join(1000); assertFalse("unsigned head must drain immediately", t.isAlive); assertEquals(1, AudioBoundary.calls.count { it == "head" })
    }
    @Test fun progressUsesNaturalTrackBoundsAndMainQueueOrder() {
        ready(toc(150, 225)); set("state", CdPlayer.STATE_PLAYING); set("playedBytes", 225L * 2352); call("maybeReportProgress"); assertTrue(events.values.isEmpty()); Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("track:1", "progress:1:1:3"), events.values); assertEquals(1, p.positionSeconds)
    }
    @Implements(org.open2352.player.usb.BotTransport::class)
    class ConnectBoundary {
        private var id = 0
        @Implementation protected fun __constructor__(manager: android.hardware.usb.UsbManager?, device: android.hardware.usb.UsbDevice?) { id = ++opened }
        @Implementation protected fun execute(cdb: ByteArray?, dataOut: ByteArray?, dataInLen: Int, timeoutMs: Int): ByteArray? {
            val opcode = cdb!![0].toInt() and 255
            commands.add(opcode)
            if (opcode == failureOpcode) {
                val failure = commandFailure; commandFailure = null
                failure?.let { throw it }
            }
            return when (opcode) {
                0x12 -> ByteArray(36)
                0x43 -> {
                    val gate = connectGate
                    if (gate != null) { connectGate = null; gate.block() }
                    tocFailure?.let { throw it }
                    byteArrayOf(0, 18, 1, 1, 0, 0, 1, 0, 0, 0, 0, 100, 0, 0, -86, 0, 0, 0, 0, -81)
                }
                else -> ByteArray(dataInLen)
            }
        }
        @Implementation protected fun close() { val failure = closeFailure; closed.add(id); if (failure != null) { closeThrows++; throw failure } }
        companion object {
            @Volatile var commandFailure: ScsiException? = null
            @Volatile var failureOpcode = -1
            val commands: MutableList<Int> = Collections.synchronizedList(ArrayList())
            @Volatile var opened = 0
            @Volatile var closeFailure: RuntimeException? = null
            @Volatile var closeThrows = 0
            @Volatile var connectGate: Gate? = null
            @Volatile var tocFailure: ScsiException? = null
            val closed: MutableList<Int> = Collections.synchronizedList(ArrayList())
        }
    }

    @Test @Config(shadows = [ConnectBoundary::class])
    fun stage1InitialTocResetVerifiesReadinessBeforeFreshTocInstallation() {
        ConnectBoundary.commands.clear(); ConnectBoundary.failureOpcode = 0x43
        ConnectBoundary.commandFailure = sessionUa(0x29)
        try {
            p.connect(null, null)
            until { p.state == CdPlayer.STATE_READY || p.state == CdPlayer.STATE_ERROR }
            assertEquals(CdPlayer.STATE_READY, p.state)
            assertNotNull(p.toc)
            assertEquals(listOf(0x12, 0x1b, 0, 0xbb, 0, 0x43, 0, 0x43, 0x5a, 0x1a, 0xac), ConnectBoundary.commands)
        } finally { ConnectBoundary.commandFailure = null; ConnectBoundary.failureOpcode = -1 }
    }

    @Test @Config(shadows = [ConnectBoundary::class])
    fun stage1InitialMalformedUaStopsBeforeReadinessOrToc() {
        ConnectBoundary.commands.clear(); ConnectBoundary.failureOpcode = 0x12
        ConnectBoundary.commandFailure = sessionUa(null)
        try {
            p.connect(null, null)
            until { p.state == CdPlayer.STATE_ERROR || p.state == CdPlayer.STATE_READY }
            assertEquals(CdPlayer.STATE_ERROR, p.state)
            assertNull(p.toc)
            assertEquals(listOf(0x12), ConnectBoundary.commands)
        } finally { ConnectBoundary.commandFailure = null; ConnectBoundary.failureOpcode = -1 }
    }

    @Test @Config(shadows = [ConnectBoundary::class])
    fun reconnectCannotPublishBlockedObsoleteConnectOrCloseReplacement() {
        ConnectBoundary.opened = 0; ConnectBoundary.closed.clear()
        val blocked = gate(); ConnectBoundary.connectGate = blocked
        p.connect(null, null); blocked.await()
        p.connect(null, null)
        blocked.proceed.countDown()
        until { p.state == CdPlayer.STATE_READY && ConnectBoundary.opened == 2 }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals("Only replacement TOC is observable", 1, events.values.count { it == "toc:1" })
        assertEquals(listOf(1), ConnectBoundary.closed)
        p.release(); until { ConnectBoundary.closed.size == 2 }
        assertEquals(listOf(1, 2), ConnectBoundary.closed)
    }

    @Test @Config(shadows = [ConnectBoundary::class])
    fun serviceReconnectCannotOpenReplacementBeforeOldBackendCloses() {
        ConnectBoundary.opened = 0; ConnectBoundary.closed.clear()
        ready(toc(75)); set("playRequest", true)
        val blocked = gate(); d.readGate = blocked
        val reader = run("readerRunnable", "cd-reader"); set("readThread", reader); blocked.await()
        val service = Robolectric.buildService(org.open2352.player.ui.PlayerService::class.java).create().get()
        org.open2352.player.ui.PlayerService::class.java.getDeclaredField("player").apply { isAccessible = true }.set(service, p)
        try {
            service.connectDevice(null)
            assertTrue("Release must invalidate old player", get("released") as Boolean)
            assertNotNull("Blocked reader requires asynchronous release", get("releaseThread"))
            assertTrue(reader.isAlive)
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(200)
            while (ConnectBoundary.opened == 0 && System.nanoTime() < deadline) Thread.yield()
            assertEquals("Same USB device cannot reopen before old reader terminates", 0, ConnectBoundary.opened)
            assertEquals(0, d.closes)
            blocked.proceed.countDown(); reader.join(5000)
            until { ConnectBoundary.opened == 1 && service.getPlayer()?.state == CdPlayer.STATE_READY }
            assertEquals(1, d.closes)
        } finally { blocked.proceed.countDown(); service.onDestroy() }
    }

    @Test fun loanMediaInvalidationClearsTocWithoutClosingBackendOrReplacement() {
        ready(toc(75))
        val service = Robolectric.buildService(org.open2352.player.ui.PlayerService::class.java).create().get()
        val field = org.open2352.player.ui.PlayerService::class.java.getDeclaredField("player").apply { isAccessible = true }
        field.set(service, p)
        authorizeRipLoan(service)
        val borrower = worker("borrow-test") { assertTrue(service.borrowDriveForRip(d)) }
        borrower.join(5000); assertWorkersSucceeded()
        val generation = get("connectionGeneration") as Long
        service.invalidateRipMedia(d)
        assertNull(p.toc)
        assertTrue((get("connectionGeneration") as Long) > generation)
        assertEquals(0, d.closes)
        val replacement = CdPlayer(Events())
        field.set(service, replacement)
        service.releaseRipDrive(d)
        service.invalidateRipMedia(d)
        assertSame(replacement, service.getPlayer())
        assertEquals(0, d.closes)
        service.onDestroy()
    }

    private fun sessionUa(asc: Int?): ScsiException {
        val bytes = ByteArray(if (asc == null) 8 else 14).apply {
            this[0] = 0x70; this[2] = 6; this[7] = if (asc == null) 0 else 6
            if (asc != null) this[12] = asc.toByte()
        }
        return ScsiException("session-ua-${asc ?: "unknown"}", 2, bytes)
    }

    @Test fun stage1PlaybackResetUaInvalidatesSnapshotWithoutClosingBackend() {
        ready(toc(75)); set("playRequest", true)
        val generation = get("connectionGeneration") as Long
        d.readFailure = sessionUa(0x29)
        val reader = run("readerRunnable", "ua-reader"); reader.join(5000)
        assertFalse(reader.isAlive)
        assertNull("Reset UA must discard established playback evidence", p.toc)
        assertTrue((get("connectionGeneration") as Long) > generation)
        assertEquals(0, d.closes)
    }

    @Test fun stage1WatcherUnknownUaInvalidatesSnapshotWithoutPollingAgain() {
        ready(toc(75))
        val generation = get("connectionGeneration") as Long
        d.readyFailure = sessionUa(null)
        call("startDiscWatcher")
        until { synchronized(workers) { workers.any { it.name == "cd-discwatch" } } }
        val watcher = synchronized(workers) { workers.first { it.name == "cd-discwatch" } }
        until { p.toc == null || watcher.state == Thread.State.TIMED_WAITING }
        assertNull("Unknown watcher UA must discard old snapshot, not silently poll", p.toc)
        watcher.join(5000); assertFalse(watcher.isAlive)
        assertTrue((get("connectionGeneration") as Long) > generation)
        assertEquals(0, d.closes)
    }

    @Test fun mediaChangeInvalidatesPlaybackTocAndGeneration() {
        ready(toc(75)); set("playRequest", true)
        // Keep the newly resumed insertion watcher at readiness while asserting
        // that the old snapshot is invalidated, then allow the replacement TOC.
        d.disc = toc(150)
        val insertion = gate(); d.readyGate = insertion
        val oldGeneration = get("connectionGeneration") as Long
        val sense = ByteArray(14).apply { this[0] = 0x70; this[7] = 6; this[2] = 6; this[12] = 0x28 }
        d.readFailure = ScsiException("changed", 2, sense)
        val reader = run("readerRunnable", "cd-reader"); reader.join(5000)
        assertFalse(reader.isAlive)
        assertNull("Changed media must not leave borrowable old TOC", p.toc)
        assertTrue((get("connectionGeneration") as Long) > oldGeneration)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue(events.values.contains("toc:null"))
        insertion.await()
        val watcher = get("discWatchThread") as Thread
        insertion.proceed.countDown(); watcher.join(5000)
        assertFalse(watcher.isAlive)
    }

    @Test @Config(shadows = [ConnectBoundary::class])
    fun repeatedReplacementRetainsTransitiveReaderRetirement() = assertRetirementChain(false)

    @Test @Config(shadows = [ConnectBoundary::class])
    fun detachAttachRetainsBlockedReaderRetirement() = assertRetirementChain(true)

    @Test @Config(shadows = [ConnectBoundary::class])
    fun backgroundReconnectMainReconnectWaitsForSynchronousRetirement() = assertConcurrentRetirement(false)

    @Test @Config(shadows = [ConnectBoundary::class])
    fun backgroundDetachMainAttachWaitsForSynchronousRetirement() = assertConcurrentRetirement(true)

    private fun assertConcurrentRetirement(detach: Boolean) {
        ConnectBoundary.opened = 0; ConnectBoundary.closed.clear()
        ready(toc(75)); set("playRequest", true)
        val blocked = gate(); d.readGate = blocked
        val reader = run("readerRunnable", "cd-reader"); set("readThread", reader); blocked.await()
        val service = Robolectric.buildService(org.open2352.player.ui.PlayerService::class.java).create().get()
        org.open2352.player.ui.PlayerService::class.java.getDeclaredField("player").apply { isAccessible = true }.set(service, p)
        val retirement = worker("background-retirement") {
            if (detach) service.deviceDetached() else service.connectDevice(null)
        }
        try {
            until { get("released") == true && retirement.state in listOf(Thread.State.WAITING, Thread.State.TIMED_WAITING) }
            assertNull(service.getPlayer())
            service.connectDevice(null)
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(200)
            while (System.nanoTime() < deadline) Thread.yield()
            assertEquals("Concurrent reconnect cannot mistake synchronous release for completed retirement", 0, ConnectBoundary.opened)
            assertEquals(0, d.closes)
            blocked.proceed.countDown(); reader.join(5000); retirement.join(5000)
            until { ConnectBoundary.opened == 1 && service.getPlayer()?.state == CdPlayer.STATE_READY }
            assertEquals(1, d.closes)
        } finally { blocked.proceed.countDown(); retirement.join(5000); service.onDestroy() }
    }

    private fun assertRetirementChain(detach: Boolean) {
        ConnectBoundary.opened = 0; ConnectBoundary.closed.clear()
        ready(toc(75)); set("playRequest", true)
        val blocked = gate(); d.readGate = blocked
        val reader = run("readerRunnable", "cd-reader"); set("readThread", reader); blocked.await()
        val service = Robolectric.buildService(org.open2352.player.ui.PlayerService::class.java).create().get()
        org.open2352.player.ui.PlayerService::class.java.getDeclaredField("player").apply { isAccessible = true }.set(service, p)
        try {
            if (detach) service.deviceDetached() else service.connectDevice(null)
            service.connectDevice(null)
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(200)
            while (System.nanoTime() < deadline) Thread.yield()
            assertEquals("Replacement must inherit every earlier backend retirement", 0, ConnectBoundary.opened)
            assertEquals(0, d.closes)
            blocked.proceed.countDown(); reader.join(5000)
            until { ConnectBoundary.opened == 1 && service.getPlayer()?.state == CdPlayer.STATE_READY }
            assertEquals(1, d.closes)
        } finally { blocked.proceed.countDown(); service.onDestroy() }
    }

    @Test @Config(shadows = [ConnectBoundary::class])
    fun releaseWhileConnectBlockedWaitsBeforeClosingAndNeverPublishes() {
        ConnectBoundary.opened = 0; ConnectBoundary.closed.clear()
        val blocked = gate(); ConnectBoundary.connectGate = blocked
        p.connect(null, null); blocked.await()
        // cd-connect closes the unpublished transport before cd-release publishes IDLE.
        // Hold final cleanup so observing the close cannot accidentally imply retirement.
        val publication = get("audioPublication") as java.util.concurrent.locks.ReentrantLock
        publication.lock()
        try {
            p.release()
            assertTrue(ConnectBoundary.closed.isEmpty())
            blocked.proceed.countDown()
            until { ConnectBoundary.closed.size == 1 }
            assertEquals(1L, retirementLatch(p).count)
        } finally { publication.unlock() }
        assertTrue("Release must finish", retirementLatch(p).await(5, TimeUnit.SECONDS))
        assertEquals(listOf(1), ConnectBoundary.closed)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertFalse(events.values.contains("toc:1")); assertFalse(events.values.contains("state:3"))
        assertEquals(CdPlayer.STATE_IDLE, p.state)
    }

    @Test fun ejectWaitsForBlockedReaderAndReleaseWaitsForEject() {
        ready(toc(75)); set("state", CdPlayer.STATE_PLAYING); set("playRequest", true)
        val read = gate(); val tray = gate(); d.readGate = read; d.ejectGate = tray
        val reader = run("readerRunnable", "cd-reader"); set("readThread", reader); read.await()
        p.eject()
        assertEquals("Tray command cannot overlap USB reader", 1L, tray.entered.count)
        read.proceed.countDown(); tray.await()
        p.release()
        assertEquals("Active eject must retain backend", 0, d.closes)
        tray.proceed.countDown(); reader.join(5000); until { d.closes == 1 }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(CdPlayer.STATE_IDLE, p.state)
    }

    @Test fun synchronousMainThreadHandoffRefusesBlockedReaderWithoutJoining() {
        ready(toc(75)); set("playRequest", true)
        val blocked = gate(); d.readGate = blocked
        val reader = run("readerRunnable", "cd-reader"); set("readThread", reader); blocked.await()
        try {
            assertFalse("Main thread must use asynchronous handoff", p.awaitPlaybackStopped())
            assertTrue(reader.isAlive)
        } finally { blocked.proceed.countDown() }
    }

    @Test fun interruptedDisconnectStillRetainsBlockedBackend() {
        ready(toc(75)); set("playRequest", true)
        val blocked = gate(); d.readGate = blocked
        val reader = run("readerRunnable", "cd-reader"); set("readThread", reader); blocked.await()
        val closer = worker("interrupted-disconnect") { Thread.currentThread().interrupt(); call("disconnect") }
        until { closer.state == Thread.State.WAITING || closer.state == Thread.State.TIMED_WAITING || !closer.isAlive }
        assertEquals("Interrupted drain cannot authorize closing USB", 0, d.closes)
        blocked.proceed.countDown(); closer.join(5000); reader.join(5000)
        assertTrue(retirementLatch(p).await(5,TimeUnit.SECONDS))
        assertFalse(closer.isAlive); assertFalse(reader.isAlive); assertEquals(1, d.closes)
    }

    @Test fun disconnectWaitsForBlockedReaderBeforeClosingBackend() {
        ready(toc(75)); set("playRequest", true)
        val blocked = gate(); d.readGate = blocked
        val reader = run("readerRunnable", "cd-reader"); set("readThread", reader); blocked.await()
        val closer = worker("disconnect") { call("disconnect") }
        until { closer.state == Thread.State.WAITING || closer.state == Thread.State.TIMED_WAITING || !closer.isAlive }
        assertEquals("Disconnect must not close an active read", 0, d.closes)
        blocked.proceed.countDown(); closer.join(5000); reader.join(5000)
        assertFalse(closer.isAlive); assertFalse(reader.isAlive); assertEquals(1, d.closes)
    }

    @Test fun queuedPlaybackCallbacksCannotSurviveMediaInvalidation() {
        ready(toc(75)); set("state", CdPlayer.STATE_PLAYING)
        call("postTrackChanged", arrayOf(Int::class.javaPrimitiveType!!), 0)
        call("postError", arrayOf(String::class.java), "obsolete media")
        call("maybeReportProgress")
        call("disconnect")
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertFalse(events.values.any { it.startsWith("track:") || it.startsWith("progress:") || it.startsWith("error:") })
    }

    @Test fun watcherBlockedInTocCannotPublishReplacementDrive() {
        d.disc = toc(75); set("drive", d)
        val blocked = gate(); d.tocGate = blocked; call("startDiscWatcher"); blocked.await()
        val watcher = get("discWatchThread") as Thread
        val replacement = FakeDrive().apply { disc = toc(150) }
        set("drive", replacement)
        blocked.proceed.countDown(); watcher.join(5000)
        assertFalse(watcher.isAlive); assertNull("Watcher must validate backend identity", p.toc)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertFalse(events.values.contains("toc:1"))
    }

    @Test fun queuedWatcherPublicationCannotSurviveRelease() {
        d.disc = toc(75); set("drive", d); set("state", CdPlayer.STATE_NO_DISC)
        val blocked = gate(); d.readyGate = blocked; call("startDiscWatcher"); blocked.await()
        val watcher = get("discWatchThread") as Thread
        blocked.proceed.countDown(); watcher.join(5000)
        assertFalse(watcher.isAlive)
        p.release()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertFalse("Released media cannot be published from queued work", events.values.contains("toc:1"))
        assertFalse(events.values.contains("state:3"))
    }

    @Test fun noDiscWatcherPublishesTocBeforeReadyOnMain() {
        d.disc = toc(75); set("drive", d); set("state", CdPlayer.STATE_NO_DISC); val g = gate(); d.readyGate = g; call("startDiscWatcher"); g.await(); val watch = get("discWatchThread") as Thread
        assertEquals("cd-discwatch", watch.name); assertSame(watch, d.worker); g.proceed.countDown(); watch.join(5000); assertFalse(watch.isAlive); assertNull(get("discWatchThread")); assertTrue(events.values.isEmpty())
        Shadows.shadowOf(Looper.getMainLooper()).idle(); assertEquals(listOf("toc:1", "state:3"), events.values); assertSame(d.disc, p.toc)
    }
    @Test fun obsoleteDiscWatcherCannotPublishAfterBlockingUsb() {
        d.disc = toc(75); set("drive", d); val g = gate(); d.readyGate = g; call("startDiscWatcher"); g.await(); val watch = get("discWatchThread") as Thread; call("stopDiscWatcher"); g.proceed.countDown()
        watch.join(5000); assertFalse(watch.isAlive); assertNull(p.toc); Shadows.shadowOf(Looper.getMainLooper()).idle(); assertTrue(events.values.isEmpty())
    }
    @Test @Config(sdk = [21, 22, 28]) fun releaseDoesNotCloseDriveUntilBlockedReaderTerminates() {
        ready(toc(75)); set("playRequest", true)
        val blocked = gate(); d.readGate = blocked
        val reader = run("readerRunnable", "cd-reader"); set("readThread", reader); blocked.await()
        Thread.currentThread().interrupt()
        try {
            p.release()
            assertEquals("Interrupted release cannot close an active USB backend", 0, d.closes)
            assertTrue(reader.isAlive)
        } finally { Thread.interrupted(); blocked.proceed.countDown() }
        reader.join(5000)
        until { d.closes == 1 }
        assertFalse(reader.isAlive)
    }

    @Test fun releaseWaitsForBlockedWatcherBeforeClosingDrive() {
        d.disc = toc(75); set("drive", d)
        val blocked = gate(); d.readyGate = blocked; call("startDiscWatcher"); blocked.await()
        val watcher = get("discWatchThread") as Thread
        val releaseDone = CountDownLatch(1)
        val releaser = worker("release-watch") { p.release(); releaseDone.countDown() }
        until { releaser.state == Thread.State.WAITING || releaser.state == Thread.State.TIMED_WAITING || !releaser.isAlive }
        assertEquals("Watcher still uses Drive", 0, d.closes)
        blocked.proceed.countDown(); releaser.join(5000); watcher.join(5000)
        assertFalse(releaser.isAlive); assertFalse(watcher.isAlive)
        assertEquals(1, d.closes)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertFalse(events.values.any { it.startsWith("toc:") })
    }

    @Test fun handoffWaitsForBlockedAudioWorkerAsWellAsReader() {
        ready(toc(2)); audio(); set("readThread", null); set("audioThread", null)
        set("state", CdPlayer.STATE_PLAYING); set("playRequest", true); set("prebuffered", true)
        ring().write(ByteArray(4704), 0, 4704)
        val blocked = gate(); AudioBoundary.writeGate = blocked
        val speaker = run("audioRunnable", "cd-audio"); set("audioThread", speaker); blocked.await()
        p.stopPlayback()
        val completed = CountDownLatch(1)
        val handoff = worker("handoff-audio") { assertTrue(p.awaitPlaybackStopped()); completed.countDown() }
        until { handoff.state == Thread.State.WAITING || handoff.state == Thread.State.TIMED_WAITING || !handoff.isAlive }
        assertEquals("Audio worker must also quiesce before ownership transfer", 1L, completed.count)
        blocked.proceed.countDown(); handoff.join(5000); speaker.join(5000)
        assertFalse(handoff.isAlive); assertFalse(speaker.isAlive)
        assertEquals(0L, completed.count)
    }

    @Test @Config(sdk = [21, 22, 28]) fun playbackHandoffWaitsForBlockedReaderToFinish() {
        ready(toc(75))
        set("playRequest", true)
        val blocked = gate()
        d.readGate = blocked
        val reader = run("readerRunnable", "cd-reader")
        set("readThread", reader)
        blocked.await()
        p.stopPlayback()
        val complete = CountDownLatch(1)
        val result = java.util.concurrent.atomic.AtomicBoolean(false)
        val handoff = worker("playback-handoff") {
            result.set(p.awaitPlaybackStopped())
            complete.countDown()
        }
        until { handoff.state == Thread.State.WAITING || handoff.state == Thread.State.TIMED_WAITING || !handoff.isAlive }
        assertEquals("Blocked USB cannot complete handoff", 1L, complete.count)
        blocked.proceed.countDown()
        handoff.join(5000)
        assertFalse(handoff.isAlive)
        assertTrue(result.get())
        assertFalse("Reader must actually terminate", reader.isAlive)
        assertEquals(0, ring().available())
    }

    @Test fun releaseWaitsWorkersThenStopsReleasesAndClosesOnce() {
        ready(toc(75)); audio(); set("readThread", null); set("audioThread", null); val reader = run("readerRunnable", "cd-reader"); val speaker = run("audioRunnable", "cd-audio"); set("readThread", reader); set("audioThread", speaker)
        until { reader.state == Thread.State.WAITING && speaker.state == Thread.State.WAITING }; p.release(); until { d.closes == 1 }; assertFalse(reader.isAlive); assertFalse(speaker.isAlive); assertNull(get("readThread")); assertNull(get("audioThread"))
        assertEquals(listOf("new", "stop", "release"), AudioBoundary.calls); assertEquals(1, d.closes); p.release(); assertEquals(1, d.closes); assertEquals(CdPlayer.STATE_IDLE, p.state)
    }
    // These cases catch skipped cleanup, completion mistaken for success, and lost ancestry.
    // Only hardware boundaries throw; retirement and service callbacks remain real.
    /** Rip loans require an authorized connected USB device, as on real hardware. */
    private fun authorizeRipLoan(service: org.open2352.player.ui.PlayerService) {
        val device = org.robolectric.shadow.api.Shadow.newInstanceOf(android.hardware.usb.UsbDevice::class.java)
        org.robolectric.util.ReflectionHelpers.setField(device, "mName", "loan-drive")
        val usb = service.getSystemService(android.content.Context.USB_SERVICE) as android.hardware.usb.UsbManager
        Shadows.shadowOf(usb).addOrUpdateUsbDevice(device, true)
        org.open2352.player.ui.PlayerService::class.java.getDeclaredField("connectedDevice")
            .apply { isAccessible = true }.set(service, device)
    }

    private fun retirementLatch(player: CdPlayer): CountDownLatch =
        CdPlayer::class.java.getDeclaredField("retirementComplete").apply { isAccessible = true }.get(player) as CountDownLatch

    private fun retirementProperty(outcome: Any, name: String): Any? {
        val getter = outcome.javaClass.methods.firstOrNull {
            it.name == "get" + name.replaceFirstChar { ch -> ch.uppercaseChar() } && it.parameterCount == 0
        }
        assertNotNull("Retirement outcome must expose $name", getter)
        return getter!!.invoke(outcome)
    }

    private fun assertRetirementOutcome(player: CdPlayer, backendClosed: Boolean, vararg failures: Throwable) {
        val getter = CdPlayer::class.java.methods.firstOrNull { it.name == "getRetirementOutcome" && it.parameterCount == 0 }
        assertNotNull("Terminal retirement requires an explicit outcome, not just latch zero", getter)
        val outcome = getter!!.invoke(player)
        assertNotNull("Outcome must be published before completion", outcome)
        assertEquals(backendClosed, retirementProperty(outcome!!, "backendClosed"))
        val diagnostics = retirementProperty(outcome, "failures") as? List<*>
        assertNotNull("Cleanup failures must retain original Throwables", diagnostics)
        assertEquals(failures.size, diagnostics!!.size)
        for (failure in failures) assertTrue("Original cleanup cause lost: ${failure.message}", diagnostics.any { it === failure })
    }

    @Test @Config(shadows = [ConnectBoundary::class])
    fun retirementSynchronousAudioStopFailureStillReleasesAudioAndClosesBackend() = assertThrowingRetirement(false, "stop")

    @Test @Config(shadows = [ConnectBoundary::class])
    fun retirementSynchronousAudioReleaseFailureStillClosesBackend() = assertThrowingRetirement(false, "release")

    @Test @Config(shadows = [ConnectBoundary::class])
    fun retirementDeferredAudioStopFailureStillReleasesAudioAndClosesBackend() = assertThrowingRetirement(true, "stop")

    @Test @Config(shadows = [ConnectBoundary::class])
    fun retirementDeferredAudioReleaseFailureStillClosesBackend() = assertThrowingRetirement(true, "release")

    @Test @Config(shadows = [ConnectBoundary::class])
    fun retirementSynchronousDriveCloseFailureTerminatesAndRefusesReopen() = assertThrowingRetirement(false, "drive")

    @Test @Config(shadows = [ConnectBoundary::class])
    fun retirementDeferredDriveCloseFailureTerminatesAndRefusesReopen() = assertThrowingRetirement(true, "drive")

    private fun assertThrowingRetirement(deferred: Boolean, stage: String) {
        ConnectBoundary.opened = 0
        ConnectBoundary.closed.clear()
        val marker = IllegalArgumentException("retirement-$stage-marker")
        val closeCalls = java.util.concurrent.atomic.AtomicInteger()
        val backend = object : Drive(null) {
            override fun close() { closeCalls.incrementAndGet(); if (stage == "drive") throw marker }
        }
        ready(toc(75))
        audio()
        set("readThread", null)
        set("audioThread", null)
        set("drive", backend)
        if (stage == "stop") AudioBoundary.stopFailure = marker
        if (stage == "release") AudioBoundary.releaseFailure = marker
        val blocked = gate()
        val active = if (deferred) worker("retirement-active-worker") { blocked.block() } else null
        if (active != null) { set("readThread", active); blocked.await() }
        val dependentEvents = Events()
        val dependent = CdPlayer(dependentEvents)
        val escaped = AtomicReference<Throwable>()
        try {
            try { p.release() } catch (failure: Throwable) { escaped.set(failure) }
            if (deferred) {
                val release = get("releaseThread") as Thread
                release.setUncaughtExceptionHandler { _, failure -> escaped.set(failure) }
                assertEquals("Active worker must retain backend", 0, closeCalls.get())
                assertFalse(AudioBoundary.calls.contains("release"))
                dependent.connectAfterRelease(p, null, null)
                blocked.proceed.countDown()
                active!!.join(5000)
                release.join(5000)
                assertFalse("Cleanup thread must terminate", release.isAlive)
            }
            assertTrue("Owned cleanup must actually finish",retirementLatch(p).await(5,TimeUnit.SECONDS))
            assertEquals("Audio release must be attempted even after stop throws", 1, AudioBoundary.calls.count { it == "release" })
            assertEquals("Audio failure must not skip backend close", 1, closeCalls.get())
            assertTrue("Throwing cleanup must publish terminal retirement, not strand latch", retirementLatch(p).await(1, TimeUnit.SECONDS))
            assertNull("Cleanup failures must be delivered as outcomes, not escape release", escaped.get())
            assertRetirementOutcome(p, stage != "drive", marker)
            if (!deferred) dependent.connectAfterRelease(p, null, null)
            until { dependent.state == CdPlayer.STATE_ERROR }
            // STATE_ERROR is volatile and becomes visible before postError enqueues its callback.
            until { Shadows.shadowOf(Looper.getMainLooper()).idle(); dependentEvents.values.any { it.startsWith("error:") } }
            val errors = dependentEvents.values.filter { it.startsWith("error:") }
            assertEquals("Current dependent receives one retirement diagnostic", 1, errors.size)
            assertTrue("Diagnostic must identify original failure", errors.single().contains(marker.message!!))
            assertEquals("Any cleanup failure must refuse reopening", 0, ConnectBoundary.opened)
            p.release()
            assertEquals("Repeated release must not retry failed cleanup", 1, closeCalls.get())
        } finally {
            AudioBoundary.stopFailure = null
            AudioBoundary.releaseFailure = null
            blocked.proceed.countDown()
            active?.join(5000)
            // Test-only rescue: current broken production otherwise strands tracked handoffs.
            dependent.release()
            retirementLatch(p).countDown()
            val dependentCleanup = CdPlayer::class.java.getDeclaredField("releaseThread").apply { isAccessible = true }.get(dependent) as? Thread
            dependentCleanup?.join(5000)
            assertTrue("Dependent test cleanup must not leak a worker", dependentCleanup?.isAlive != true)
            (get("releaseThread") as? Thread)?.join(5000)
        }
    }

    @Test @Config(shadows = [ConnectBoundary::class])
    fun retirementFailedAncestorSurvivesReplacementAndReachesCurrentServiceListenerOnce() {
        ConnectBoundary.opened = 0
        ConnectBoundary.closed.clear()
        val marker = IllegalArgumentException("ancestor-close-marker")
        val closes = java.util.concurrent.atomic.AtomicInteger()
        val blocked = gate()
        val active = worker("retirement-ancestor-worker") { blocked.block() }
        blocked.await()
        set("readThread", active)
        set("drive", object : Drive(null) { override fun close() { closes.incrementAndGet(); throw marker } })
        val service = Robolectric.buildService(org.open2352.player.ui.PlayerService::class.java).create().get()
        val field = org.open2352.player.ui.PlayerService::class.java.getDeclaredField("player").apply { isAccessible = true }
        field.set(service, p)
        val currentEvents = Events()
        service.setUiListener(currentEvents)
        var middle: CdPlayer? = null
        var current: CdPlayer? = null
        val escaped = AtomicReference<Throwable>()
        try {
            service.connectDevice(null)
            middle = service.getPlayer()!!
            (get("releaseThread") as Thread).setUncaughtExceptionHandler { _, failure -> escaped.set(failure) }
            service.connectDevice(null)
            current = service.getPlayer()!!
            assertNotSame(middle, current)
            assertEquals(0, ConnectBoundary.opened)
            blocked.proceed.countDown()
            assertTrue("Ancestor cleanup must terminate despite close failure", retirementLatch(p).await(1, TimeUnit.SECONDS))
            assertTrue("Intermediate retirement must not hang on failed ancestor", retirementLatch(middle!!).await(1, TimeUnit.SECONDS))
            assertRetirementOutcome(p, false, marker)
            assertRetirementOutcome(middle!!, false, marker)
            until { current?.state == CdPlayer.STATE_ERROR }
            until { Shadows.shadowOf(Looper.getMainLooper()).idle(); currentEvents.values.any { it.startsWith("error:") } }
            val errors = currentEvents.values.filter { it.startsWith("error:") }
            assertEquals("Only current service generation may deliver the inherited error", 1, errors.size)
            assertTrue(errors.single().contains(marker.message!!))
            assertTrue(currentEvents.values.contains("state:${CdPlayer.STATE_ERROR}"))
            assertEquals("Intermediate player with no Drive must not erase unsafe ancestry", 0, ConnectBoundary.opened)
            assertEquals(1, closes.get())
            assertNull(escaped.get())
        } finally {
            blocked.proceed.countDown()
            active.join(5000)
            service.onDestroy()
            retirementLatch(p).countDown()
            for (dependent in listOfNotNull(middle, current)) {
                val cleanup = CdPlayer::class.java.getDeclaredField("releaseThread").apply { isAccessible = true }.get(dependent) as? Thread
                cleanup?.join(5000)
                assertTrue("Transitive test cleanup must not leak a worker", cleanup?.isAlive != true)
            }
            (get("releaseThread") as? Thread)?.join(5000)
        }
    }

    @Test @Config(shadows = [ConnectBoundary::class])
    fun retirementUnpublishedConnectCloseFailureCannotAuthorizeReopen() {
        ConnectBoundary.opened = 0; ConnectBoundary.closed.clear()
        ConnectBoundary.closeThrows = 0
        val marker = IllegalArgumentException("unpublished-close-marker")
        val blocked = gate(); ConnectBoundary.connectGate = blocked
        val dependent = CdPlayer(Events())
        try {
            p.connect(null, null); blocked.await()
            @Suppress("UNCHECKED_CAST")
            val connect = (get("connectWorkers") as List<Thread>).single()
            val escaped = AtomicReference<Throwable>()
            connect.setUncaughtExceptionHandler { _, failure -> escaped.set(failure) }
            ConnectBoundary.closeFailure = marker
            p.release()
            dependent.connectAfterRelease(p, null, null)
            blocked.proceed.countDown()
            assertTrue(retirementLatch(p).await(5, TimeUnit.SECONDS))
            assertSame("Failure injection remains active", marker, ConnectBoundary.closeFailure)
            assertEquals("Unpublished backend close attempted", listOf(1), ConnectBoundary.closed)
            assertEquals("Hardware boundary threw", 1, ConnectBoundary.closeThrows)
            assertNull("Worker must not escape", escaped.get())
            assertEquals("Connection failure retained", listOf(marker), get("connectionCleanupFailures"))
            assertRetirementOutcome(p, false, marker)
            assertNull("Connect cleanup failure must be retained, not escape the worker", escaped.get())
            until { dependent.state == CdPlayer.STATE_ERROR }
            assertEquals(1, ConnectBoundary.opened)
            assertEquals(listOf(1), ConnectBoundary.closed)
        } finally {
            blocked.proceed.countDown()
            ConnectBoundary.closeFailure = null
            dependent.release()
            (get("releaseThread") as? Thread)?.join(5000)
        }
    }

    @Test @Config(shadows = [ConnectBoundary::class])
    fun reviewCurrentConnectAndUnpublishedCloseFailureDeliverOneCombinedDiagnostic() {
        ConnectBoundary.opened = 0; ConnectBoundary.closed.clear(); ConnectBoundary.closeThrows = 0
        val connection = ScsiException("current-toc-failure-marker")
        val cleanup = IllegalArgumentException("current-unpublished-close-marker")
        ConnectBoundary.tocFailure = connection
        ConnectBoundary.closeFailure = cleanup
        val blocked = gate(); ConnectBoundary.connectGate = blocked
        fun awaitConnections() {
            @Suppress("UNCHECKED_CAST")
            val connections = synchronized(get("ctrl")!!) { (get("connectWorkers") as List<Thread>).toList() }
            for (t in connections) {
                t.join(5000)
                assertFalse("Connection worker must finish before draining terminal diagnostics", t.isAlive)
            }
            assertWorkersSucceeded()
        }
        try {
            p.connect(null, null); blocked.await()
            @Suppress("UNCHECKED_CAST")
            val connect = (get("connectWorkers") as List<Thread>).single()
            connect.setUncaughtExceptionHandler { _, failure -> recordWorkerFailure(failure) }
            blocked.proceed.countDown()
            awaitConnections()
            until { Shadows.shadowOf(Looper.getMainLooper()).idle(); events.values.any { it.startsWith("error:") } }
            val errors = events.values.filter { it.startsWith("error:") }
            assertEquals(CdPlayer.STATE_ERROR, p.state)
            assertNull("Failed TOC must never install backend", p.drive)
            assertEquals("Unpublished backend must close exactly once", listOf(1), ConnectBoundary.closed)
            assertEquals(1, ConnectBoundary.closeThrows)
            // Keep this generation current until every terminal callback has actually run.
            // Later attempts must fail closed even after hardware injection is removed.
            ConnectBoundary.tocFailure = null; ConnectBoundary.closeFailure = null
            repeat(2) { p.connect(null, null); awaitConnections() }
            assertEquals("Cleanup uncertainty must sticky-refuse every subsequent open", 1, ConnectBoundary.opened)
            assertEquals("Refused reconnect must not retry unpublished close", listOf(1), ConnectBoundary.closed)
            assertEquals("ONE current diagnostic must combine connection and cleanup faults: $errors", 1, errors.size)
            assertTrue("Diagnostic must retain original TOC cause", errors.single().contains(connection.message!!))
            assertTrue("Diagnostic must retain unpublished cleanup cause", errors.single().contains(cleanup.message!!))
        } finally {
            blocked.proceed.countDown()
            awaitConnections()
            ConnectBoundary.connectGate = null; ConnectBoundary.tocFailure = null; ConnectBoundary.closeFailure = null
        }
    }

    @Test @Config(shadows = [ConnectBoundary::class])
    fun reviewCurrentConnectFailureWithCleanCloseKeepsOrdinaryDiagnosticAndAllowsRetry() {
        ConnectBoundary.opened = 0; ConnectBoundary.closed.clear(); ConnectBoundary.closeFailure = null
        val marker = ScsiException("clean-toc-failure-marker")
        ConnectBoundary.tocFailure = marker
        val blocked = gate(); ConnectBoundary.connectGate = blocked
        try {
            p.connect(null, null); blocked.await()
            @Suppress("UNCHECKED_CAST")
            val connect = (get("connectWorkers") as List<Thread>).single()
            connect.setUncaughtExceptionHandler { _, failure -> recordWorkerFailure(failure) }
            blocked.proceed.countDown(); connect.join(5000)
            assertFalse(connect.isAlive); assertWorkersSucceeded()
            until { Shadows.shadowOf(Looper.getMainLooper()).idle(); events.values.any { it.startsWith("error:") } }
            val errors = events.values.filter { it.startsWith("error:") }
            assertEquals(1, errors.size)
            assertTrue(errors.single().contains(marker.message!!))
            assertFalse("Clean cleanup must not report unsafe ownership", errors.single().contains("Unsafe"))
            assertEquals(listOf(1), ConnectBoundary.closed)
            assertEquals(CdPlayer.STATE_ERROR, p.state)
            ConnectBoundary.tocFailure = null
            p.connect(null, null)
            until { p.state == CdPlayer.STATE_READY }
            assertEquals("Clean failure must allow ordinary retry", 2, ConnectBoundary.opened)
            assertNotNull(p.drive)
        } finally {
            blocked.proceed.countDown(); ConnectBoundary.connectGate = null
            ConnectBoundary.tocFailure = null; ConnectBoundary.closeFailure = null
        }
    }

    @Test fun retirementOutcomeFailuresCannotBeClearedToAuthorizeReopen() {
        val marker = IllegalArgumentException("immutable-close-marker")
        set("drive", object : Drive(null) { override fun close() { throw marker } })
        try { p.release() } catch (_: Throwable) { }
        assertTrue(retirementLatch(p).await(5,TimeUnit.SECONDS))
        val getter = CdPlayer::class.java.methods.firstOrNull { it.name == "getRetirementOutcome" && it.parameterCount == 0 }
        assertNotNull("Terminal retirement requires an immutable outcome", getter)
        val outcome = getter!!.invoke(p)
        assertNotNull(outcome)
        @Suppress("UNCHECKED_CAST")
        val failures = retirementProperty(outcome!!, "failures") as MutableList<Throwable>
        try { failures.clear(); fail("Caller must not erase retirement failures") } catch (_: UnsupportedOperationException) { }
        assertSame("Terminal outcome remains stable", outcome, getter.invoke(p))
        assertRetirementOutcome(p, false, marker)
    }

    @Test @Config(shadows = [ConnectBoundary::class])
    fun retirementSuccessfulClosureAllowsExactlyOneDependentOpen() {
        ConnectBoundary.opened = 0
        ConnectBoundary.closed.clear()
        ready(toc(75))
        p.release()
        p.release()
        assertTrue(retirementLatch(p).await(5,TimeUnit.SECONDS))
        assertEquals(1, d.closes)
        assertTrue(retirementLatch(p).await(1, TimeUnit.SECONDS))
        assertRetirementOutcome(p, true)
        val dependentEvents = Events()
        val dependent = CdPlayer(dependentEvents)
        try {
            dependent.connectAfterRelease(p, null, null)
            until { dependent.state == CdPlayer.STATE_READY }
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, ConnectBoundary.opened)
            assertFalse(dependentEvents.values.any { it.startsWith("error:") })
        } finally { dependent.release() }
    }

    class PublicationGateService : org.open2352.player.ui.PlayerService() {
        var usbLookupGate: Gate? = null
        override fun getSystemService(name: String): Any? {
            if (name == android.content.Context.USB_SERVICE) {
                val blocked = usbLookupGate
                usbLookupGate = null
                if (blocked != null) { Thread.interrupted(); blocked.block() }
            }
            return super.getSystemService(name)
        }
    }

    @Test @Config(shadows = [ConnectBoundary::class])
    fun reviewPublicationGapCannotErasePendingAncestor() {
        ConnectBoundary.opened = 0; ConnectBoundary.closed.clear()
        val activeGate = gate()
        val active = worker("review-ancestor-reader") { activeGate.block() }
        activeGate.await(); set("readThread", active)
        val marker = IllegalArgumentException("review-ancestor-close")
        set("drive", object : Drive(null) { override fun close() { throw marker } })
        val service = Robolectric.buildService(PublicationGateService::class.java).create().get()
        org.open2352.player.ui.PlayerService::class.java.getDeclaredField("player").apply { isAccessible = true }.set(service, p)
        val publication = gate(); service.usbLookupGate = publication
        val reconnect = worker("review-first-reconnect") { Thread.currentThread().interrupt(); service.connectDevice(null) }
        try {
            publication.await()
            assertNotNull("Replacement published at lookup boundary", service.getPlayer())
            service.connectDevice(null)
            val current = service.getPlayer()!!
            @Suppress("UNCHECKED_CAST")
            val currentWorkers = CdPlayer::class.java.getDeclaredField("connectWorkers").apply { isAccessible = true }.get(current) as List<Thread>
            for (t in currentWorkers.toList()) t.join(1000)
            assertEquals("Published replacement must retain pending ancestor before handoff starts", 0, ConnectBoundary.opened)
            activeGate.proceed.countDown(); active.join(5000)
            assertTrue(retirementLatch(p).await(5, TimeUnit.SECONDS))
            until { current.state == CdPlayer.STATE_ERROR }
            assertEquals("Failed ancestor must prevent all USB reopen", 0, ConnectBoundary.opened)
        } finally {
            publication.proceed.countDown(); activeGate.proceed.countDown()
            reconnect.join(5000); active.join(5000); service.onDestroy()
            (get("releaseThread") as? Thread)?.join(5000)
        }
    }

    @Test @Config(shadows = [ConnectBoundary::class])
    fun reviewSamePlayerReconnectCannotReopenAfterDisconnectCloseFailure() {
        ConnectBoundary.opened = 0; ConnectBoundary.closed.clear()
        val marker = IllegalArgumentException("review-disconnect-close")
        val closes = java.util.concurrent.atomic.AtomicInteger()
        set("drive", object : Drive(null) { override fun close() { closes.incrementAndGet(); throw marker } })
        p.connect(null, null)
        @Suppress("UNCHECKED_CAST")
        val connections = get("connectWorkers") as List<Thread>
        connections.last().join(5000)
        p.connect(null, null)
        connections.last().join(5000)
        assertEquals("Unsafe backend identity must refuse later same-player opens", 0, ConnectBoundary.opened)
        assertEquals(1, closes.get())
        assertEquals(CdPlayer.STATE_ERROR, p.state)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue(events.values.any { it.startsWith("error:") && it.contains(marker.message!!) })
    }

    @Test fun wideningModeRestartsReadRangeAndInvalidModeDoesNotMutate() {
        ready(toc(18, 19)); set("playMode", 2); set("readLba", 118); set("endOfDiscData", true); p.setPlayMode(0); assertEquals(false, get("endOfDiscData"))
        try { p.setPlayMode(4); fail() } catch (e: IllegalArgumentException) { assertEquals("invalid play mode: 4", e.message) }; assertEquals(0, p.getPlayMode())
    }
}
