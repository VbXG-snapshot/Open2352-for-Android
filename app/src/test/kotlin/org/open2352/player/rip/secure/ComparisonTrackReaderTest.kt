package org.open2352.player.rip.secure

import org.junit.Assert.*
import org.junit.Test
import org.open2352.player.scsi.*

/** Controlled backend only: the comparison, deadlines, boundary and writer batching are real. */
class ComparisonTrackReaderTest {
    private fun reader(drive: Drive, generation: () -> Long = { 7L }, clock: () -> Long = { 100L }): SecureTrackReader {
        val type = runCatching { Class.forName("org.open2352.player.rip.secure.LegacyComparisonFixture") }.getOrNull()
        assertNotNull("Missing bounded repeated-read comparison reader", type)
        return type!!.getConstructor(Drive::class.java, java.lang.Long.TYPE, Function0::class.java, Function0::class.java)
            .newInstance(drive, 7L, generation, clock) as SecureTrackReader
    }
    private fun pcm(lba: Int, sectors: Int) = ByteArray(sectors * 2352) { ((lba * 2352 + it) * 31).toByte() }

    @Test fun unequalPairReportsEveryDistinctSectorWithoutCorrectionClaims() {
        var reads = 0
        val report = reader(object : Drive(null) {
            override fun readCdOnce(lba: Int, sectors: Int, timeoutMs: Int): ByteArray = pcm(lba, sectors).also {
                if (++reads == 2) for (offset in listOf(0, 3, 2352, 37631)) it[offset] = (it[offset].toInt() xor 1).toByte()
            }
        }).extract(10, 26, WriterPcmBatches(10, 26) { fail("Unequal PCM must not be published") })
        val getter = report.javaClass.methods.firstOrNull { it.name == "getAudioErrors" }
        assertNotNull("Quality report must preserve actual discrepancy locations", getter)
        val evidence = getter!!.invoke(report)
        assertEquals(setOf(10, 11, 25), evidence.javaClass.getMethod("getObservedLbas").invoke(evidence))
        assertEquals(emptySet<Int>(), evidence.javaClass.getMethod("getCorrectedLbas").invoke(evidence))
        assertEquals(2, reads)
    }

    @Test fun matchedUnknownCacheComparesEveryBlockAndPreservesWriterBytes() {
        val calls = mutableListOf<Pair<Int,Int>>()
        val writes = mutableListOf<ByteArray>()
        val drive = object : Drive(null) {
            override fun readCdOnce(lba: Int, sectors: Int, timeoutMs: Int): ByteArray {
                calls.add(lba to sectors); assertTrue(timeoutMs in 1..30000); return pcm(lba, sectors)
            }
        }
        val report = reader(drive).extract(10, 29, WriterPcmBatches(10, 29) { writes.add(it) })
        assertEquals(listOf(10 to 16, 10 to 16, 26 to 3, 26 to 3), calls)
        assertEquals(5, report.quality); assertEquals(0, report.termination); assertEquals(4, report.reads)
        assertEquals(listOf(37632, 7056), writes.map { it.size })
        assertArrayEquals(pcm(10, 19), writes.fold(byteArrayOf()) { a, b -> a + b })
        assertFalse(report.mayPublish(false)); assertFalse(report.mayPublish(true))
    }

    @Test fun mismatchedStereoByteNeverWritesAndDoesNotRetry() {
        for (offset in listOf(0, 1, 2, 3, 37631)) {
            var reads = 0; var writes = 0
            val report = reader(object : Drive(null) {
                override fun readCdOnce(lba: Int, sectors: Int, timeoutMs: Int): ByteArray = pcm(lba, sectors).also {
                    if (++reads == 2) it[offset] = (it[offset].toInt() xor 1).toByte()
                }
            }).extract(10, 26, WriterPcmBatches(10, 26) { writes++ })
            assertNotEquals(5, report.quality); assertEquals(2, reads); assertEquals(0, writes)
        }
    }

    @Test fun reusedBackendArrayCannotCompareAgainstItsMutatedSelf() {
        val shared = pcm(10, 16)
        var calls = 0; var writes = 0
        val report = reader(object : Drive(null) {
            override fun readCdOnce(lba: Int, sectors: Int, timeoutMs: Int): ByteArray {
                if (++calls == 2) shared[2] = (shared[2].toInt() xor 1).toByte()
                return shared
            }
        }).extract(10, 26, WriterPcmBatches(10, 26) { writes++ })
        assertEquals(2, calls)
        assertEquals("Aliased observations must not append", 0, writes)
        assertFalse(report.allCompared)
        assertFalse(report.mayPublish(ExtractionMode.ComparisonUnverified))
    }

    @Test fun appendCrossingPairDeadlineRejectsAlreadyStagedFullBatch() = stagingDeadline(16)
    @Test fun finishCrossingLastPairDeadlineRejectsShortBatch() = stagingDeadline(19)

