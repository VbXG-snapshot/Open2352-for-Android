package org.open2352.player.rip.secure

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.open2352.player.ui.ripping.RipOptions
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ComparisonModePresentationTest {
    @Test fun comparisonJobLineCannotClaimStrictSafeOrFast() {
        val line = RipOptions(mode = ExtractionMode.ComparisonUnverified).jobLine(RuntimeEnvironment.getApplication())
        assertTrue(line, line.contains("多遍比较"))
        assertTrue(line, line.contains("缓存独立性未验证"))
    }
    @Test fun onlyDedicatedCompleteComparisonProofMayPublish() {
        for (mode in ExtractionMode.values()) {
            assertEquals(mode == ExtractionMode.ComparisonUnverified,
                TrackQualityReport(5, 0, 2, 0, 1, true).mayPublish(mode))
            assertFalse(TrackQualityReport(5, 0, 2, 0, 1).mayPublish(mode))
            assertFalse(TrackQualityReport(5, 18, 2, 0, 1, true).mayPublish(mode))
        }
    }
}
