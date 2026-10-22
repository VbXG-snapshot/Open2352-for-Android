package org.open2352.player.rip

import android.os.Looper
import java.io.*
import java.lang.reflect.Modifier
import java.nio.file.Files
import java.util.LinkedList
import java.util.Queue
import java.util.concurrent.*
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.open2352.player.meta.AlbumMeta
import org.open2352.player.scsi.*
import org.robolectric.*
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class) @Config(sdk = [28]) @LooperMode(LooperMode.Mode.PAUSED)
class RipEngineTest {
    @get:Rule val temp = TemporaryFolder()
    class FakeDrive : Drive(null) {
        val reads = arrayListOf<String>(); val replies: Queue<Any> = LinkedList()
        var speed = 0; var closes = 0; lateinit var worker: Thread; var interrupted = false
        var entered: CountDownLatch? = null; var release: CountDownLatch? = null; var blockSpeed = false; var speedFailure = false
        override fun setSpeedX(n: Int) { speed = n; worker = Thread.currentThread(); if (blockSpeed) block(); if (speedFailure) throw ScsiException("speed") }
        override fun requestSpeed(speedX: Int): SpeedSetResult {
            if (speedFailure) return SpeedSetResult.Failed(ScsiException("speed"))
            setSpeedX(speedX)
            return SpeedSetResult.Accepted
        }
        fun block() {
            entered!!.countDown()
            try { if (!release!!.await(5, TimeUnit.SECONDS)) throw AssertionError("drive timeout") } catch (e: InterruptedException) { interrupted = true; throw AssertionError("USB interrupted", e) }
        }
        override fun readCd(lba: Int, sectors: Int): ByteArray {
            reads.add("$lba:$sectors"); if (entered != null && !blockSpeed) block()
            val r = if (replies.isEmpty()) ByteArray(sectors * 2352) else replies.remove()
            if (r is ScsiException) throw r; if (r is RuntimeException) throw r; return r as ByteArray
        }
        override fun close() { closes++ }
    }
    class Events : RipEngine.Listener {
        val values = arrayListOf<String>(); val files = arrayListOf<File>()
        override fun onMediaInvalidated() { add("media-invalidated") }
        fun add(s: String) { assertSame(Looper.getMainLooper(), Looper.myLooper()); values.add(s) }
        override fun onTrackStart(i: Int, n: Int) { add("start:$i:$n") }
        override fun onTrackProgress(i: Int, t: Int, a: Int) { add("progress:$i:$t:$a") }
        override fun onTrackDone(i: Int, f: File?, ok: Boolean, error: String?) { files.add(f!!); add("done:$i:$ok:$error") }
        override fun onAllDone(ok: Int, bad: Int) { add("all:$ok:$bad") }
        override fun onWarning(s: String?) { add("warning:$s") }
    }
    open class NoWarning : RipEngine.Listener {
        override fun onTrackStart(i: Int, n: Int) {}
        override fun onTrackProgress(i: Int, t: Int, a: Int) {}
        override fun onTrackDone(i: Int, f: File?, ok: Boolean, error: String?) {}
        override fun onAllDone(ok: Int, bad: Int) {}
    }
    fun toc(vararg lengths: Int): Toc {
        val t = Toc.parse(byteArrayOf(0, 18, 1, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, -86, 0, 0, 0, 0, 1)); t.tracks.clear(); var lba = 100
        for (i in lengths.indices) { t.tracks.add(Toc.Track(i + 1, lba, lba + lengths[i], true)); lba += lengths[i] }; return t
    }
    // These characterize legacy raw I/O and writer bytes, not safe consistency extraction.
    fun engine(d: FakeDrive, t: Toc, m: AlbumMeta?, e: Events) = RipEngine(d, t, m, temp.newFolder(), e).apply {
        setExtractionMode(org.open2352.player.rip.secure.ExtractionMode.FastReadOnly)
    }
    fun finish(e: RipEngine, d: FakeDrive) {
        val f = RipEngine::class.java.getDeclaredField("thread"); f.isAccessible = true; val thread = f.get(e) as Thread
        assertNotNull(thread); thread.join(5000); assertFalse("worker leaked", thread.isAlive); assertFalse(e.isRunning()); assertEquals("cd-rip", thread.name); assertNotSame(Thread.currentThread(), thread)
        Shadows.shadowOf(Looper.getMainLooper()).idle(); assertEquals(0, d.closes)
    }
    @Test fun stage3AutomaticMaximumAndRefusalFeedbackReachRealRipWorker() {
        for (refused in listOf(false, true)) {
            val commands = mutableListOf<ByteArray>()
            val transport = object : ScsiTransport {
                override fun execute(cdb: ByteArray?, dataOut: ByteArray?, dataInLen: Int, timeoutMs: Int): ByteArray? {
                    commands.add(cdb!!.clone())
                    if (refused && (cdb[0].toInt() and 255) == 0xbb) throw ScsiException("unsupported", 2,
                        byteArrayOf(0x72,5,0x20,0,0,0,0,0))
                    return ByteArray(dataInLen)
                }
                override fun resetRecovery() { fail("No reset") }
                override fun close() { fail("Worker does not own backend") }
            }
            val events = Events()
            val rip = RipEngine(Drive(transport), toc(1), null, temp.newFolder(), events)
            rip.setRipSpeedX(0); rip.setExtractionMode(org.open2352.player.rip.secure.ExtractionMode.FastReadOnly); rip.start()
            val thread = RipEngine::class.java.getDeclaredField("thread").apply { isAccessible = true }.get(rip) as Thread
            thread.join(5000); assertFalse(thread.isAlive); Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals(255, commands.first()[2].toInt() and 255)
            assertEquals(255, commands.first()[3].toInt() and 255)
            assertTrue(events.values.contains("all:1:0"))
            assertEquals(refused, events.values.any { it.startsWith("warning:") && it.contains("未生效") })
        }
    }

