package org.open2352.player.rip.secure

import org.junit.Assert.*
import org.junit.Test

class QualityReportTest {
    @Test fun unknownCacheCannotPublishStrictButExplicitFastCanPublishReadOnly() {
        val uncertain = TrackQualityReport(2, 0, 0, 0, 1)
        val readOnly = TrackQualityReport(0, 0, 1, 0, -1)
        assertFalse(uncertain.mayPublish(false))
        assertFalse(uncertain.mayPublish(true))
        assertFalse(readOnly.mayPublish(false))
        assertTrue(readOnly.mayPublish(true))
        assertFalse(TrackQualityReport(0, 5, 1, 0, -1).mayPublish(true))
    }
}
