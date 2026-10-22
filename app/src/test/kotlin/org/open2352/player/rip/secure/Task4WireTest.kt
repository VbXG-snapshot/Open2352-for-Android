// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.secure

import org.junit.Assert.*
import org.junit.Test

class Task4WireTest {
    private fun decode(wire: LongArray, bits: ByteArray): TrackQualityReport {
        val type = Class.forName("org.open2352.player.rip.secure.ExtractionWire")
        return type.getMethod("decode", LongArray::class.java, ByteArray::class.java)
            .invoke(null, wire, bits) as TrackQualityReport
    }
    // Protocol 2: version, policy, quality, termination, reads, recoveries, reason,
    // begin, end, allCompared, consistency, basis, unlocalized, probe execution,
    // method, strategy, cache state. Four little-bit-order planes per legal track.
    private fun wire() = longArrayOf(2, 0, 5, 0, 4, 1, -1, 10, 19, 1, 2, 1, 0, 1, 1, 0, 0)
    @Test fun debugCandidateExtensionRejectsMalformedAndPreservesDualSupport() {
        val method = ExtractionWire::class.java.methods.firstOrNull { it.name == "decodeDiagnostics" }
        assertNotNull("bounded debug extension decoder missing", method)
        val values = longArrayOf(1, 1, 7, 10, 2, 0, 1, 1, 3, 1, 3, 1, 1, 1, 0, 0, 0, 0)
        val decoded = method!!.invoke(ExtractionWire, values, 10, 19) as LongArray
        assertArrayEquals(values, decoded)
        values[3] = 18
        assertEquals(10L, decoded[3])
        for (bad in listOf(decoded.copyOf().also { it[0] = 9 },
            decoded.copyOf().also { it[3] = 19 }, decoded.copyOf().also { it[4] = 5 },
            decoded.copyOf().also { it[10] = 9 }, decoded.copyOf().also { it[2] = -1 },
            decoded.copyOf(17))) {
            assertTrue(runCatching { method.invoke(ExtractionWire, bad, 10, 19) }.isFailure)
        }
    }
    @Test fun bitmapDeduplicatesAndCarriesLocalNotQualifiedProvenance() {
        val report = decode(wire(), byteArrayOf(1, 1, 1, 1, 1, 1, 0, 0))
        assertEquals(setOf(10, 18), report.audioErrors.observedLbas)
        assertEquals(setOf(10, 18), report.audioErrors.correctedLbas)
        assertEquals(RecoveryBasis.LocalObservations, report.audioErrors.recoveryBasis)
        assertTrue(report.mayPublish(PublicationPolicy.AllowLocalConsistency))
        assertFalse(report.mayPublish(PublicationPolicy.RequireQualifiedCache))
        assertEquals(0, report.audioErrors.correctedCountForPublication(false))
    }
    @Test fun failureRetainsObservedButNeverAuthorizesPublication() {
        val values = wire().also { it[2] = 2; it[3] = 14; it[9] = 0; it[10] = 0 }
        val report = decode(values, byteArrayOf(1, 0, 0, 0, 0, 0, 0, 0))
        assertEquals(setOf(10), report.audioErrors.observedLbas)
        assertFalse(report.mayPublish(PublicationPolicy.AllowLocalConsistency))
        assertEquals(0, report.audioErrors.correctedCountForPublication(false))
    }
    @Test fun rejectsUnknownVersionIdsRangePaddingSubsetAndMissingBasis() {
        for ((index, bad) in listOf(0 to 1L, 1 to 2L, 2 to 6L, 9 to 2L, 10 to 3L, 11 to 3L, 13 to 5L, 15 to 4L, 16 to 4L)) {
            assertTrue("field $index", runCatching { decode(wire().also { it[index] = bad }, ByteArray(8)) }.isFailure)
        }
        for (bits in listOf(ByteArray(7), byteArrayOf(0, 2, 0, 0, 0, 0, 0, 0),
                byteArrayOf(0, 0, 1, 0, 0, 0, 0, 0), byteArrayOf(1, 0, 1, 0, 0, 0, 0, 0))) {
            assertTrue(runCatching { decode(wire(), bits) }.isFailure)
        }
    }
    @Test fun comparisonAliasUsesOneInjectedEngineAndPreservesCancellationAndBatches() {
        var calls = 0; var cancelled = false
        val writes = mutableListOf<Int>()
        val reader = ComparisonTrackReader(org.open2352.player.scsi.Drive(null), 7, { 7 }, factory =
            { _, generation, current, begin, end ->
                assertEquals(7L, generation); assertEquals(7L, current()); assertEquals(10, begin); assertEquals(29, end)
                calls++
                object : SecureTrackReader {
                    override fun cancel() { cancelled = true }
                    override fun extract(begin: Int, end: Int, output: WriterPcmBatches): TrackQualityReport {
                        output.append(begin, ByteArray((end - begin) * 2352)); output.finish()
                        return TrackQualityReport(5, 0, 4, 0, -1, true)
                    }
                }
            })
        reader.cancel()
        val report = reader.extract(10, 29, WriterPcmBatches(10, 29) { writes.add(it.size) })
        assertTrue(cancelled); assertEquals(1, calls)
        assertEquals(listOf(37632, 7056), writes)
        assertTrue(report.mayPublish(PublicationPolicy.AllowLocalConsistency))
        assertTrue(runCatching { reader.extract(10, 29, WriterPcmBatches(10, 29) {}) }.isFailure)
    }
    @Test fun finalPartialBatchFailureRetainsDecodedObservedBitmapWithoutCopy() {
        val values = wire().also { it[8] = 29 }
        val report = decode(values, byteArrayOf(4, 0, 0, 4, 0, 0, 4, 0, 0, 0, 0, 0))
        val marker = IllegalArgumentException("final partial writer")
        val writes = mutableListOf<Int>()
        val output = WriterPcmBatches(10, 29) {
            writes.add(it.size)
            if (it.size == 3 * 2352) throw marker
        }
        output.append(10, ByteArray(19 * 2352))
        // Exercise the same decoded-report finalization boundary used by NativeTrackReader,
        // without loading Android JNI in the host JVM.
        val type = Class.forName("org.open2352.player.rip.secure.TrackOutputFinalization")
        val finalization = type.getDeclaredConstructor().newInstance()
        val thrown = runCatching {
            type.getMethod("finish", TrackQualityReport::class.java, WriterPcmBatches::class.java, Boolean::class.javaPrimitiveType)
                .invoke(finalization, report, output, true)
        }.exceptionOrNull()
        assertSame(marker, (thrown as java.lang.reflect.InvocationTargetException).cause)
        val evidence = type.getMethod("getInterrupted").invoke(finalization) as AudioErrorEvidence
        assertSame(report.audioErrors.observedLbas, evidence.observedLbas)
        assertEquals(setOf(12), evidence.observedLbas)
        assertTrue(evidence.correctedLbas.isEmpty())
        assertEquals(0, evidence.correctedCountForPublication(false))
        assertEquals(listOf(16 * 2352, 3 * 2352), writes)
        val successful = type.getDeclaredConstructor().newInstance()
        val sink = WriterPcmBatches(10, 29) {}
        sink.append(10, ByteArray(19 * 2352))
        type.getMethod("finish", TrackQualityReport::class.java, WriterPcmBatches::class.java, Boolean::class.javaPrimitiveType)
            .invoke(successful, report, sink, true)
        assertTrue((type.getMethod("getInterrupted").invoke(successful) as AudioErrorEvidence).observedLbas.isEmpty())
    }
    @Test fun comparisonAliasRetainsDelegateEvidenceOnFailure() {
        val marker = IllegalArgumentException("delegate extraction")
        val evidence = AudioErrorEvidence(listOf(12))
        val reader = ComparisonTrackReader(org.open2352.player.scsi.Drive(null), 7, { 7 }, factory = { _, _, _, _, _ ->
            object : SecureTrackReader {
                override fun cancel() {}
                override fun interruptedEvidence() = evidence
                override fun extract(begin: Int, end: Int, output: WriterPcmBatches): TrackQualityReport = throw marker
            }
        })
        assertSame(marker, runCatching { reader.extract(10, 29, WriterPcmBatches(10, 29) {}) }.exceptionOrNull())
        assertSame(evidence, reader.interruptedEvidence())
        assertTrue(reader.interruptedEvidence().correctedLbas.isEmpty())
    }
    @Test fun comparisonAliasSuppressesHandoffFailureWithoutMaskingOriginal() {
        val marker = IllegalArgumentException("delegate extraction")
        val handoff = IllegalStateException("evidence handoff")
        val reader = ComparisonTrackReader(org.open2352.player.scsi.Drive(null), 7, { 7 }, factory = { _, _, _, _, _ ->
            object : SecureTrackReader {
                override fun cancel() {}
                override fun interruptedEvidence(): AudioErrorEvidence = throw handoff
                override fun extract(begin: Int, end: Int, output: WriterPcmBatches): TrackQualityReport = throw marker
            }
        })
        assertSame(marker, runCatching { reader.extract(10, 29, WriterPcmBatches(10, 29) {}) }.exceptionOrNull())
        assertArrayEquals(arrayOf(handoff), marker.suppressed)
    }
    @Test fun completedUnknownProbeAllowsDefaultButNotExplicitStrict() {
        val identity = longArrayOf(0, 2, 3, 7)
        val binding = CacheEvaluationBinding(identity, CacheEvaluationSnapshot(LongArray(8)),
            LocalCacheProbeResult(CacheAssessment(ProbeExecution.Completed, 1,
                CacheSessionIdentity(0, 2, 3, 7)), emptyList(), emptyList(), null))
        assertNull(binding.preflight(7, PublicationPolicy.AllowLocalConsistency))
        assertNotNull(binding.preflight(7, PublicationPolicy.RequireQualifiedCache))
        assertEquals(ExtractionMode.ComparisonUnverified, ExtractionMode.fromWire(2))
        assertTrue(runCatching { ExtractionMode.fromWire(99) }.isFailure)
    }
    @Test fun mixedPositionBasisSurvivesDecodeAndProbeReplacement() {
        val values = wire().also { it[16] = 3 }
        val report = decode(values, byteArrayOf(1, 1, 1, 1, 1, 0, 0, 1))
        assertEquals(setOf(10), report.audioErrors.javaClass.getMethod("getLocalResolvedLbas").invoke(report.audioErrors))
        assertEquals(setOf(18), report.audioErrors.javaClass.getMethod("getQualifiedResolvedLbas").invoke(report.audioErrors))
        assertEquals(3, report.javaClass.getMethod("getExtractionCacheState").invoke(report))
        val replaced = report.copy(cacheAssessment = CacheAssessment(ProbeExecution.Completed, 1))
        assertEquals(3, replaced.javaClass.getMethod("getExtractionCacheState").invoke(replaced))
        val unknown = decode(wire().also { it[10] = 1; it[11] = 0 }, ByteArray(8))
        assertEquals(0, unknown.javaClass.getMethod("getExtractionCacheState").invoke(unknown))
    }
    @Test fun strictPublicationChecksEveryResolvedPosition() {
        val report = TrackQualityReport(1, 0, 4, 1, -1, true,
            AudioErrorEvidence(listOf(10), listOf(10), RecoveryBasis.LocalObservations))
        assertFalse(report.mayPublish(PublicationPolicy.RequireQualifiedCache))
    }
    @Test fun qualifiedEvaluationSurvivesUnknownLocalProbe() {
        val keys = longArrayOf(11, 22, 33, 7)
        val binding = CacheEvaluationBinding(keys, CacheEvaluationSnapshot(longArrayOf(11,22,33,7,2,99,0,0)),
            LocalCacheProbeResult(CacheAssessment(ProbeExecution.Completed, 1), emptyList(), emptyList(), null))
        assertTrue(binding.reportAssessment(7, CacheAssessment()).qualifiedFor(CacheSessionIdentity(11,22,33,7)))
    }
    @Test fun compactSetDoesNotExpandMillionSectorBitmap() {
        val values = wire().also { it[8] = 1_000_010; it[9] = 0; it[10] = 0 }
        val bytes = ByteArray(500_000).also { it[0] = 1 }
        val report = decode(values, bytes)
        assertEquals(1, report.audioErrors.observedLbas.size)
        assertEquals(listOf(10), report.audioErrors.observedLbas.toList())
        assertTrue(runCatching { report.audioErrors.observedLbas as java.util.HashSet<Int> }.isFailure)
    }
}
