// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.secure

import org.junit.Assert.*
import org.junit.Test

class ExternalVerificationTest {
    @Test fun offlineDefaultWithNoRequestDoesNotPretendToVerify() {
        assertSame(ExternalVerificationResult.NotPerformed, NotPerformedExternalVerifier.verify(null))
    }

    @Test fun offlineDefaultNeverOpensPcmOrPollsCancellationEvenForCancelledInput() {
        val request = ExternalVerificationRequest(
            VerificationDiscLayout(listOf(VerificationTrack(1, 10, 26, true)), 26), 1,
            VerificationOffset.Unknown,
            CompletedPcmAccess { error("Offline default must not read PCM") },
            VerificationCancellation { error("Offline default must not start a verification stage") })
        assertSame(ExternalVerificationResult.NotPerformed, NotPerformedExternalVerifier.verify(request))
    }

    @Test fun requestFreezesDiscLayoutInsteadOfRetainingMutableCallerList() {
        val original = mutableListOf(VerificationTrack(1, 10, 26, true), VerificationTrack(2, 26, 42, false))
        val layout = VerificationDiscLayout(original, 42)
        original.clear()
        assertEquals(listOf(VerificationTrack(1, 10, 26, true), VerificationTrack(2, 26, 42, false)), layout.tracks)
        assertThrows(UnsupportedOperationException::class.java) { (layout.tracks as MutableList).clear() }
    }

    @Test fun futureResultsKeepProtocolCoverageAndCancellationSeparateFromLocalQuality() {
        val local = TrackQualityReport(5, 0, 3, 1, -1, true,
            AudioErrorEvidence(listOf(10), listOf(10), RecoveryBasis.LocalObservations, 10, 26))
        val reference = VerificationReference("future-test-only", "v1", VerificationCoverage(10, 26))
        val outcomes = listOf(ExternalVerificationResult.NotPerformed,
            ExternalVerificationResult.Unavailable(), ExternalVerificationResult.NoReference(reference),
            ExternalVerificationResult.Matched(reference), ExternalVerificationResult.Mismatched(reference),
            ExternalVerificationResult.Failed(ExternalVerificationResult.Failure.Cancelled, reference),
            ExternalVerificationResult.Failed(ExternalVerificationResult.Failure.VerificationFailed, reference))
        for (outcome in outcomes) {
            val verifier = ExternalVerifier { outcome }
            assertSame(outcome, verifier.verify(null))
            assertTrue(local.mayPublish(PublicationPolicy.AllowLocalConsistency))
            assertFalse(local.mayPublish(PublicationPolicy.RequireQualifiedCache))
            assertEquals(setOf(10), local.audioErrors.localResolvedLbas)
            assertTrue(local.audioErrors.qualifiedResolvedLbas.isEmpty())
            assertEquals(BitPerfect.UNVERIFIED, local.bitPerfect)
            assertEquals(ExternalVerificationStatus.NOT_PERFORMED, local.externalVerification)
        }
    }
}