    @Test fun stage3FailedRequestWarnsButUnsafeProtocolNeverReads() {
        for (fault in listOf(ScsiFault.COMMAND, ScsiFault.PROTOCOL)) {
            val commands = mutableListOf<Int>()
            val transport = object : ScsiTransport {
                override fun execute(cdb: ByteArray?, dataOut: ByteArray?, dataInLen: Int, timeoutMs: Int): ByteArray? {
                    val op = cdb!![0].toInt() and 255; commands.add(op)
                    if (op == 0xbb) throw ScsiException("speed failure", 2,
                        byteArrayOf(0x72,3,0x11,0,0,0,0,0), null, -1, -1, fault)
                    return ByteArray(dataInLen)
                }
                override fun resetRecovery() { fail("No reset") }
                override fun close() { fail("No close") }
            }
            val events = Events()
            val rip = RipEngine(Drive(transport), toc(1), null, temp.newFolder(), events)
            rip.setExtractionMode(org.open2352.player.rip.secure.ExtractionMode.FastReadOnly); rip.start()
            val thread = RipEngine::class.java.getDeclaredField("thread").apply { isAccessible = true }.get(rip) as Thread
            thread.join(5000); assertFalse(thread.isAlive); Shadows.shadowOf(Looper.getMainLooper()).idle()
            if (fault == ScsiFault.PROTOCOL) {
                assertEquals(listOf(0xbb), commands)
                assertFalse(events.values.any { it.contains("done:0:true") })
            } else {
                assertEquals(listOf(0xbb,0xbe), commands)
                assertTrue(events.values.any { it.startsWith("warning:") && it.contains("未确认") })
            }
        }
    }

    @Test fun stagedWavAndFlacPublishOriginalWriterBytesAndTypedResultOnlyAfterClose() {
        for (format in listOf("WAV", "FLAC")) {
            val directDrive = FakeDrive(); val directEvents = Events()
            val direct = engine(directDrive, toc(1), null, directEvents); direct.setFormat(format); direct.start(); finish(direct, directDrive)
            val golden = directEvents.files.single().readBytes()
            val staged = temp.newFolder(); val values = arrayListOf<String>(); var bytes = byteArrayOf()
            val uri = android.net.Uri.parse("content://media/audio/1")
            val publication = object : AudioPublication {
                override fun insert(name: String, mime: String, relativePath: String): android.net.Uri {
                    assertEquals("Music/Open2352/Final album/", relativePath); values.add("insert"); return uri
                }
                override fun copy(source: File, uri: android.net.Uri, cancelled: () -> Boolean) { bytes = source.readBytes(); values.add("copy-close") }
                override fun commit(uri: android.net.Uri) { values.add("commit") }
                override fun delete(uri: android.net.Uri) { fail("committed audio must survive") }
            }
            val drive = FakeDrive(); var result: RipTrackOutput? = null; var summary: RipSummary? = null
            val listener = object : RipEngine.Listener {
                override fun onTrackStart(index: Int, total: Int) {}
                override fun onTrackProgress(index: Int, trackPercent: Int, totalPercent: Int) {
                    if (trackPercent == 100) assertTrue(values.contains("commit"))
                }
                override fun onTrackDone(index: Int, outFile: File?, ok: Boolean, error: String?) { fail("staging is not a final file") }
                override fun onTrackPublished(index: Int, output: RipTrackOutput?, ok: Boolean, error: String?) { assertTrue(ok); result = output; values.add("done") }
                override fun onAllDone(okCount: Int, failCount: Int) { values.add("all:$okCount:$failCount") }
                override fun onTerminated(s: RipSummary) { summary = s; values.add("terminated") }
            }
            val engine = RipEngine(drive, toc(1), null, staged, listener)
            engine.setOutputJob(RipOutputJob("Final album", staged, null, publication)); engine.setFormat(format)
            engine.setExtractionMode(org.open2352.player.rip.secure.ExtractionMode.FastReadOnly); engine.start(); finish(engine, drive)
            assertArrayEquals(golden, bytes); assertEquals(uri, result!!.uri); assertNull(result!!.legacyFile)
            assertFalse(staged.exists()); assertEquals(RipSummary(1,0,false), summary)
            assertEquals(listOf("insert", "copy-close", "commit", "done", "all:1:0", "terminated"), values)
        }
    }

