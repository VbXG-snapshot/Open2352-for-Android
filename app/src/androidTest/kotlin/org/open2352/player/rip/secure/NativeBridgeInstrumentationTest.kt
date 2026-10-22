package org.open2352.player.rip.secure

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import java.lang.ref.ReferenceQueue
import java.lang.ref.WeakReference
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.open2352.player.scsi.Drive

/** Real Android shared-library loading; no optical device or USB connection required. */
class NativeBridgeInstrumentationTest : Instrumentation() {
    private var selectedTest: String? = null

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        selectedTest = arguments?.getString("test")
        start()
    }

    override fun onStart() {
        val tests = arrayOf(
            "testVersionedExtractionPolicyAndCompactPlanes",
            "testNativeReaderTransientConflictAndInterruptedEvidence",
            "testRealLoadAndUnknownCacheRefusesStrictPublication",
            "testQualifiedEvaluationTransportFailsClosed",
            "testPlaybackContinuityResetAndBoundedFailure",
            "testPlaybackFaultsAndInflightCancel",
            "testCallbackReferencesAreNotRetainedAfterWorkerCleanup",
            "testGcOracleDoesNotKeepUnretainedCallbackAlive",
            "testGcOracleRejectsStronglyRetainedCallback"
        )
        val count = tests.count { selectedTest == null || selectedTest == it }
        val result = Bundle()
        var passed = 0
        try {
            if (count == 0) throw AssertionError("Unknown test: $selectedTest")
            for (test in tests) {
                if (selectedTest != null && selectedTest != test) continue
                val status = Bundle().apply {
                    putString("class", this@NativeBridgeInstrumentationTest.javaClass.name)
                    putString("test", test)
                    putInt("numtests", count)
                    putInt("current", passed + 1)
                    putInt("pid", android.os.Process.myPid())
                }
                sendStatus(1, status)
                try {
                    javaClass.getMethod(test).invoke(this)
                } catch (failure: InvocationTargetException) {
                    status.putString("stack", android.util.Log.getStackTraceString(failure.cause))
                    sendStatus(-2, status)
                    throw failure.cause ?: failure
                }
                passed++
                sendStatus(0, status)
            }
            result.putString("summary", "JNI tests passed: $passed/$count")
            result.putInt("passed", passed)
            result.putInt("failed", 0)
            result.putString("runtime", "SDK=${android.os.Build.VERSION.SDK_INT}, process64=" +
                if (android.os.Build.VERSION.SDK_INT >= 23) android.os.Process.is64Bit().toString()
                else "unavailable-before-23")
            finish(Activity.RESULT_OK, result)
        } catch (failure: Throwable) {
            result.putInt("passed", passed)
            result.putInt("failed", 1)
            result.putString("summary", android.util.Log.getStackTraceString(failure))
            finish(Activity.RESULT_CANCELED, result)
        }
    }

    fun testVersionedExtractionPolicyAndCompactPlanes() {
        for (policy in 0..1) {
            val handle = NativeBridge.create()
            val backend = ExtractionBackend()
            try {
                val value = NativeBridge.extractV2(handle, backend, 10, 26, 0, 100,
                    7, 2, policy, false, longArrayOf(0, 0, 0, 7), LongArray(8))
                val fields = value[0] as LongArray
                val bitmap = value[1] as ByteArray
                assertEquals(17, fields.size.toLong())
                assertEquals(2, fields[0])
                assertEquals(policy.toLong(), fields[1])
                assertEquals(8, bitmap.size.toLong())
                assertEquals(if (policy == 0) 5 else 2, fields[2])
                assertTrue(if (policy == 0) backend.reads.calls >= 2 else backend.reads.calls == 0)
                assertEquals(if (policy == 0) 16 * 2352L else 0, backend.bytes.toLong())
                for (bit in bitmap) assertEquals(0, bit.toLong())
                for (invalid in intArrayOf(-1, 2)) {
                    var rejected = false
                    try {
                        NativeBridge.extractV2(handle, backend, 10, 26, 0, 100,
                            7, 2, invalid, false, longArrayOf(0, 0, 0, 7), LongArray(8))
                    } catch (_: IllegalStateException) { rejected = true }
                    assertTrue(rejected)
                }
            } finally { NativeBridge.destroy(handle) }
        }
    }

    fun testNativeReaderTransientConflictAndInterruptedEvidence() {
        for (scenario in 0..3) {
            val drive = object : Drive(null) {
                var calls = 0
                override fun readCdOnce(lba: Int, sectors: Int, timeoutMs: Int): ByteArray {
                    calls++
                    val pcm = ByteArray(sectors * 2352) { i ->
                        val position = lba.toLong() * 2352 + i
                        ((position * 1103515245L + (position ushr 8) * 12345L) ushr 17).toByte()
                    }
                    // Corrupt one target sector on the second observation; later reads recover it.
                    if ((calls == 2 || (scenario == 2 && calls >= 2)) && lba <= 12 && lba + sectors > 12) {
                        val start = (12 - lba) * 2352
                        for (i in start until start + 2352)
                            pcm[i] = (pcm[i].toInt() xor if (scenario == 2) calls else 127).toByte()
                    }
                    return pcm
                }
            }
            val reader = NativeTrackReader(drive, 7L, { 7L },
                ExtractionMode.SafeLocalConsistency, 0, 100, null,
                PublicationPolicy.AllowLocalConsistency, null)
            var written = 0
            val marker = IllegalArgumentException("later encoder callback")
            val end = if (scenario == 3) 29 else 26
            val sink = WriterPcmBatches(10, end) { pcm ->
                if (scenario == 1 || (scenario == 3 && pcm.size == 3 * 2352)) throw marker
                written += pcm.size
            }
            if (scenario == 1 || scenario == 3) {
                try {
                    reader.extract(10, end, sink)
                    throw AssertionError("Expected callback exception")
                } catch (expected: RuntimeException) { assertTrue(expected === marker) }
                assertTrue(reader.interruptedEvidence().observedLbas.contains(12))
                assertTrue(reader.interruptedEvidence().correctedLbas.isEmpty())
                assertEquals(0, reader.interruptedEvidence().correctedCountForPublication(false).toLong())
                assertEquals(if (scenario == 3) 16 * 2352L else 0, written.toLong())
            } else {
                val report = reader.extract(10, 26, sink)
                assertTrue(report.audioErrors.observedLbas.contains(12))
                assertEquals(if (scenario == 0) 16 * 2352L else 0, written.toLong())
                assertTrue(report.mayPublish(PublicationPolicy.AllowLocalConsistency) == (scenario == 0))
                assertEquals(0, report.audioErrors.correctedCountForPublication(false).toLong())
            }
        }
    }

    class PcmBackend : NativeCallbackContract {
        var calls = 0
        val phases = ArrayList<Int>()
        private var announcedPhase = -1
        var failure = 0
        var malformed = false
        var exception: RuntimeException? = null
        var entered: CountDownLatch? = null
        var resume: CountDownLatch? = null

        override fun setReadPhase(pass: Int) {
            if (pass < 0 || announcedPhase != -1) throw AssertionError("Invalid or unconsumed phase")
            announcedPhase = pass
        }

        override fun readOnce(lba: Int, sectors: Int, deadline: Long, cap: Long): ByteArray? {
            if (announcedPhase < 0) throw AssertionError("Read without JNI phase delivery")
            phases.add(announcedPhase)
            announcedPhase = -1
            calls++
            entered?.let { latch ->
                latch.countDown()
                try {
                    if (!resume!!.await(5, TimeUnit.SECONDS)) throw AssertionError("callback wait")
                } catch (interrupted: InterruptedException) { throw AssertionError(interrupted) }
            }
            exception?.let { throw it }
            if (malformed) return ByteArray(1)
            if (failure != 0) return null
            return ByteArray(sectors * 2352) { i ->
                val position = lba.toLong() * 2352 + i
                ((position * 1103515245L + (position ushr 8) * 12345L) ushr 17).toByte()
            }
        }

        override fun errorCode(): Int = failure
        override fun append(begin: Int, pcm: ByteArray) {
            throw AssertionError("Playback must not use extraction sink")
        }
    }

    fun testPlaybackContinuityResetAndBoundedFailure() {
        val bridge = Class.forName("org.open2352.player.rip.secure.NativeBridge")
        val instance = bridge.getField("INSTANCE").get(null)
        val handle = bridge.getMethod("createPlayback", Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType, Long::class.javaPrimitiveType).invoke(instance, 0, 160, 1L) as Long
        val read = bridge.getMethod("readPlayback", Long::class.javaPrimitiveType, Any::class.java,
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
            Long::class.javaPrimitiveType)
        val backend = PcmBackend()
        try {
            for (lba in intArrayOf(16, 32)) {
                val result = read.invoke(instance, handle, backend, lba, 16, 75,
                    System.nanoTime() / 1_000_000 + 1000) as Array<*>
                assertEquals(0, (result[0] as LongArray)[0])
                val expectedBackend = PcmBackend()
                expectedBackend.setReadPhase(0)
                val expected = expectedBackend.readOnce(lba, 16, 0, 0)
                assertTrue(java.util.Arrays.equals(expected, result[1] as ByteArray))
            }
            assertTrue(backend.phases == listOf(0, 0))
            bridge.getMethod("resetPlayback", Long::class.javaPrimitiveType).invoke(instance, handle)
            backend.failure = 7
            var before = backend.calls
            val result = read.invoke(instance, handle, backend, 80, 16, 75,
                System.nanoTime() / 1_000_000 + 1000) as Array<*>
            assertEquals(7, (result[0] as LongArray)[0])
            assertEquals(2, (result[0] as LongArray)[1])
            assertEquals(3, (backend.calls - before).toLong())
            assertTrue(backend.phases.subList(before, backend.phases.size) == listOf(0, 1, 2))
            assertEquals(0, (result[1] as ByteArray).size.toLong())
            before = backend.calls
            read.invoke(instance, handle, backend, 80, 16, 75, System.nanoTime() / 1_000_000 + 1000)
            assertEquals(before.toLong(), backend.calls.toLong())
        } finally { bridge.getMethod("destroy", Long::class.javaPrimitiveType).invoke(instance, handle) }
    }

    fun testPlaybackFaultsAndInflightCancel() {
        val bridge = Class.forName("org.open2352.player.rip.secure.NativeBridge")
        val instance = bridge.getField("INSTANCE").get(null)
        val create = bridge.getMethod("createPlayback", Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType, Long::class.javaPrimitiveType)
        val read = bridge.getMethod("readPlayback", Long::class.javaPrimitiveType, Any::class.java,
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
            Long::class.javaPrimitiveType)
        val destroy = bridge.getMethod("destroy", Long::class.javaPrimitiveType)
        for (fault in intArrayOf(8, 10, 11, 17, 18)) {
            val handle = create.invoke(instance, 0, 160, 1L) as Long
            val backend = PcmBackend().apply {
                failure = if (fault == 18) 0 else fault
                malformed = fault == 18
            }
            try {
                val result = read.invoke(instance, handle, backend, 16, 16, 75,
                    System.nanoTime() / 1_000_000 + 1000) as Array<*>
                assertEquals(fault.toLong(), (result[0] as LongArray)[0])
                assertEquals(1, backend.calls.toLong())
                assertTrue(backend.phases == listOf(0))
                assertEquals(0, (result[1] as ByteArray).size.toLong())
            } finally { destroy.invoke(instance, handle) }
        }
        val handle = create.invoke(instance, 0, 160, 1L) as Long
        try {
            val backend = PcmBackend()
            val marker = IllegalArgumentException("JNI-callback-marker")
            backend.exception = marker
            try {
                read.invoke(instance, handle, backend, 16, 16, 75, System.nanoTime() / 1_000_000 + 1000)
                throw AssertionError("exception swallowed")
            } catch (expected: InvocationTargetException) { assertTrue(expected.cause === marker) }
        } finally { destroy.invoke(instance, handle) }
        val inflight = create.invoke(instance, 0, 160, 1L) as Long
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val backend = PcmBackend().apply { this.entered = entered; this.resume = resume }
        val output = AtomicReference<Array<*>>()
        val error = AtomicReference<Throwable>()
        val worker = Thread {
            try {
                output.set(read.invoke(instance, inflight, backend, 16, 16, 75,
                    System.nanoTime() / 1_000_000 + 1000) as Array<*>)
            } catch (failure: Throwable) { error.set(failure) }
        }
        worker.start()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            bridge.getMethod("cancel", Long::class.javaPrimitiveType).invoke(instance, inflight)
            assertTrue(worker.isAlive)
            resume.countDown()
            worker.join(5000)
            assertTrue(!worker.isAlive)
            assertTrue(error.get() == null)
            assertEquals(12, (output.get()[0] as LongArray)[0])
            assertEquals(0, (output.get()[1] as ByteArray).size.toLong())
            assertEquals(1, backend.calls.toLong())
        } finally {
            resume.countDown()
            worker.join(5000)
            if (worker.isAlive) throw AssertionError("Worker still owns native handle; destruction forbidden")
            destroy.invoke(instance, inflight)
        }
    }

    fun testGcOracleDoesNotKeepUnretainedCallbackAlive() {
        val queue = ReferenceQueue<PcmBackend>()
        assertCollected(callbackProbe(queue, false), queue)
    }

    fun testGcOracleRejectsStronglyRetainedCallback() {
        val queue = ReferenceQueue<PcmBackend>()
        val reference = callbackProbe(queue, true)
        var rejected = false
        try { assertCollected(reference, queue) }
        catch (expected: AssertionError) {
            if (expected.message != "Callback not collected after bounded GC probe") throw expected
            rejected = true
        } finally { retainedControl = null }
        assertTrue(rejected)
        assertCollected(reference, queue)
    }

    private fun completedCallback(throwsException: Boolean, queue: ReferenceQueue<PcmBackend>): WeakReference<PcmBackend> {
        val bridge = Class.forName("org.open2352.player.rip.secure.NativeBridge")
        val instance = bridge.getField("INSTANCE").get(null)
        val handle = bridge.getMethod("createPlayback", Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType, Long::class.javaPrimitiveType).invoke(instance, 0, 160, 1L) as Long
        val callback = PcmBackend()
        if (throwsException) callback.exception = IllegalStateException("reference-cleanup-marker")
        val reference = WeakReference(callback, queue)
        try {
            try {
                val output = bridge.getMethod("readPlayback", Long::class.javaPrimitiveType, Any::class.java,
                    Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                    Long::class.javaPrimitiveType).invoke(instance, handle, callback, 16, 16, 75,
                    System.nanoTime() / 1_000_000 + 1000) as Array<*>
                assertTrue(!throwsException)
                assertEquals(0, (output[0] as LongArray)[0])
            } catch (expected: InvocationTargetException) {
                assertTrue(throwsException && expected.cause === callback.exception)
            }
        } finally { bridge.getMethod("destroy", Long::class.javaPrimitiveType).invoke(instance, handle) }
        return reference
    }

    fun testCallbackReferencesAreNotRetainedAfterWorkerCleanup() {
        for (exception in booleanArrayOf(false, true)) {
            val queue = ReferenceQueue<PcmBackend>()
            assertCollected(completedCallback(exception, queue), queue)
        }
    }

    class ExtractionBackend : NativeCallbackContract {
        val reads = PcmBackend()
        var bytes = 0
        override fun setReadPhase(pass: Int) = reads.setReadPhase(pass)
        override fun readOnce(lba: Int, sectors: Int, deadline: Long, cap: Long): ByteArray? =
            reads.readOnce(lba, sectors, deadline, cap)
        override fun errorCode(): Int = reads.errorCode()
        override fun append(begin: Int, pcm: ByteArray) { bytes += pcm.size }
    }

    fun testQualifiedEvaluationTransportFailsClosed() {
        val bridge = Class.forName("org.open2352.player.rip.secure.NativeBridge")
        val instance = bridge.getField("INSTANCE").get(null)
        val extract = bridge.getMethod("extract", Long::class.javaPrimitiveType, NativeCallbackContract::class.java,
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType, Long::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
            LongArray::class.java, LongArray::class.java)
        val identity = longArrayOf(11, 22, 33, 7)
        val records = arrayOf(longArrayOf(), longArrayOf(11,22,33,7,0,0,0,0), longArrayOf(11,22,33,6,2,99,0,0),
            longArrayOf(11,22,34,7,2,99,0,0), longArrayOf(11,22,33,7,2,0,0,0), longArrayOf(11,22,33,7,3,99,4096,1),
            longArrayOf(11,22,33,7,99,99,0,0), longArrayOf(11,22,33,7,2,99,0,0))
        for (i in records.indices) {
            val handle = bridge.getMethod("create").invoke(instance) as Long
            val backend = ExtractionBackend()
            try {
                val result = extract.invoke(instance, handle, backend, 16, 32, 0, 160, 7L, false,
                    identity, records[i]) as LongArray
                if (i < records.lastIndex) {
                    assertEquals(2, result[0]); assertEquals(1, result[4])
                    assertEquals(0, backend.reads.calls.toLong()); assertEquals(0, backend.bytes.toLong())
                } else {
                    assertEquals(1, result[0]); assertTrue(backend.reads.calls >= 2)
                    assertEquals(16 * 2352L, backend.bytes.toLong())
                }
            } finally { bridge.getMethod("destroy", Long::class.javaPrimitiveType).invoke(instance, handle) }
        }
    }

    fun testRealLoadAndUnknownCacheRefusesStrictPublication() {
        val bridge = Class.forName("org.open2352.player.rip.secure.NativeBridge")
        val instance = bridge.getField("INSTANCE").get(null)
        val handle = bridge.getMethod("create").invoke(instance) as Long
        assertTrue(handle != 0L)
        try {
            var result = bridge.getMethod("strictUnknown", Long::class.javaPrimitiveType,
                Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).invoke(instance, handle, 10, 26) as LongArray
            assertEquals(2, result[0]) // Quality::Uncertain
            assertEquals(1, result[4]) // CacheIndependenceUnknown
            assertEquals(0, result[2]) // no target reads can establish trusted cache evidence
            bridge.getMethod("cancel", Long::class.javaPrimitiveType).invoke(instance, handle)
            result = bridge.getMethod("strictUnknown", Long::class.javaPrimitiveType,
                Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).invoke(instance, handle, 10, 26) as LongArray
            assertEquals(4, result[0]) // Quality::Cancelled
        } finally { bridge.getMethod("destroy", Long::class.javaPrimitiveType).invoke(instance, handle) }
    }

    companion object {
        private var retainedControl: PcmBackend? = null
        private fun assertTrue(value: Boolean) { if (!value) throw AssertionError() }
        private fun assertEquals(expected: Long, actual: Long) {
            if (expected != actual) throw AssertionError("expected $expected actual $actual")
        }
        private fun callbackProbe(queue: ReferenceQueue<PcmBackend>, retain: Boolean): WeakReference<PcmBackend> {
            val callback = PcmBackend()
            if (retain) retainedControl = callback
            return WeakReference(callback, queue)
        }
        private fun assertCollected(reference: WeakReference<PcmBackend>, queue: ReferenceQueue<PcmBackend>) {
            // Never call get() before GC: ART may keep that temporary referent in a stack root.
            for (attempt in 0 until 20) {
                System.gc()
                System.runFinalization()
                val pressure = Array(8) { ByteArray(128 * 1024) }
                if (queue.poll() === reference) {
                    assertTrue(reference.get() == null)
                    return
                }
            }
            throw AssertionError("Callback not collected after bounded GC probe")
        }
    }
}