    private fun stagingDeadline(sectors: Int) {
        var now = 100L; var calls = 0; var writes = 0
        val r = reader(object : Drive(null) {
            override fun readCdOnce(lba: Int, sectors: Int, timeoutMs: Int): ByteArray {
                calls++; now += 5_000L; return pcm(lba, sectors)
            }
        }, clock = { now })
        val report = r.extract(10, 10 + sectors, WriterPcmBatches(10, 10 + sectors) {
            writes++
            // Last pair began at 100ms (full) or 10100ms (short). Exactly its
            // original deadline, not 30s newly granted after the observations.
            if (writes == if (sectors == 16) 1 else 2) now += 20_000L
        })
        assertEquals(if (sectors == 16) 2 else 4, calls)
        assertEquals(if (sectors == 16) 1 else 2, writes)
        assertTrue(now < 1_800_100L)
        assertEquals("Staging exhausted the existing pair deadline", 18, report.termination)
        assertFalse(report.allCompared)
        assertFalse(report.mayPublish(ExtractionMode.ComparisonUnverified))
    }

    @Test fun shortReadAndIoAndMediaErrorsCannotFinish() {
        for (fault in listOf<ScsiFault?>(null, ScsiFault.TRANSPORT, ScsiFault.REMOVED, ScsiFault.COMMAND)) {
            var calls = 0; var writes = 0
            val r = reader(object : Drive(null) {
                override fun readCdOnce(lba: Int, sectors: Int, timeoutMs: Int): ByteArray {
                    calls++
                    if (fault == null) return ByteArray(2351)
                    throw ScsiException("controlled", -1, null, null, -1, -1, fault)
                }
            })
            val outcome = runCatching { r.extract(10, 26, WriterPcmBatches(10, 26) { writes++ }) }
            assertTrue(outcome.isFailure || outcome.getOrThrow().quality != 5)
            assertEquals(1, calls); assertEquals(0, writes)
        }
    }

    @Test fun cancellationDuringSecondReadRejectsEvenIdenticalBytes() {
        var calls = 0; var writes = 0
        lateinit var r: SecureTrackReader
        r = reader(object : Drive(null) {
            override fun readCdOnce(lba: Int, sectors: Int, timeoutMs: Int): ByteArray {
                if (++calls == 2) r.cancel()
                return pcm(lba, sectors)
            }
        })
        val report = r.extract(10, 26, WriterPcmBatches(10, 26) { writes++ })
        assertEquals(4, report.quality); assertEquals(2, calls); assertEquals(0, writes)
    }

    @Test fun generationChangeDuringReadAndBeforeFinishCannotSucceed() {
        for (duringWrite in listOf(false, true)) {
            var generation = 7L; var calls = 0
            val r = reader(object : Drive(null) {
                override fun readCdOnce(lba: Int, sectors: Int, timeoutMs: Int): ByteArray {
                    calls++; if (!duringWrite) generation++
                    return pcm(lba, sectors)
                }
            }, { generation })
            val report = r.extract(10, 26, WriterPcmBatches(10, 26) { generation++ })
            assertNotEquals(5, report.quality); assertEquals(if (duringWrite) 2 else 1, calls)
        }
    }

    @Test fun sharedPairDeadlineCannotResetForSecondObservation() {
        var now = 100L; var calls = 0; var writes = 0
        val r = reader(object : Drive(null) {
            override fun readCdOnce(lba: Int, sectors: Int, timeoutMs: Int): ByteArray {
                calls++; now += 20000L; return pcm(lba, sectors)
            }
        }, clock = { now })
        val report = r.extract(10, 26, WriterPcmBatches(10, 26) { writes++ })
        assertNotEquals(5, report.quality); assertEquals(2, calls); assertEquals(0, writes)
    }

    @Test fun trackDeadlineIsNotResetBySuccessfulPairs() {
        var now = 100L; var calls = 0
        val r = reader(object : Drive(null) {
            override fun readCdOnce(lba: Int, sectors: Int, timeoutMs: Int): ByteArray {
                calls++; now += 10000L; return pcm(lba, sectors)
            }
        }, clock = { now })
        val report = r.extract(10, 1610, WriterPcmBatches(10, 1610) {})
        assertNotEquals(5, report.quality)
        assertEquals(180, calls) // 30min / 10s; no remaining block is attempted.
    }

    @Test fun cancelledBeforeStartHasZeroReads() {
        var calls = 0
        val r = reader(object : Drive(null) {
            override fun readCdOnce(lba: Int, sectors: Int, timeoutMs: Int): ByteArray { calls++; return pcm(lba, sectors) }
        })
        r.cancel()
        assertEquals(4, r.extract(10, 26, WriterPcmBatches(10, 26) { fail("write") }).quality)
        assertEquals(0, calls)
    }
}