    @Test fun stage1ResetUaDuringReadStopsAffectedSessionAndInvalidatesOwnerOnce() {
        assertActiveUaStopsSession(0x29, false)
    }

    @Test fun stage1OtherUaDuringReadStopsAffectedSessionAndInvalidatesOwnerOnce() {
        assertActiveUaStopsSession(0x2a, false)
    }

    @Test fun stage1UnknownUaDuringReadStopsAffectedSessionAndInvalidatesOwnerOnce() {
        assertActiveUaStopsSession(null, false)
    }

    @Test fun stage1ResetUaDuringSpeedStopsAffectedSessionAndInvalidatesOwnerOnce() {
        assertActiveUaStopsSession(0x29, true)
    }

    @Test fun stage1OtherUaDuringSpeedStopsAffectedSessionAndInvalidatesOwnerOnce() {
        assertActiveUaStopsSession(0x2a, true)
    }

    @Test fun stage1UnknownUaDuringSpeedStopsAffectedSessionAndInvalidatesOwnerOnce() {
        assertActiveUaStopsSession(null, true)
    }

    @Test fun reviewCancelledSpeedStopsRipWithoutReadsPublicationOrMediaNotification() {
        val commands = mutableListOf<Int>(); val dir = temp.newFolder(); val events = Events()
        val transport = object : ScsiTransport {
            override fun execute(cdb: ByteArray?, dataOut: ByteArray?, dataInLen: Int, timeoutMs: Int): ByteArray? {
                val op = cdb!![0].toInt() and 255; commands.add(op)
                if (op == 0xbb) throw ScsiException("cancel", fault = ScsiFault.CANCELLED)
                return ByteArray(dataInLen)
            }
            override fun resetRecovery() { fail("No recovery") }; override fun close() { fail("No rip close") }
        }
        val engine = RipEngine(Drive(transport, { 0L }, {}), toc(1), null, dir, events)
        engine.setExtractionMode(org.open2352.player.rip.secure.ExtractionMode.FastReadOnly); engine.start()
        val thread = RipEngine::class.java.getDeclaredField("thread").apply { isAccessible = true }.get(engine) as Thread
        thread.join(5000); assertFalse(thread.isAlive); Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(0xbb), commands)
        assertTrue(RipEngine::class.java.getDeclaredField("cancelled").apply { isAccessible = true }.getBoolean(engine))
        assertFalse(events.values.contains("media-invalidated")); assertTrue(dir.listFiles()!!.isEmpty())
        assertFalse(events.values.any { it.startsWith("done:0:true:") })
    }

    @Test fun reviewTruncatedDescriptorSpeedStopsOldSnapshotAndInvalidatesOnce() {
        assertActiveUaStopsSession(null, true, byteArrayOf(0x72, 6, 0x29, 0, 0, 0, 0, 4))
    }

    @Test fun reviewDecodedUnsupportedSpeedStillAllowsEstablishedRip() {
        val commands = mutableListOf<Int>()
        val unsupported = ScsiException("unsupported", 2, byteArrayOf(0x72, 5, 0x20, 0, 0, 0, 0, 0))
        val transport = object : ScsiTransport {
            override fun execute(cdb: ByteArray?, dataOut: ByteArray?, dataInLen: Int, timeoutMs: Int): ByteArray? {
                val op = cdb!![0].toInt() and 255; commands.add(op)
                if (op == 0xbb) throw unsupported
                return ByteArray(dataInLen)
            }
            override fun resetRecovery() { fail("No recovery for optional speed") }
            override fun close() { fail("Rip does not own backend") }
        }
        val events = Events(); val dir = temp.newFolder()
        val engine = RipEngine(Drive(transport, { 0L }, {}), toc(1), null, dir, events)
        engine.setExtractionMode(org.open2352.player.rip.secure.ExtractionMode.FastReadOnly); engine.start()
        val thread = RipEngine::class.java.getDeclaredField("thread").apply { isAccessible = true }.get(engine) as Thread
        thread.join(5000); assertFalse(thread.isAlive); Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(0xbb, 0xbe), commands)
        assertFalse(events.values.contains("media-invalidated"))
        assertTrue(events.values.any { it.startsWith("done:0:true:") })
        assertEquals(1, dir.listFiles()!!.size)
    }

    private fun assertActiveUaStopsSession(asc: Int?, speed: Boolean, raw: ByteArray? = null) {
        // Key remains actionable while missing ASC/ASCQ stays unknown, never fabricated removal.
        val sense = raw ?: ByteArray(if (asc == null) 8 else 14).apply {
            this[0] = 0x70; this[2] = 6; this[7] = if (asc == null) 0 else 6
            if (asc != null) this[12] = asc.toByte()
        }
        val marker = ScsiException("active-ua-${asc ?: "unknown"}", 2, sense)
        val commands = mutableListOf<Int>()
        var thrown = false
        val transport = object : ScsiTransport {
            override fun execute(cdb: ByteArray?, dataOut: ByteArray?, dataInLen: Int, timeoutMs: Int): ByteArray? {
                val opcode = cdb!![0].toInt() and 255
                commands.add(opcode)
                if (!thrown && opcode == if (speed) 0xbb else 0xbe) { thrown = true; throw marker }
                return ByteArray(dataInLen)
            }
            override fun resetRecovery() { fail("Session UA must not be treated as BOT recovery") }
            override fun close() { fail("Rip never owns backend close") }
        }
        val values = mutableListOf<String>()
        val publications = mutableListOf<RipTrackOutput?>()
        val listener = object : NoWarning() {
            override fun onMediaInvalidated() { assertSame(Looper.getMainLooper(), Looper.myLooper()); values.add("invalidated") }
            override fun onTrackPublished(index: Int, output: RipTrackOutput?, ok: Boolean, error: String?) {
                if (ok) publications.add(output)
            }
        }
        val dir = temp.newFolder()
        val engine = RipEngine(Drive(transport), toc(1, 1), null, dir, listener)
        engine.setExtractionMode(org.open2352.player.rip.secure.ExtractionMode.FastReadOnly); engine.start()
        val thread = RipEngine::class.java.getDeclaredField("thread").apply { isAccessible = true }.get(engine) as Thread
        thread.join(5000); assertFalse("Rip worker must terminate", thread.isAlive)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals("No continued old-session command after UA", if (speed) listOf(0xbb) else listOf(0xbb, 0xbe), commands)
        assertEquals("Affected session owner invalidated exactly once", listOf("invalidated"), values)
        assertTrue("No successful file publication after session UA", publications.isEmpty())
        assertTrue("No old-session output survives", dir.listFiles()!!.isEmpty())
        assertEquals("Reset/unknown UA must retain command identity, not removal", ScsiFault.COMMAND, marker.fault)
        assertSame(sense, marker.sense)
        assertEquals(asc ?: -1, marker.asc())
    }

    @Test fun realDriveSpeedTerminalFaultPreventsReadPublicationAndInvalidatesOwnerOnce() {
        val changed = ByteArray(14).apply { this[0] = 0x70; this[7] = 6; this[2] = 6; this[12] = 0x28 }
        val absent = changed.clone().apply { this[2] = 2; this[12] = 0x3a }
        for (failure in listOf(ScsiException("changed", 2, changed), ScsiException("absent", 2, absent),
            ScsiException("removed", fault = ScsiFault.REMOVED))) {
            val commands = mutableListOf<Int>()
            val transport = object : ScsiTransport {
                override fun execute(cdb: ByteArray?, dataOut: ByteArray?, dataInLen: Int, timeoutMs: Int): ByteArray? {
                    val opcode = cdb!![0].toInt() and 255
                    commands.add(opcode)
                    if (opcode == 0xbb) throw failure
                    return ByteArray(dataInLen)
                }
                override fun resetRecovery() { fail("No terminal reset") }
                override fun close() { fail("Rip does not own backend") }
            }
            val events = Events()
            val dir = temp.newFolder()
            val engine = RipEngine(Drive(transport), toc(1, 1), AlbumMeta.empty(toc(1, 1)), dir, events)
            engine.setExtractionMode(org.open2352.player.rip.secure.ExtractionMode.FastReadOnly); engine.start()
            val thread = RipEngine::class.java.getDeclaredField("thread").apply { isAccessible = true }.get(engine) as Thread
            thread.join(5000); assertFalse(thread.isAlive)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals("SET CD SPEED terminal failure must prevent every READ", listOf(0xbb), commands)
            assertEquals(1, events.values.count { it == "media-invalidated" })
            assertTrue(events.files.isEmpty())
            assertTrue(dir.listFiles()!!.isEmpty())
            assertFalse(events.values.any { it.startsWith("start:") })
        }
    }

    @Test fun mediaChangeOrRemovalTerminatesOldMultitrackSessionWithoutPublication() {
        val sense = ByteArray(14).apply { this[0] = 0x70; this[7] = 6; this[2] = 6; this[12] = 0x28 }
        for (failure in listOf(ScsiException("changed", 2, sense), ScsiException("removed", fault = ScsiFault.REMOVED))) {
            val drive = FakeDrive().apply { replies.add(failure) }
            val events = Events()
            val engine = engine(drive, toc(1, 1), AlbumMeta.empty(toc(1, 1)), events)
            engine.setExtractionMode(org.open2352.player.rip.secure.ExtractionMode.FastReadOnly); engine.start(); finish(engine, drive)
            assertEquals("No later read using old TOC", listOf("100:1"), drive.reads)
            assertEquals("Session owner must discard old media identity", 1, events.values.count { it == "media-invalidated" })
            assertEquals(1, events.values.count { it.startsWith("start:") })
            assertFalse("No old-metadata success may be published", events.values.any { it.startsWith("done:") && it.contains(":true:") })
            assertTrue(events.files.none { it.exists() })
        }
    }

    @Test fun failedPublicationNeverReportsTotalSuccessAndContinuesNextTrack() {
        val staged = temp.newFolder()
        var attempts = 0
        val totals = arrayListOf<Int>()
        val published = arrayListOf<Boolean>()
        var summary: RipSummary? = null
        val publication = object : AudioPublication {
            override fun insert(name: String, mime: String, relativePath: String) = android.net.Uri.parse("content://media/audio/${++attempts}")
            override fun copy(source: File, uri: android.net.Uri, cancelled: () -> Boolean) {}
            override fun commit(uri: android.net.Uri) { if (attempts == 1) throw IOException("commit") }
            override fun delete(uri: android.net.Uri) {}
        }
        val listener = object : NoWarning() {
            override fun onTrackProgress(i: Int, t: Int, a: Int) { totals.add(a) }
            override fun onTrackPublished(index: Int, output: RipTrackOutput?, ok: Boolean, error: String?) { published.add(ok) }
            override fun onTerminated(s: RipSummary) { summary = s }
        }
        val drive = FakeDrive()
        val engine = RipEngine(drive, toc(1, 1), null, staged, listener)
        engine.setOutputJob(RipOutputJob("Failed album", staged, null, publication))
        engine.setExtractionMode(org.open2352.player.rip.secure.ExtractionMode.FastReadOnly); engine.start(); finish(engine, drive)
        assertEquals(listOf(false, true), published)
        assertEquals(RipSummary(1, 1, false), summary)
        assertFalse("failed album must not show total 100 success", totals.contains(100))
        assertFalse(staged.exists())
    }

    @Test fun unexpectedPublicationFailureCountsStartedTrackAsFailed() {
        val staged = temp.newFolder()
        var summary: RipSummary? = null
        val publication = object : AudioPublication {
            override fun insert(name: String, mime: String, relativePath: String): android.net.Uri = throw SecurityException("revoked")
            override fun copy(source: File, uri: android.net.Uri, cancelled: () -> Boolean) {}
            override fun commit(uri: android.net.Uri) {}
            override fun delete(uri: android.net.Uri) {}
        }
        val listener = object : NoWarning() {
            override fun onTerminated(s: RipSummary) { summary = s }
        }
        val drive = FakeDrive()
        val engine = RipEngine(drive, toc(1), null, staged, listener)
        engine.setOutputJob(RipOutputJob("Denied", staged, null, publication))
        engine.setExtractionMode(org.open2352.player.rip.secure.ExtractionMode.FastReadOnly); engine.start(); finish(engine, drive)
        assertEquals(RipSummary(0, 1, false), summary)
    }

    @Test fun cancelledPublicationCountsUnstartedSeparatelyAndKeepsCommittedAudio() {
        for (cancelAfterCommit in listOf(false, true)) {
            val staged = temp.newFolder()
            var engine: RipEngine? = null
            var commits = 0
            var deletions = 0
            var summary: RipSummary? = null
            val publication = object : AudioPublication {
                override fun insert(name: String, mime: String, relativePath: String) = android.net.Uri.parse("content://media/audio/1")
                override fun copy(source: File, uri: android.net.Uri, cancelled: () -> Boolean) {
                    if (!cancelAfterCommit) engine!!.cancel()
                }
                override fun commit(uri: android.net.Uri) { commits++; if (cancelAfterCommit) engine!!.cancel() }
                override fun delete(uri: android.net.Uri) { deletions++ }
            }
            val listener = object : NoWarning() {
                override fun onTrackPublished(index: Int, output: RipTrackOutput?, ok: Boolean, error: String?) {}
                override fun onTerminated(s: RipSummary) { summary = s }
            }
            val drive = FakeDrive()
            engine = RipEngine(drive, toc(1, 1, 1), null, staged, listener)
            engine.setOutputJob(RipOutputJob("Cancelled", staged, null, publication))
            engine.setExtractionMode(org.open2352.player.rip.secure.ExtractionMode.FastReadOnly); engine.start(); finish(engine, drive)
            assertEquals(if (cancelAfterCommit) 1 else 0, summary!!.succeeded)
            assertEquals(0, summary!!.failed)
            assertEquals(if (cancelAfterCommit) 2 else 3, summary!!.cancelledTracks)
            assertTrue(summary!!.cancelled)
            assertEquals(if (cancelAfterCommit) 1 else 0, commits)
            assertEquals(if (cancelAfterCommit) 0 else 1, deletions)
            assertEquals(1, drive.reads.size)
            assertFalse(staged.exists())
        }
    }

    @Test fun ripDoesNotMultiplyDriveRecoveryBudget() {
        val d = FakeDrive()
        d.replies.add(ScsiException("budget exhausted"))
        val events = Events()
        val worker = engine(d, toc(1), null, events)
        worker.start()
        finish(worker, d)
        assertEquals(listOf("100:1"), d.reads)
        assertEquals("all:0:1", events.values.last())
    }

    @Test fun terminalDriveFailureIsNotRetriedByRipEngine() {
        val bytes = byteArrayOf(0x70, 0, 5, 0, 0, 0, 0, 6, 0, 0, 0, 0, 0x20, 0)
        val d = FakeDrive()
        d.replies.add(ScsiException("illegal request", 1, bytes))
        val events = Events()
        val worker = engine(d, toc(1), null, events)
        worker.start()
        finish(worker, d)
        assertEquals(listOf("100:1"), d.reads)
        assertFalse(events.files.single().exists())
        assertEquals("all:0:1", events.values.last())
    }

    @Test fun rawBatchesLastShortAndMainHandlerCallbacks() {
        val d = FakeDrive(); val v = Events(); val e = engine(d, toc(18), null, v); e.start(); finish(e, d)
        assertEquals(listOf("100:16", "116:2"), d.reads); assertEquals(16, d.speed); assertEquals("start:0:1", v.values[0]); assertTrue(v.values.contains("progress:0:88:88")); assertTrue(v.values.contains("progress:0:100:100")); assertEquals("all:1:0", v.values.last())
        val wav = Files.readAllBytes(v.files[0].toPath()); assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        var data = -1; for (i in 12 until wav.size - 8) if (wav[i] == 'd'.code.toByte() && wav[i + 1] == 'a'.code.toByte() && wav[i + 2] == 't'.code.toByte() && wav[i + 3] == 'a'.code.toByte()) { data = i; break }
        assertTrue(data >= 0); assertEquals(42336, WavWriterTest.le(wav, data + 4))
    }
    @Test fun startIsInstanceSynchronizedAndFlagsVolatileAndDefaultWarningConcrete() {
        assertTrue(Modifier.isSynchronized(RipEngine::class.java.getMethod("start").modifiers)); for (name in arrayOf("running", "cancelled")) assertTrue(Modifier.isVolatile(RipEngine::class.java.getDeclaredField(name).modifiers))
        assertTrue(RipEngine.Listener::class.java.getMethod("onWarning", String::class.java).isDefault); NoWarning().onWarning(null)
        val d = FakeDrive(); d.entered = CountDownLatch(1); d.release = CountDownLatch(1); val v = Events(); val e = engine(d, toc(1), null, v)
        e.start(); try { assertTrue(d.entered!!.await(5, TimeUnit.SECONDS)); assertTrue(e.isRunning()); e.start(); assertTrue(v.values.isEmpty()) } finally { d.release!!.countDown() }
        finish(e, d); assertEquals(1, d.reads.size); assertEquals(1, v.values.count { it == "all:1:0" })
    }
    @Test fun cancellationDoesNotInterruptUsbAndDeletesPartialAndSkipsRemaining() {
        val d = FakeDrive(); d.entered = CountDownLatch(1); d.release = CountDownLatch(1); val v = Events(); val e = engine(d, toc(17, 1), null, v)
        e.start(); try { assertTrue(d.entered!!.await(5, TimeUnit.SECONDS)); e.cancel(); assertTrue(e.isRunning()); assertFalse(d.worker.isInterrupted) } finally { d.release!!.countDown() }; finish(e, d)
        assertFalse(d.interrupted); assertEquals(listOf("100:16"), d.reads); assertFalse(v.files[0].exists()); assertTrue(v.values.contains("done:0:false:已取消")); assertEquals("all:0:0", v.values.last())
    }
    @Test fun cancellationDuringLastBatchStillCompletesTrackThenCancelsNext() {
        val d = FakeDrive(); d.entered = CountDownLatch(1); d.release = CountDownLatch(1); val v = Events(); val e = engine(d, toc(1, 1), null, v)
        e.start(); try { assertTrue(d.entered!!.await(5, TimeUnit.SECONDS)); e.cancel() } finally { d.release!!.countDown() }; finish(e, d)
        assertFalse(v.files[0].exists()); assertEquals(1, v.files.size); assertFalse(v.values.contains("done:0:true:null")); assertTrue(v.values.contains("done:0:false:已取消")); assertEquals("all:0:0", v.values.last())
    }
    @Test fun cancellationBeforeCoverAndTracksHasZeroCounts() {
        val d = FakeDrive(); d.blockSpeed = true; d.entered = CountDownLatch(1); d.release = CountDownLatch(1); val v = Events(); val e = engine(d, toc(1), null, v)
        e.start(); try { assertTrue(d.entered!!.await(5, TimeUnit.SECONDS)); e.cancel() } finally { d.release!!.countDown() }; finish(e, d); assertEquals(listOf("all:0:0"), v.values); assertTrue(d.reads.isEmpty())
    }
    @Test fun wholeBatchRetryOnceAndFailureContinuesWithWholeDiscAccounting() {
        val d = FakeDrive(); d.replies.add(ScsiException("first")); val v = Events(); val e = engine(d, toc(16, 16), null, v); e.start(); finish(e, d)
        assertEquals(listOf("100:16", "116:16"), d.reads)
        assertFalse("failed partial exists", v.files[0].exists())
        assertTrue("saved track missing", v.files[1].exists())
        assertTrue(v.values.toString(), v.values.contains("done:0:false:读取失败: first"))
        assertTrue(v.values.toString(), v.values.contains("progress:1:100:99"))
        assertEquals("all:1:1", v.values.last())
    }
    @Test fun driveFailureIsNotConvertedToSecondSuccessfulAttempt() {
        val d = FakeDrive(); d.replies.add(ScsiException("transient")); val v = Events(); val e = engine(d, toc(1), null, v); e.start(); finish(e, d); assertEquals(listOf("100:1"), d.reads); assertFalse(v.files[0].exists()); assertEquals("all:0:1", v.values.last())
    }
    @Test fun filterPreservesOrderDuplicatesAndSelectedTotalNotDiscTotal() {
        val d = FakeDrive(); val v = Events(); val e = engine(d, toc(1, 2, 3), null, v); e.setTrackFilter(intArrayOf(2, 0, 2)); e.setRipSpeedX(-4); e.start(); finish(e, d)
        assertEquals(-4, d.speed); assertEquals(listOf("103:3", "100:1", "103:3"), d.reads); assertEquals(listOf("start:2:3", "start:0:3", "start:2:3"), v.values.filter { it.startsWith("start") }); assertTrue(v.values.contains("progress:2:100:42")); assertEquals("all:3:0", v.values.last())
    }
    @Test fun emptyAndInvalidFilterKeepAllDoneDefensiveCallback() {
        for (filter in arrayOf(IntArray(0), intArrayOf(99), intArrayOf(-1))) { val d = FakeDrive(); val v = Events(); val e = engine(d, toc(1), null, v); e.setTrackFilter(filter); e.start(); finish(e, d); assertEquals(listOf("all:0:0"), v.values); assertTrue(d.reads.isEmpty()) }
    }
    @Test fun zeroAndReversedTrackStillCreateSuccessfulEmptyWav() {
        val d = FakeDrive(); val v = Events(); val e = engine(d, toc(0, -1), null, v); e.start(); finish(e, d); assertTrue(d.reads.isEmpty()); assertTrue(v.files[0].exists()); assertTrue(v.files[1].exists()); assertTrue(v.values.contains("progress:0:100:100")); assertEquals("all:2:0", v.values.last())
    }
    @Test fun formatCaseNullFallbackAndUnsupportedValue() {
        val d = FakeDrive(); val v = Events(); val e = engine(d, toc(1), null, v); e.setFormat("fLaC"); e.setFormat(null); e.start(); finish(e, d); assertEquals("01 Track 1.wav", v.files[0].name)
        try { e.setFormat("mp3"); fail() } catch (expected: IllegalArgumentException) { assertEquals("不支持的抓轨格式: mp3", expected.message) }
    }
    @Test fun realFlacOutputIncludesMetadataAndCompressionConfiguration() {
        val d = FakeDrive(); val v = Events(); val m = AlbumMeta(); m.album = "Album"; m.artist = "Album Artist"; m.trackTitles.add("Song"); m.trackArtists.add("Solo"); m.year = "2026"; m.genre = "Rock"; m.comment = "Comment"
        val e = engine(d, toc(1), m, v); e.setFormat("flac"); e.setCompressLevel(-1); e.start(); finish(e, d)
        assertEquals("01 Song.flac", v.files[0].name); val bytes = Files.readAllBytes(v.files[0].toPath()); assertEquals("fLaC", String(bytes, 0, 4, Charsets.US_ASCII)); val raw = String(bytes, Charsets.UTF_8); assertTrue(raw.contains("TITLE=Song")); assertTrue(raw.contains("ARTIST=Solo")); assertTrue(raw.contains("ALBUM=Album"))
    }
    @Test fun wavMetadataArtistFallbackAndAsciiTrimAndFilenameSanitize() {
        val d = FakeDrive(); val v = Events(); val m = AlbumMeta(); m.album = "Album"; m.artist = "Fallback"; m.trackTitles.add("  a\\/<>:\"|?*\u0001b  "); m.trackTitles.add(" \t"); m.trackTitles.add("\u2003"); m.trackArtists.add(" \t")
        val e = engine(d, toc(1, 1, 1), m, v); e.start(); finish(e, d); assertEquals("01 a__________b.wav", v.files[0].name); assertEquals("02 Track 2.wav", v.files[1].name); assertEquals("03 \u2003.wav", v.files[2].name)
        val raw = String(Files.readAllBytes(v.files[0].toPath()), Charsets.UTF_8); assertTrue(raw.contains("Fallback")); assertTrue(raw.contains("Album"))
    }
    @Test fun filenameTruncatesAt100Utf16CharsAndBlankNullTitleFallback() {
        val d = FakeDrive(); val v = Events(); val m = AlbumMeta(); m.trackTitles.add("x".repeat(101)); m.trackTitles.add(null); val e = engine(d, toc(1, 1), m, v); e.start(); finish(e, d); assertEquals(107, v.files[0].name.length); assertEquals("02 Track 2.wav", v.files[1].name)
    }
    @Test fun malformedCoverWarnsBeforeTracksWithoutFailingAudio() {
        val d = FakeDrive(); val v = Events(); val m = AlbumMeta(); m.coverArt = byteArrayOf(1, 2, 3); val e = engine(d, toc(1), m, v); e.start(); finish(e, d); assertEquals("warning:封面读取失败，本次抓轨不包含封面", v.values[0]); assertTrue(v.files[0].exists()); assertEquals("all:1:0", v.values.last())
    }
    @Test fun writerCreationFailureCountsAndRetainsDirectoryOwnership() {
        val file = temp.newFile(); val d = FakeDrive(); val v = Events(); val e = RipEngine(d, toc(1, 1), null, file, v); e.setExtractionMode(org.open2352.player.rip.secure.ExtractionMode.FastReadOnly); e.start(); finish(e, d); assertTrue(file.exists()); assertEquals("all:0:2", v.values.last()); assertTrue(d.reads.isEmpty()); for (s in v.values) if (s.startsWith("done")) assertTrue(s.contains("false:写文件失败:"))
    }
    @Test fun unexpectedDriveFailureAbortsPartialAndReportsAccumulatedCounts() {
        val d = FakeDrive(); d.replies.add(ByteArray(2352)); d.replies.add(IllegalStateException("fatal")); val v = Events(); val e = engine(d, toc(1, 1, 1), null, v); e.start(); finish(e, d); assertEquals("all:1:0", v.values.last()); assertEquals(1, v.files.size); assertEquals(1, v.files[0].parentFile!!.listFiles()!!.size)
    }
    @Test fun speedScsiFailureIgnoredAndConstructorNullChecksAreIllegalArgument() {
        val d = FakeDrive(); d.speedFailure = true; val v = Events(); val t = toc(1); val dir = temp.newFolder(); val e = RipEngine(d, t, null, dir, v); e.setExtractionMode(org.open2352.player.rip.secure.ExtractionMode.FastReadOnly); e.start(); finish(e, d); assertEquals("all:1:0", v.values.last())
        for (n in 0 until 4) try { RipEngine(if (n == 0) null else d, if (n == 1) null else t, null, if (n == 2) null else dir, if (n == 3) null else v); fail() } catch (expected: IllegalArgumentException) { assertEquals("drive/toc/outDir/listener 不能为 null", expected.message) }
    }
}
