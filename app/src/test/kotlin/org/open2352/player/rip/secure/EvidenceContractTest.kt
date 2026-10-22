// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.secure

import org.junit.Assert.*
import org.junit.Test

class EvidenceContractTest {
    @Test fun localConsistencyDoesNotRelaxLegacyStrictMeaning() {
        val local = TrackQualityReport(5, 0, 2, 0, -1, allCompared = true)
        assertTrue(local.mayPublish(PublicationPolicy.AllowLocalConsistency))
        assertFalse(local.mayPublish(PublicationPolicy.RequireQualifiedCache))
        assertFalse(local.mayPublish(false))
        assertTrue(TrackQualityReport(1, 0, 2, 0, -1).mayPublish(PublicationPolicy.RequireQualifiedCache))
        assertEquals(PublicationPolicy.AllowLocalConsistency, TrackQualityReport(5, 0, 2, 0, -1).publicationPolicy)
    }
    @Test fun stableWrongPcmRemainsUnverified() {
        val report = TrackQualityReport(5, 0, 2, 0, -1, allCompared = true)
        assertEquals(LocalConsistency.NoObservedDiscrepancy, report.consistency)
        assertEquals(BitPerfect.UNVERIFIED, report.bitPerfect)
        assertEquals(ExternalVerificationStatus.NOT_PERFORMED, report.externalVerification)
        assertFalse(report.copy(termination = 12).mayPublish(PublicationPolicy.AllowLocalConsistency))
        assertFalse(report.copy(allCompared = false).mayPublish(PublicationPolicy.AllowLocalConsistency))
    }
    @Test fun wireIdsAreStableAndUnknownValuesAreRejected() {
        assertEquals(PublicationPolicy.AllowLocalConsistency, PublicationPolicy.fromWire(0))
        assertEquals(PublicationPolicy.RequireQualifiedCache, PublicationPolicy.fromWire(1))
        for (id in listOf(-1, 2, Int.MAX_VALUE)) {
            try { PublicationPolicy.fromWire(id); fail("unknown policy accepted") } catch (_: IllegalArgumentException) { }
        }
        try { TrackQualityReport(6, 0, 2, 0, -1); fail("unknown quality accepted") } catch (_: IllegalArgumentException) { }
    }
    @Test fun completedTimingAssessmentIsStillUnqualifiedAndSessionBound() {
        val identity = CacheSessionIdentity(1, 2, 3, 4)
        val assessment = CacheAssessment(execution = ProbeExecution.Completed, methodVersion = 1,
            session = identity, clues = CacheClues(matchingPcm = true, timingSamples = 9))
        assertFalse(assessment.qualifiedFor(identity))
        val qualified = assessment.copy(qualification = CacheQualification.EvaluatedNonCaching, qualificationMethodKey = 1)
        assertTrue(qualified.qualifiedFor(identity))
        assertFalse(qualified.qualifiedFor(identity.copy(mediaGeneration = 5)))
        assertFalse(qualified.copy(execution = ProbeExecution.Incomplete).qualifiedFor(identity))
    }
    @Test fun unlocalizedOutputDiscrepanciesBlockNewPolicyPublication() {
        for (quality in listOf(1, 5)) {
            val report = TrackQualityReport(quality, 0, 2, 0, -1, allCompared = true,
                audioErrors = AudioErrorEvidence(unlocalizedDiscrepancies = 1))
            assertEquals(LocalConsistency.Unresolved, report.consistency)
            assertFalse(report.mayPublish(PublicationPolicy.AllowLocalConsistency))
            assertFalse(report.mayPublish(PublicationPolicy.RequireQualifiedCache))
        }
    }
    @Test fun basisLessCorrectedClaimsRemainConstructibleButBlockNewPolicyPublication() {
        val evidence = AudioErrorEvidence(listOf(10), listOf(10))
        assertEquals(setOf(10), evidence.correctedLbas)
        assertEquals(RecoveryBasis.None, evidence.recoveryBasis)
        for (quality in listOf(1, 5)) {
            val report = TrackQualityReport(quality, 0, 2, 1, -1, true, evidence)
            assertEquals(LocalConsistency.Unresolved, report.consistency)
            assertFalse(report.mayPublish(PublicationPolicy.AllowLocalConsistency))
            assertFalse(report.mayPublish(PublicationPolicy.RequireQualifiedCache))
        }
    }
    @Test fun qualifiedEpochBasisSupportsRecoveredNewPolicyResult() {
        val evidence = AudioErrorEvidence(listOf(10), listOf(10), RecoveryBasis.QualifiedEpochs)
        val report = TrackQualityReport(1, 0, 3, 1, -1, true, evidence)
        assertEquals(LocalConsistency.RecoveredByLocalConsensus, report.consistency)
        assertTrue(report.mayPublish(PublicationPolicy.RequireQualifiedCache))
    }
    @Test fun positionEvidenceDeduplicatesAndSeparatesResolutionFromPublication() {
        val evidence = AudioErrorEvidence(listOf(10, 10, 11), listOf(10),
            recoveryBasis = RecoveryBasis.LocalObservations, trackBeginLba = 10, trackEndLbaExclusive = 12)
        assertEquals(2, evidence.observedLbas.size)
        assertEquals(0, evidence.correctedCountForPublication(false))
        assertEquals(1, evidence.correctedCountForPublication(true))
        assertEquals(LocalConsistency.Unresolved,
            TrackQualityReport(5, 0, 4, 1, -1, true, evidence).consistency)
        assertEquals(LocalConsistency.RecoveredByLocalConsensus,
            TrackQualityReport(5, 0, 4, 1, -1, true,
                AudioErrorEvidence(listOf(10), listOf(10), RecoveryBasis.LocalObservations)).consistency)
        assertTrue(TrackQualityReport(5, 0, 4, 1, -1, true,
            AudioErrorEvidence(listOf(10), listOf(10), RecoveryBasis.LocalObservations))
            .mayPublish(PublicationPolicy.AllowLocalConsistency))
        try { AudioErrorEvidence(listOf(9), trackBeginLba = 10, trackEndLbaExclusive = 12); fail("out of range") } catch (_: IllegalArgumentException) { }
    }
}
