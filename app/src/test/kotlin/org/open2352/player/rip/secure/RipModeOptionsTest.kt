package org.open2352.player.rip.secure

import org.junit.Assert.*
import org.junit.Test
import org.open2352.player.ui.ripping.RipOptions

class RipModeOptionsTest {
    @Test fun comparisonRequiresSeparateExplicitModeWithoutChangingDefaults() {
        val mode = ExtractionMode.values().firstOrNull { it.name == "ComparisonUnverified" }
        assertNotNull("Missing explicitly unverified comparison mode", mode)
        assertEquals(ExtractionMode.SafeLocalConsistency, RipOptions().mode)
        assertEquals(1, ExtractionMode.FastReadOnly.ordinal)
        assertNotEquals(RipOptions(), RipOptions(mode = mode!!))
    }

    @Test fun comparisonPublicationRequiresDedicatedPositiveProofNotArbitraryUncertain() {
        val gate = TrackQualityReport::class.java.methods.firstOrNull {
            it.name == "mayPublish" && it.parameterTypes.contentEquals(arrayOf(ExtractionMode::class.java))
        }
        assertNotNull("Missing per-mode publication gate", gate)
        val mode = ExtractionMode.values().first { it.name == "ComparisonUnverified" }
        for (quality in 0..4) assertEquals(false, gate!!.invoke(TrackQualityReport(quality, 0, 2, 0, 1), mode))
    }

    @Test fun safeIsDefaultAndFastRequiresExplicitImmutableOption() {
        val getter = RipOptions::class.java.methods.firstOrNull { it.name == "getMode" }
        assertNotNull("Rip options have no explicit extraction mode", getter)
        assertEquals(ExtractionMode.SafeLocalConsistency, getter!!.invoke(RipOptions()))
        val fast = RipOptions(speed = 8, format = "WAV", compression = 5,
            mode = ExtractionMode.FastReadOnly, publicationPolicy = PublicationPolicy.RequireQualifiedCache)
        assertEquals(ExtractionMode.FastReadOnly, getter.invoke(fast))
        assertEquals(PublicationPolicy.RequireQualifiedCache, fast.publicationPolicy)
        assertNotEquals(RipOptions(), fast)
    }
}
