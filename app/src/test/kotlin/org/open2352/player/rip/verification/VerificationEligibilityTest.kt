// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification

import org.junit.Assert.*
import org.junit.Test
import org.open2352.player.rip.secure.*

class VerificationEligibilityTest {
    private val layout = VerificationDiscLayout((1..10).map { VerificationTrack(it, (it-1)*100, it*100, true) }, 1000)
    private val all = (1..10).toSet()
    private fun assess(selected: Set<Int> = all, ready: Set<Int> = selected, cancelled: Boolean = false) =
        VerificationEligibility(layout, selected, ready, cancelled)

    @Test fun selectedAndFailedTracksAreNotCompleteImages() {
        val subset = assess(setOf(1,2,3))
        assertNull(subset.trackBlock(2))
        assertNotNull(subset.trackBlock(4))
        assertNotNull(subset.discBlock)
        assertNotNull(assess(ready = all - 7).discBlock)
        assertNotNull(assess(cancelled = true).discBlock)
        assertNotNull(VerificationEligibility(null, all, all, false).discBlock)
    }

    @Test fun completeCoverageDoesNotGrantRepairOrSubmission() {
        val job = assess()
        assertNull(job.discBlock)
        assertNotNull(job.repairBlock(false, true))
        assertNotNull(job.repairBlock(true, false))
        assertNull(job.repairBlock(true, true))
        assertNotNull(job.submissionBlock(false, true, true, true))
        assertNotNull(job.submissionBlock(true, false, true, true))
        assertNotNull(job.submissionBlock(true, true, false, true))
        assertNotNull(job.submissionBlock(true, true, true, false))
        assertNotNull("Read-only even when all simulated evidence is present", job.submissionBlock(true, true, true, true))
    }

    @Test fun noServiceIsApprovedInThisBuild() {
        for (database in VerificationDatabase.entries) {
            assertFalse(database.lookupAllowed)
            assertFalse(database.submissionAllowed)
        }
        assertFalse(VerificationDatabase.CTDB.recoveryAllowed)
    }
}
