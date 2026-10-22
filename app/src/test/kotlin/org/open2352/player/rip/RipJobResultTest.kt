package org.open2352.player.rip

import org.junit.Assert.*
import org.junit.Test

class RipJobResultTest {
    @Test fun evidenceSnapshotsDeduplicatesAndRejectsUnsupportedCorrection() {
        val type = runCatching { Class.forName("org.open2352.player.rip.secure.AudioErrorEvidence") }.getOrNull()
        assertNotNull("Missing immutable location evidence", type)
        val constructor = type!!.getConstructor(Collection::class.java, Collection::class.java)
        val observed = mutableListOf(10, 10, 11)
        for (corrected in listOf(emptyList(), listOf(10), listOf(10, 11))) {
            val evidence = constructor.newInstance(observed, corrected)
            assertEquals(setOf(10, 11), type.getMethod("getObservedLbas").invoke(evidence))
            assertEquals(corrected.toSet(), type.getMethod("getCorrectedLbas").invoke(evidence))
        }
        val snapshot = constructor.newInstance(observed, emptyList<Int>())
        observed.clear()
        assertEquals(setOf(10, 11), type.getMethod("getObservedLbas").invoke(snapshot))
        assertTrue(runCatching { constructor.newInstance(listOf(10), listOf(11)) }.isFailure)
    }
}
