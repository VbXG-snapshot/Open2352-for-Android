package org.open2352.player.rip

import android.os.Looper
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.open2352.player.rip.secure.*
import org.open2352.player.scsi.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class SecureRipWorkerTest {
    @Test fun diagnosticBlockingStackGetterCannotPreventFailedOrCancelledTermination() {
        for (cancel in listOf(false, true)) {
            val directory = Files.createTempDirectory("diagnostic-worker-failure").toFile()
            val toc = Toc.parse(byteArrayOf(0,18,1,1,0,0,1,0,0,0,0,10,0,0,-86,0,0,0,0,26))
            val entered = java.util.concurrent.CountDownLatch(1)
            val release = java.util.concurrent.CountDownLatch(1)
            val getterRelease = java.util.concurrent.CountDownLatch(1)
            val calls = java.util.concurrent.atomic.AtomicInteger()
            val originalCause = IllegalArgumentException("retained")
            val failure = object : RuntimeException("reader failure", originalCause) {
                override fun getStackTrace(): Array<StackTraceElement> {
                    calls.incrementAndGet(); getterRelease.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    return emptyArray()
                }
            }
            var terminated: RipSummary? = null
            val engine = RipEngine(object : Drive(null) { override fun requestSpeed(speedX: Int) = SpeedSetResult.Accepted },
                toc, null, directory, object : RipEngine.Listener {
                    override fun onTrackStart(index: Int, total: Int) {}
                    override fun onTrackProgress(index: Int, trackPercent: Int, totalPercent: Int) {}
                    override fun onTrackDone(index: Int, outFile: java.io.File?, ok: Boolean, error: String?) { assertFalse(ok) }
                    override fun onAllDone(okCount: Int, failCount: Int) {}
                    override fun onTerminated(summary: RipSummary) { terminated = summary }
                })
            engine.setSecurePreflight { null } // Explicit approval for the controlled test reader, not physical qualification.
            engine.setSecureReaderFactory { _, _ -> object : SecureTrackReader {
                override fun cancel() { release.countDown() }
                override fun extract(begin: Int, end: Int, output: WriterPcmBatches): TrackQualityReport {
                    entered.countDown(); check(release.await(5, java.util.concurrent.TimeUnit.SECONDS)); throw failure
                }
            } }
            engine.start()
            val worker = RipEngine::class.java.getDeclaredField("thread").apply { isAccessible = true }.get(engine) as Thread
            try {
                assertTrue(entered.await(1, java.util.concurrent.TimeUnit.SECONDS))
                if (cancel) engine.cancel() else release.countDown()
                worker.join(3000); assertFalse("Diagnostic getter blocked rip termination", worker.isAlive)
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                assertEquals(0, calls.get()); assertSame(originalCause, failure.cause)
                assertEquals(RipSummary(0, if (cancel) 0 else 1, cancel, if (cancel) 1 else 0), terminated)
                assertTrue(directory.listFiles()!!.isEmpty())
            } finally { release.countDown(); getterRelease.countDown(); worker.join(5000); directory.deleteRecursively() }
        }
    }

    @Test fun interruptedReaderObservationsAreMergedBeforeExceptionSnapshot() {
        val directory = Files.createTempDirectory("interrupted-evidence").toFile()
        val toc = Toc.parse(byteArrayOf(0,18,1,1,0,0,1,0,0,0,0,10,0,0,-86,0,0,0,0,26))
        var result: RipJobResult? = null
        val engine = RipEngine(object : Drive(null) {
            override fun requestSpeed(speedX: Int) = SpeedSetResult.Accepted
        }, toc, null, directory, object : RipEngineTest.NoWarning() {
            override fun onJobResult(value: RipJobResult) { result = value }
        })
        engine.setSecurePreflight { null }
        engine.setSecureReaderFactory { _, _ -> object : SecureTrackReader {
            override fun cancel() {}
            override fun interruptedEvidence() = AudioErrorEvidence(listOf(10))
            override fun extract(begin: Int, end: Int, output: WriterPcmBatches): TrackQualityReport {
                throw IllegalArgumentException("later callback failure")
            }
        } }
        try {
            engine.start()
            val worker = RipEngine::class.java.getDeclaredField("thread").apply { isAccessible = true }.get(engine) as Thread
            worker.join(5000); assertFalse(worker.isAlive)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals(setOf(10), result!!.audioErrors.observedLbas)
            assertTrue(result!!.audioErrors.correctedLbas.isEmpty())
        } finally { directory.deleteRecursively() }
    }
    @Test fun failedTrackCorrectionsAreZeroButObservedEvidenceSurvives() {
        val directory = Files.createTempDirectory("failed-evidence").toFile()
        val toc = Toc.parse(byteArrayOf(0,18,1,1,0,0,1,0,0,0,0,10,0,0,-86,0,0,0,0,26))
        var result: RipJobResult? = null
        val engine = RipEngine(object : Drive(null) {
            override fun requestSpeed(speedX: Int) = SpeedSetResult.Accepted
        }, toc, null, directory, object : RipEngineTest.NoWarning() {
            override fun onJobResult(value: RipJobResult) { result = value }
        })
        engine.setSecurePreflight { null }
        engine.setSecureReaderFactory { _, _ -> object : SecureTrackReader {
            override fun cancel() {}
            override fun extract(begin: Int, end: Int, output: WriterPcmBatches) =
                TrackQualityReport(2, 14, 4, 1, 4, audioErrors =
                    AudioErrorEvidence(listOf(10), listOf(10), RecoveryBasis.LocalObservations))
        } }
        try {
            engine.start()
            val worker = RipEngine::class.java.getDeclaredField("thread").apply { isAccessible = true }.get(engine) as Thread
            worker.join(5000); assertFalse(worker.isAlive)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals(setOf(10), result!!.audioErrors.observedLbas)
            assertEquals(emptySet<Int>(), result!!.audioErrors.correctedLbas)
        } finally { directory.deleteRecursively() }
    }

    @Test fun comparisonActualReaderPublishesOnlyMatchedWholeTrack() {
        for (mismatch in listOf(false, true)) {
            val directory = Files.createTempDirectory("comparison-worker").toFile()
            val toc = Toc.parse(byteArrayOf(0,18,1,1,0,0,1,0,0,0,0,10,0,0,-86,0,0,0,0,29))
            var reads = 0; var summary: RipSummary? = null
            var jobResult: RipJobResult? = null
            val drive = object : Drive(null) {
                override fun requestSpeed(speedX: Int) = SpeedSetResult.Accepted
                override fun readCdOnce(lba: Int, sectors: Int, timeoutMs: Int): ByteArray {
                    reads++
                    return ByteArray(sectors * 2352) { ((lba * 2352 + it) * 31).toByte() }.also {
                        if (mismatch && reads == 4) it[2] = (it[2].toInt() xor 1).toByte()
                    }
                }
            }
            val engine = RipEngine(drive, toc, null, directory, object : RipEngineTest.NoWarning() {
                override fun onJobResult(result: RipJobResult) { jobResult = result }
                override fun onTerminated(result: RipSummary) { summary = result }
            })
            engine.setExtractionMode(ExtractionMode.ComparisonUnverified)
            engine.setSecureReaderFactory { _, _ -> LegacyComparisonFixture(drive, 7L, { 7L }) }
            try {
                engine.start()
                val worker = RipEngine::class.java.getDeclaredField("thread").apply { isAccessible = true }.get(engine) as Thread
                worker.join(5000); assertFalse(worker.isAlive)
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                assertNotNull("Worker must retain selected-job discrepancy evidence", jobResult)
                assertTrue(jobResult!!.normallyCompleted)
                assertEquals(if (mismatch) setOf(26) else emptySet<Int>(), jobResult!!.audioErrors.observedLbas)
                assertTrue(jobResult!!.audioErrors.correctedLbas.isEmpty())
                assertEquals(4, reads)
                assertEquals(if (mismatch) 0 else 1, summary!!.succeeded)
                assertEquals(if (mismatch) 1 else 0, summary!!.failed)
                val files = directory.listFiles()!!
                assertEquals(if (mismatch) 0 else 1, files.size)
                if (!mismatch) {
                    val wav = files.single().readBytes()
                    val data = (0 until wav.size - 8).first { wav.copyOfRange(it, it + 4).contentEquals("data".toByteArray()) } + 8
                    assertArrayEquals(ByteArray(19 * 2352) { ((10 * 2352 + it) * 31).toByte() }, wav.copyOfRange(data, data + 19 * 2352))
                }
            } finally { directory.deleteRecursively() }
        }
    }

    @Test fun fastCaptureNeedsSessionPreflightWithoutSecureCacheQualification() {
        val directory = Files.createTempDirectory("fast-session").toFile()
        try {
            val toc = Toc.parse(byteArrayOf(0,18,1,1,0,16,1,0,0,0,0,0,0,16,-86,0,0,0,0,16))
            val phases = mutableListOf<String>()
            val engine = RipEngine(object : Drive(null) {
                override fun requestSpeed(speedX: Int): SpeedSetResult {
                    phases.add("speed"); return SpeedSetResult.Accepted
                }
            }, toc, null, directory, object : RipEngineTest.NoWarning() {})
            engine.setExtractionMode(ExtractionMode.FastReadOnly)
            engine.setSecurePreflight { fail("No cache qualification for fast mode"); null }
            engine.setSecureReaderFactory { _, _ -> object : SecureTrackReader {
                override fun cancel() {}
                override fun extract(begin: Int, end: Int, output: WriterPcmBatches): TrackQualityReport {
                    phases.add("extract")
                    return TrackQualityReport(3, 7, 1, 0, 6)
                }
            } }
            engine.setSessionPreflight { phases.add("session"); SessionProof.SINGLE }
            engine.start()
            val thread = RipEngine::class.java.getDeclaredField("thread").apply { isAccessible = true }.get(engine) as Thread
            thread.join(5000); assertFalse(thread.isAlive)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf("session", "speed", "extract"), phases)
        } finally { directory.deleteRecursively() }
    }

    @Test fun sessionPreflightHonorsChangedMediaDespiteCancelledUiAndDoesNotDispatchSpeed() {
        for (changed in listOf(true, false)) {
            val directory = Files.createTempDirectory("cancelled-recheck").toFile()
            try {
                val toc = Toc.parse(byteArrayOf(0,18,1,1,0,16,1,0,0,0,0,0,0,16,-86,0,0,0,0,16))
                val events = mutableListOf<String>()
                val engine = RipEngine(object : Drive(null) {
                    override fun requestSpeed(speedX: Int): SpeedSetResult {
                        events.add("speed"); return SpeedSetResult.Accepted
                    }
                }, toc, null, directory, object : RipEngineTest.NoWarning() {
                    override fun onMediaInvalidated() { events.add("invalidate") }
                    override fun onTerminated(summary: RipSummary) { events.add("release") }
                })
                engine.setExtractionMode(ExtractionMode.FastReadOnly)
                val probeDrive = Drive(object : ScsiTransport {
                    override fun execute(cdb: ByteArray?, dataOut: ByteArray?, dataInLen: Int, timeoutMs: Int): ByteArray {
                        assertEquals(0x43, cdb!![0].toInt())
                        if (cdb[2].toInt() == 1) return byteArrayOf(0,10,1,1,0,16,1,0,0,0,0,0)
                        engine.cancel() // While the format-0 recheck is in flight, not before dispatch.
                        return byteArrayOf(0,18,1,1,0,16,1,0,0,0,0,0,0,16,-86,0,0,0,0,16)
                            .apply { if (changed) this[19]++ }
                    }
                    override fun resetRecovery() = fail()
                    override fun close() = fail()
                }, { 0L }, {})
                engine.setSessionPreflight {
                    probeDrive.probeSingleSession(toc.discSnapshot, {
                        if (engine.isCancelled()) throw ScsiException("cancelled", fault = ScsiFault.CANCELLED)
                        true
                    }, { true })
                }
                engine.start()
                val thread = RipEngine::class.java.getDeclaredField("thread").apply { isAccessible = true }.get(engine) as Thread
                thread.join(5000); assertFalse(thread.isAlive)
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                assertEquals(if (changed) listOf("invalidate", "release") else listOf("release"), events)
            } finally { directory.deleteRecursively() }
        }
    }

    @Test fun mediaTerminationInvalidatesBeforeLoanReleaseEvenWhenCancellationWins() {
        val toc = Toc.parse(byteArrayOf(0,18,1,1,0,16,1,0,0,0,0,0,0,16,-86,0,0,0,0,16))
        for (cancelled in listOf(false, true)) for (code in listOf(8, 10, 11, 17, 12, 7)) {
            val events = mutableListOf<String>()
            val directory = Files.createTempDirectory("native-session-identity").toFile()
            val engine = RipEngine(object : Drive(null) {
                override fun requestSpeed(speedX: Int) = SpeedSetResult.Accepted
            }, toc, null, directory, object : RipEngineTest.NoWarning() {
                override fun onMediaInvalidated() {
                    assertSame(Looper.getMainLooper(), Looper.myLooper())
                    events.add("invalidated")
                }
                override fun onTerminated(summary: RipSummary) {
                    assertEquals(cancelled, summary.cancelled)
                    events.add("released")
                }
            })
            engine.setSecurePreflight { null }
            engine.setSecureReaderFactory { _, _ -> object : SecureTrackReader {
                override fun cancel() {}
                override fun extract(begin: Int, end: Int, output: WriterPcmBatches): TrackQualityReport {
                    if (cancelled) engine.cancel()
                    return TrackQualityReport(3, code, 1, 0, 6)
                }
            } }
            try {
                engine.start()
                val thread = RipEngine::class.java.getDeclaredField("thread").apply { isAccessible = true }.get(engine) as Thread
                thread.join(5000); assertFalse(thread.isAlive)
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                val expected = if (code in listOf(8,10,11,17)) listOf("invalidated", "released") else listOf("released")
                assertEquals("code=$code, cancelled=$cancelled", expected, events)
            } finally { directory.deleteRecursively() }
        }
    }

    @Test fun fatalNativeSessionStopsBeforeNextTrackWithoutPretendingUserCancelled() {
        for (termination in listOf(5, 6, 8, 10, 11, 13, 17, 7)) {
            val directory = Files.createTempDirectory("fatal-native-session").toFile()
            val toc = Toc.parse(byteArrayOf(0,26,1,2,0,0,1,0,0,0,0,10,0,0,2,0,0,0,0,26,0,0,-86,0,0,0,0,42))
            var calls = 0
            var job: RipJobResult? = null
            var summary: RipSummary? = null
            val engine = RipEngine(object : Drive(null) {
                override fun requestSpeed(speedX: Int) = SpeedSetResult.Accepted
            }, toc, null, directory, object : RipEngineTest.NoWarning() {
                override fun onJobResult(result: RipJobResult) { job = result }
                override fun onFinished(value: RipSummary) { summary = value }
            })
            engine.setSecurePreflight { null }
            engine.setSecureReaderFactory { _, _ ->
                calls++
                object : SecureTrackReader {
                    override fun cancel() {}
                    override fun extract(begin: Int, end: Int, output: WriterPcmBatches) =
                        TrackQualityReport(3, termination, calls, 0, 6)
                }
            }
            try {
                engine.start()
                val worker = RipEngine::class.java.getDeclaredField("thread").apply { isAccessible = true }.get(engine) as Thread
                worker.join(5000); assertFalse(worker.isAlive)
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                val fatal = termination != 7
                assertEquals("later track dispatched after termination=$termination", if (fatal) 1 else 2, calls)
                assertEquals(RipSummary(0, if (fatal) 1 else 2, false, 0), summary)
                assertEquals(!fatal, job!!.normallyCompleted)
                assertTrue(directory.listFiles()!!.isEmpty())
            } finally { directory.deleteRecursively() }
        }
    }

    @Test fun jobEvidenceUsesOnlySelectedRangesAndDeduplicatesRepeatedLocations() {
        val directory = Files.createTempDirectory("job-evidence").toFile()
        val toc = Toc.parse(byteArrayOf(0,26,1,2,0,0,1,0,0,0,0,10,0,0,2,0,0,0,0,26,0,0,-86,0,0,0,0,42))
        var job: RipJobResult? = null
        val starts = mutableListOf<Int>()
        val events = mutableListOf<String>()
        val engine = RipEngine(object : Drive(null) {
            override fun requestSpeed(speedX: Int) = SpeedSetResult.Accepted
        }, toc, null, directory, object : RipEngineTest.NoWarning() {
            override fun onTrackStart(index: Int, total: Int) { starts.add(index) }
            override fun onJobResult(result: RipJobResult) { job = result; events.add("result") }
            override fun onFinished(summary: RipSummary) { events.add("finished") }
            override fun onTerminated(summary: RipSummary) { events.add("terminated") }
        })
        engine.setExtractionMode(ExtractionMode.ComparisonUnverified)
        engine.setTrackFilter(intArrayOf(1, 1))
        engine.setSecureReaderFactory { _, _ -> object : SecureTrackReader {
            override fun cancel() {}
            override fun extract(begin: Int, end: Int, output: WriterPcmBatches) =
                TrackQualityReport(2, 18, 2, 9, 1,
                    audioErrors = AudioErrorEvidence(listOf(10, 26, 26, 27), listOf(26)))
        } }
        try {
            engine.start()
            val worker = RipEngine::class.java.getDeclaredField("thread").apply { isAccessible = true }.get(engine) as Thread
            worker.join(5000); assertFalse(worker.isAlive)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf(1, 1), starts)
            assertEquals(listOf("result", "finished", "terminated"), events)
            assertTrue(job!!.normallyCompleted)
            assertEquals(setOf(26, 27), job!!.audioErrors.observedLbas)
            assertEquals("Rejected tracks cannot contribute corrected positions", emptySet<Int>(), job!!.audioErrors.correctedLbas)
            assertTrue(directory.listFiles()!!.isEmpty())
        } finally { directory.deleteRecursively() }
    }

    @Test fun comparisonStagingDeadlineDiscardsTemporaryOutputWithoutPublication() {
        for (sectors in listOf(16, 19)) {
            val directory = Files.createTempDirectory("comparison-staging-deadline").toFile()
            val toc = Toc.parse(byteArrayOf(0,18,1,1,0,0,1,0,0,0,0,10,0,0,-86,0,0,0,0,(10 + sectors).toByte()))
            var now = 100L; var staged = 0; var published = 0
            var report: TrackQualityReport? = null; var summary: RipSummary? = null
            val drive = object : Drive(null) {
                override fun requestSpeed(speedX: Int) = SpeedSetResult.Accepted
                override fun readCdOnce(lba: Int, sectors: Int, timeoutMs: Int): ByteArray {
                    now += 5_000L
                    return ByteArray(sectors * 2352) { ((lba * 2352 + it) * 31).toByte() }
                }
            }
            val engine = RipEngine(drive, toc, null, directory, object : RipEngineTest.NoWarning() {
                override fun onTrackPublished(index: Int, output: RipTrackOutput?, ok: Boolean, error: String?) {
                    if (ok) published++
                }
                override fun onTerminated(result: RipSummary) { summary = result }
            })
            engine.setExtractionMode(ExtractionMode.ComparisonUnverified)
            engine.setSecureReaderFactory { _, _ -> object : SecureTrackReader {
                val actual = LegacyComparisonFixture(drive, 7L, { 7L }, { now })
                override fun cancel() = actual.cancel()
                override fun extract(begin: Int, end: Int, output: WriterPcmBatches): TrackQualityReport {
                    var next = begin
                    // Forward into the real worker's temporary writer before advancing time.
                    val timed = WriterPcmBatches(begin, end) { data ->
                        output.append(next, data)
                        next += data.size / 2352
                        if (next == end) {
                            output.finish()
                            assertTrue(directory.listFiles()!!.any { it.length() >= sectors * 2352L })
                            staged++
                            now += 20_000L
                        }
                    }
                    return actual.extract(begin, end, timed).also { report = it }
                }
            } }
            try {
                engine.start()
                val worker = RipEngine::class.java.getDeclaredField("thread").apply { isAccessible = true }.get(engine) as Thread
                worker.join(5000); assertFalse(worker.isAlive)
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                assertEquals(1, staged)
                assertEquals(18, report!!.termination)
                assertFalse(report!!.allCompared)
                assertEquals(0, published)
                assertEquals(0, summary!!.succeeded); assertEquals(1, summary!!.failed)
                assertTrue(directory.listFiles()!!.isEmpty())
            } finally { directory.deleteRecursively() }
        }
    }

    @Test fun comparisonWithoutReaderMustNeverFallBackToRaw() {
        val directory = Files.createTempDirectory("comparison-no-reader").toFile()
        var raw = 0
        val toc = Toc.parse(byteArrayOf(0,18,1,1,0,0,1,0,0,0,0,10,0,0,-86,0,0,0,0,26))
        val engine = RipEngine(object : Drive(null) {
            override fun requestSpeed(speedX: Int) = SpeedSetResult.Accepted
            override fun readCd(lba: Int, sectors: Int): ByteArray { raw++; return ByteArray(sectors * 2352) }
        }, toc, null, directory, RipEngineTest.NoWarning())
        engine.setExtractionMode(ExtractionMode.ComparisonUnverified)
        try {
            engine.start()
            val worker = RipEngine::class.java.getDeclaredField("thread").apply { isAccessible = true }.get(engine) as Thread
            worker.join(5000); assertFalse(worker.isAlive)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals(0, raw); assertTrue(directory.listFiles()!!.isEmpty())
        } finally { directory.deleteRecursively() }
    }

    @Test fun absentSafeContractBlocksRawBeforeSpeedOrOutput() = assertAbsentSafeContract(false)
    @Test fun absentSafeContractBlocksCustomReaderBeforeSpeedOrOutput() = assertAbsentSafeContract(true)
    private fun assertAbsentSafeContract(custom: Boolean) {
        run {
            val directory = Files.createTempDirectory("absent-safe-contract").toFile()
            val events = mutableListOf<String>()
            val toc = Toc.parse(byteArrayOf(0,18,1,1,0,0,1,0,0,0,0,10,0,0,-86,0,0,0,0,26))
            val engine = RipEngine(object : Drive(null) {
                override fun requestSpeed(speedX: Int): SpeedSetResult { events.add("speed"); return SpeedSetResult.Accepted }
                override fun readCd(lba: Int, sectors: Int): ByteArray { events.add("raw"); return ByteArray(sectors * 2352) }
            }, toc, null, directory, object : RipEngine.Listener {
                override fun onTrackStart(index: Int, total: Int) { events.add("start") }
                override fun onTrackProgress(index: Int, trackPercent: Int, totalPercent: Int) { events.add("progress") }
                override fun onTrackDone(index: Int, outFile: java.io.File?, ok: Boolean, error: String?) { events.add("done") }
                override fun onAllDone(okCount: Int, failCount: Int) { events.add("all") }
                override fun onBlocked(report: TrackQualityReport) { events.add("blocked") }
                override fun onTerminated(summary: RipSummary) { events.add("terminated") }
            })
            if (custom) engine.setSecureReaderFactory { _, _ ->
                events.add("factory")
                object : SecureTrackReader {
                    override fun cancel() {}
                    override fun extract(begin: Int, end: Int, output: WriterPcmBatches) = TrackQualityReport(2, 0, 0, 0, 1)
                }
            }
            try {
                engine.start()
                val worker = RipEngine::class.java.getDeclaredField("thread").apply { isAccessible = true }.get(engine) as Thread
                worker.join(5000); assertFalse(worker.isAlive)
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                println("H5 custom=$custom events=$events files=${directory.listFiles()!!.size}")
                assertEquals(listOf("blocked", "terminated"), events)
                assertTrue(directory.listFiles()!!.isEmpty())
            } finally { directory.deleteRecursively() }
        }
    }

    @Test fun approvedPreflightWithoutSecureReaderStillBlocksRawSafePath() {
        val directory = Files.createTempDirectory("missing-safe-reader").toFile()
        val events = mutableListOf<String>()
        val toc = Toc.parse(byteArrayOf(0,18,1,1,0,0,1,0,0,0,0,10,0,0,-86,0,0,0,0,26))
        val engine = RipEngine(object : Drive(null) {
            override fun requestSpeed(speedX: Int): SpeedSetResult { events.add("speed"); return SpeedSetResult.Accepted }
            override fun readCd(lba: Int, sectors: Int) = ByteArray(sectors * 2352)
        }, toc, null, directory, object : RipEngineTest.NoWarning() {
            override fun onBlocked(report: TrackQualityReport) { events.add("blocked") }
            override fun onTerminated(summary: RipSummary) { events.add("terminated") }
        })
        engine.setSecurePreflight { null }
        try {
            engine.start()
            val worker = RipEngine::class.java.getDeclaredField("thread").apply { isAccessible = true }.get(engine) as Thread
            worker.join(5000); assertFalse(worker.isAlive)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf("blocked", "terminated"), events)
            assertTrue(directory.listFiles()!!.isEmpty())
        } finally { directory.deleteRecursively() }
    }

    @Test fun missingCapabilityBlocksOnceBeforeElevenTracksOrOutputWork() {
        val directory = Files.createTempDirectory("preflight").toFile()
        var speedRequests = 0
        val toc = Toc.parse(byteArrayOf(0,18,1,1,0,0,1,0,0,0,0,10,0,0,-86,0,0,0,0,26))
        val events = mutableListOf<String>()
        val engine = RipEngine(object : Drive(null) {
            override fun requestSpeed(speedX: Int): SpeedSetResult { speedRequests++; return SpeedSetResult.Accepted }
        }, toc, null, directory, object : RipEngine.Listener {
            override fun onTrackStart(index: Int, total: Int) { events.add("track") }
            override fun onTrackProgress(index: Int, trackPercent: Int, totalPercent: Int) { events.add("progress") }
            override fun onTrackDone(index: Int, outFile: java.io.File?, ok: Boolean, error: String?) { events.add("done") }
            override fun onAllDone(okCount: Int, failCount: Int) { events.add("all:$okCount:$failCount") }
            override fun onTerminated(summary: RipSummary) { events.add("terminated") }
        })
        engine.setTrackFilter(IntArray(11) { 0 })
        val setter = engine.javaClass.methods.firstOrNull { it.name == "setSecurePreflight" }
        assertNotNull("Missing job-level preflight; Unknown repeats for every selected track", setter)
        setter!!.invoke(engine, { TrackQualityReport(2, 0, 0, 0, 1) })
        try {
            engine.start()
            val worker = RipEngine::class.java.getDeclaredField("thread").apply { isAccessible = true }.get(engine) as Thread
            worker.join(5000); assertFalse(worker.isAlive)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals(0, speedRequests)
            assertEquals(listOf("terminated"), events)
            assertTrue(directory.listFiles()!!.isEmpty())
        } finally { directory.deleteRecursively() }
    }

    @Test fun interleavedReaderAndWriterProgressNeverRegresses() {
        val directory = Files.createTempDirectory("monotonic-progress").toFile()
        val toc = Toc.parse(byteArrayOf(0,18,1,1,0,0,1,0,0,0,0,10,0,0,-86,0,0,0,0,42))
        val progress = mutableListOf<Int>()
        val engine = RipEngine(object : Drive(null) { override fun requestSpeed(speedX: Int) = SpeedSetResult.Accepted },
            toc, null, directory, object : RipEngine.Listener {
                override fun onTrackStart(index: Int, total: Int) {}
                override fun onTrackProgress(index: Int, trackPercent: Int, totalPercent: Int) { progress.add(trackPercent) }
                override fun onTrackDone(index: Int, outFile: java.io.File?, ok: Boolean, error: String?) {}
                override fun onAllDone(okCount: Int, failCount: Int) {}
            })
        engine.setExtractionMode(ExtractionMode.FastReadOnly)
        engine.setSecureReaderFactory { _, _ -> object : SecureTrackReader {
            lateinit var listener: (Int, Boolean) -> Unit
            override fun setProgressListener(listener: (Int, Boolean) -> Unit) { this.listener = listener }
            override fun cancel() {}
            override fun extract(begin: Int, end: Int, output: WriterPcmBatches): TrackQualityReport {
                listener(42, false)
                output.append(10, ByteArray(16 * 2352))
                listener(26, false)
                output.append(26, ByteArray(16 * 2352))
                output.finish()
                return TrackQualityReport(0, 0, 2, 0, -1)
            }
        } }
        try {
            engine.start()
            val worker = RipEngine::class.java.getDeclaredField("thread").apply { isAccessible = true }.get(engine) as Thread
            worker.join(5000); assertFalse(worker.isAlive)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertTrue("Progress regressed: $progress", progress.zipWithNext().all { (a, b) -> b >= a })
            assertEquals("Read observations cannot outrun staged writer PCM", 50, progress.first().toInt())
            assertEquals(100, progress.last().toInt())
        } finally { directory.deleteRecursively() }
    }

    @Test fun reviewSecureRecoveryEventsRemainBoundedAndTaskOwned() {
        val directory = Files.createTempDirectory("secure-recovery").toFile()
        val toc = Toc.parse(byteArrayOf(0,18,1,1,0,0,1,0,0,0,0,10,0,0,-86,0,0,0,0,42))
        val events = mutableListOf<Boolean>()
        val drive = object : Drive(null) { override fun requestSpeed(speedX: Int) = SpeedSetResult.Accepted }
        val engine = RipEngine(drive, toc, null, directory, object : RipEngine.Listener {
            override fun onTrackStart(index: Int, total: Int) {}
            override fun onTrackProgress(index: Int, trackPercent: Int, totalPercent: Int) {}
            override fun onTrackDone(index: Int, outFile: java.io.File?, ok: Boolean, error: String?) {}
            override fun onAllDone(okCount: Int, failCount: Int) {}
            override fun onTrackRecovery(index: Int, recovering: Boolean) { events.add(recovering) }
        })
        engine.setSecurePreflight { null } // Controlled first-party reader contract.
        engine.setSecureReaderFactory { _, _ -> object : SecureTrackReader {
            lateinit var listener: (Int, Boolean) -> Unit
            override fun setProgressListener(listener: (Int, Boolean) -> Unit) { this.listener = listener }
            override fun cancel() {}
            override fun extract(begin: Int, end: Int, output: WriterPcmBatches): TrackQualityReport {
                listener(26, false)
                listener(26, true)
                return TrackQualityReport(2, 0, 2, 1, 1)
            }
        } }
        engine.start()
        val worker = RipEngine::class.java.getDeclaredField("thread").apply { isAccessible = true }.get(engine) as Thread
        worker.join(5000)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(false, true), events)
        directory.deleteRecursively()
    }

    @Test fun reviewSecureWriterProgressArrivesBeforeExtractionReturns() {
        val directory = Files.createTempDirectory("secure-progress").toFile()
        val toc = Toc.parse(byteArrayOf(0,18,1,1,0,0,1,0,0,0,0,10,0,0,-86,0,0,0,0,42))
        val entered = java.util.concurrent.CountDownLatch(1)
        val proceed = java.util.concurrent.CountDownLatch(1)
        val progress = mutableListOf<Int>()
        val drive = object : Drive(null) { override fun requestSpeed(speedX: Int) = SpeedSetResult.Accepted }
        val engine = RipEngine(drive, toc, null, directory, object : RipEngine.Listener {
            override fun onTrackStart(index: Int, total: Int) {}
            override fun onTrackProgress(index: Int, trackPercent: Int, totalPercent: Int) { progress.add(trackPercent) }
            override fun onTrackDone(index: Int, outFile: java.io.File?, ok: Boolean, error: String?) {}
            override fun onAllDone(okCount: Int, failCount: Int) {}
        })
        engine.setExtractionMode(ExtractionMode.FastReadOnly)
        engine.setSecureReaderFactory { _, _ -> object : SecureTrackReader {
            override fun cancel() { proceed.countDown() }
            override fun extract(begin: Int, end: Int, output: WriterPcmBatches): TrackQualityReport {
                output.append(10, ByteArray(16 * 2352) { 7 })
                entered.countDown()
                check(proceed.await(5, java.util.concurrent.TimeUnit.SECONDS))
                output.append(26, ByteArray(16 * 2352) { 9 })
                output.finish()
                return TrackQualityReport(0, 0, 2, 0, -1)
            }
        } }
        engine.start()
        val worker = RipEngine::class.java.getDeclaredField("thread").apply { isAccessible = true }.get(engine) as Thread
        try {
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals("No incremental native writer progress", listOf(50), progress)
            assertTrue(worker.isAlive)
            engine.cancel()
        } finally { proceed.countDown(); worker.join(5000); directory.deleteRecursively() }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertFalse("Cancelled task emitted queued completion progress", progress.contains(100))
    }

    @Test fun fastReaderCallbackExceptionCannotBecomeZeroFailureSuccess() {
        val directory = Files.createTempDirectory("fast-failure").toFile()
        val toc = Toc.parse(byteArrayOf(0,18,1,1,0,0,1,0,0,0,0,10,0,0,-86,0,0,0,0,26))
        val events = mutableListOf<String>()
        val drive = object : Drive(null) { override fun requestSpeed(speedX: Int) = SpeedSetResult.Accepted }
        val engine = RipEngine(drive,toc,null,directory,object : RipEngine.Listener {
            override fun onTrackStart(index: Int,total: Int) {}
            override fun onTrackProgress(index: Int,trackPercent: Int,totalPercent: Int) {}
            override fun onTrackDone(index: Int,outFile: java.io.File?,ok: Boolean,error: String?) {}
            override fun onAllDone(okCount: Int,failCount: Int) { events.add("$okCount:$failCount") }
        })
        engine.setExtractionMode(ExtractionMode.FastReadOnly)
        engine.setSecureReaderFactory { _,_ -> object : SecureTrackReader {
            override fun cancel() {}
            override fun extract(begin: Int,end: Int,output: WriterPcmBatches): TrackQualityReport { throw IllegalStateException("callback-marker") }
        } }
        engine.start()
        val worker = RipEngine::class.java.getDeclaredField("thread").apply { isAccessible=true }.get(engine) as Thread
        worker.join(5000); assertFalse(worker.isAlive)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("0:1"),events)
        assertTrue(directory.listFiles()!!.isEmpty()); directory.delete()
    }

    @Test fun uncertainReaderIsRealTrackFailureAndNeverPublished() {
        val directory = Files.createTempDirectory("secure-worker").toFile()
        val toc = Toc.parse(byteArrayOf(0,18,1,1,0,0,1,0,0,0,0,10,0,0,-86,0,0,0,0,26))
        val events = mutableListOf<String>()
        val drive = object : Drive(null) {
            override fun requestSpeed(speedX: Int) = SpeedSetResult.Accepted
        }
        val listener = object : RipEngine.Listener {
            override fun onTrackStart(index: Int, total: Int) {}
            override fun onTrackProgress(index: Int, trackPercent: Int, totalPercent: Int) {}
            override fun onTrackDone(index: Int, outFile: java.io.File?, ok: Boolean, error: String?) {
                events.add("track:$ok")
            }
            override fun onAllDone(okCount: Int, failCount: Int) { events.add("all:$okCount:$failCount") }
        }
        val engine = RipEngine(drive, toc, null, directory, listener)
        val setter = engine.javaClass.methods.firstOrNull { it.name == "setSecureReaderFactory" }
        assertNotNull("Rip worker has no replaceable native reader hookup", setter)
        val factory: (Int, Int) -> SecureTrackReader = { _, _ ->
            object : SecureTrackReader {
                override fun cancel() {}
                override fun extract(begin: Int, end: Int, output: WriterPcmBatches): TrackQualityReport {
                    assertEquals("cd-rip", Thread.currentThread().name)
                    return TrackQualityReport(2, 0, 0, 0, 1)
                }
            }
        }
        setter!!.invoke(engine, factory)
        engine.setSecurePreflight { null } // Controlled first-party reader contract.
        engine.start()
        val worker = RipEngine::class.java.getDeclaredField("thread").apply { isAccessible = true }.get(engine) as Thread
        worker.join(5000)
        assertFalse(worker.isAlive)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue(events.contains("track:false"))
        assertTrue(events.contains("all:0:1"))
        assertTrue("Rejected extraction must retain its actual quality diagnostics",
            org.robolectric.shadows.ShadowLog.getLogsForTag("Open2352.RipEngine").any {
                it.msg.contains("quality=2, termination=0, reads=0, recoveries=0, reason=1")
            })
        assertTrue(directory.listFiles()!!.isEmpty())
        directory.delete()
    }
}
