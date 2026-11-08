package org.open2352.player.ui.appearance

import org.junit.Assert.*
import org.junit.Test
import org.open2352.player.R
import java.util.Random

/** Plain JUnit: selection and resource IDs need no Android runtime. */
class PlaceholderCoversTest {
    private val expectedDesigns = listOf(
        "fan", "mound", "steps", "tilt", "veil", "wave", "peaks", "metropolis", "rising"
    )

    @Test fun metropolisReplacesRangesInTheDesignPool() {
        val covers = PlaceholderCovers()
        assertTrue("metropolis must be selectable", "metropolis" in covers.designs)
        assertFalse("ranges must be removed", "ranges" in covers.designs)
        assertEquals(9, covers.designs.size)
    }

    @Test fun startsWithoutACurrentDesignAndSupportsDefaultRandom() {
        val covers = PlaceholderCovers()

        assertNull(covers.current)
        assertEquals(expectedDesigns, covers.designs)
        val first = covers.next()
        assertTrue(first in expectedDesigns)
        assertEquals(first, covers.current)
    }

    @Test fun designsCannotBeChangedByCallers() {
        val covers = PlaceholderCovers()
        val designs = covers.designs as MutableList<String>

        assertThrows(UnsupportedOperationException::class.java) { designs[0] = "unknown" }
        assertThrows(UnsupportedOperationException::class.java) { designs.add("unknown") }
        assertThrows(UnsupportedOperationException::class.java) { designs.removeAt(0) }
        assertEquals(expectedDesigns, covers.designs)
    }

    @Test fun thousandSeededDrawsVisitEveryDesignWithoutRepeatingNeighbors() {
        val covers = PlaceholderCovers(Random(2352L))
        val visited = mutableSetOf<String>()
        var previous: String? = null

        repeat(1000) {
            val selected = covers.next()
            assertTrue(selected in expectedDesigns)
            assertNotEquals(previous, selected)
            assertEquals(selected, covers.current)
            visited.add(selected)
            previous = selected
        }

        assertEquals(expectedDesigns.toSet(), visited)
    }

    @Test fun firstDrawMapsEveryRandomIndexToTheFullNineDesignPool() {
        val selected = expectedDesigns.indices.map { index ->
            val random = ScriptedRandom(index)
            val covers = PlaceholderCovers(random)
            val design = covers.next()

            assertEquals(expectedDesigns[index], design)
            assertEquals(design, covers.current)
            assertEquals(listOf(9), random.bounds)
            design
        }

        assertEquals(expectedDesigns, selected)
    }

    @Test fun subsequentDrawMapsEightRandomIndicesToEveryDesignExceptCurrent() {
        for (currentIndex in expectedDesigns.indices) {
            val current = expectedDesigns[currentIndex]
            val expectedCandidates = expectedDesigns.filter { it != current }
            val selected = expectedCandidates.indices.map { candidateIndex ->
                val random = ScriptedRandom(currentIndex, candidateIndex)
                val covers = PlaceholderCovers(random)
                assertEquals(current, covers.next())

                val design = covers.next()
                assertEquals(expectedCandidates[candidateIndex], design)
                assertEquals(design, covers.current)
                assertEquals(listOf(9, 8), random.bounds)
                design
            }

            assertEquals(expectedCandidates, selected)
        }
    }

    @Test fun everyValidRestorePinsExactlyOneDrawWithoutConsumingRandomness() {
        for (design in expectedDesigns) {
            val random = ScriptedRandom(0)
            val covers = PlaceholderCovers(random)

            covers.restore(design)
            assertEquals(design, covers.current)
            assertEquals(design, covers.next())
            assertTrue(random.bounds.isEmpty())

            val selected = covers.next()
            assertEquals(expectedDesigns.first { it != design }, selected)
            assertEquals(selected, covers.current)
            assertEquals(listOf(8), random.bounds)
        }
    }

    @Test fun repeatedRestoresBeforeDrawingDoNotAccumulatePins() {
        val random = ScriptedRandom(0, 0)
        val covers = PlaceholderCovers(random)

        covers.restore("fan")
        covers.restore("fan")
        assertEquals("fan", covers.next())
        assertTrue(random.bounds.isEmpty())
        assertEquals("mound", covers.next())
        assertEquals("fan", covers.next())
        assertEquals(listOf(8, 8), random.bounds)
    }

    @Test fun latestValidRestoreReplacesThePendingPinnedDesign() {
        val random = ScriptedRandom(0)
        val covers = PlaceholderCovers(random)

        covers.restore("fan")
        covers.restore("rising")
        assertEquals("rising", covers.current)
        assertEquals("rising", covers.next())
        assertTrue(random.bounds.isEmpty())
        assertEquals("fan", covers.next())
        assertEquals(listOf(8), random.bounds)
    }

    @Test fun restoringTheCurrentDesignAfterAConsumedPinRearmsItOnce() {
        val random = ScriptedRandom(0)
        val covers = PlaceholderCovers(random)

        covers.restore("wave")
        assertEquals("wave", covers.next())
        covers.restore("wave")
        assertEquals("wave", covers.next())
        assertTrue(random.bounds.isEmpty())
        assertEquals("fan", covers.next())
        assertEquals(listOf(8), random.bounds)
    }

    @Test fun restoringAfterARandomDrawPinsTheReplacementOnce() {
        val random = ScriptedRandom(0, 0)
        val covers = PlaceholderCovers(random)
        assertEquals("fan", covers.next())

        covers.restore("steps")
        assertEquals("steps", covers.current)
        assertEquals("steps", covers.next())
        assertEquals(listOf(9), random.bounds)
        assertEquals("fan", covers.next())
        assertEquals(listOf(9, 8), random.bounds)
    }

    @Test fun invalidOrNullRestoreLeavesAnUnselectedInstanceUnchanged() {
        for (invalid in listOf(null, "", "unknown", "ranges", "Fan", " fan ")) {
            val random = ScriptedRandom(8)
            val covers = PlaceholderCovers(random)

            covers.restore(invalid)
            assertNull(covers.current)
            assertTrue(random.bounds.isEmpty())
            assertEquals("rising", covers.next())
            assertEquals(listOf(9), random.bounds)
        }
    }

    @Test fun invalidOrNullRestorePreservesAPendingPin() {
        for (invalid in listOf(null, "", "unknown", "ranges", "Fan", " fan ")) {
            val random = ScriptedRandom(0)
            val covers = PlaceholderCovers(random)
            covers.restore("peaks")

            covers.restore(invalid)
            assertEquals("peaks", covers.current)
            assertEquals("peaks", covers.next())
            assertTrue(random.bounds.isEmpty())
            assertEquals("fan", covers.next())
            assertEquals(listOf(8), random.bounds)
        }
    }

    @Test fun invalidOrNullRestoreDoesNotRearmAConsumedPin() {
        for (invalid in listOf(null, "", "unknown", "ranges", "Fan", " fan ")) {
            val random = ScriptedRandom(0)
            val covers = PlaceholderCovers(random)
            covers.restore("fan")
            assertEquals("fan", covers.next())

            covers.restore(invalid)
            assertEquals("fan", covers.current)
            assertEquals("mound", covers.next())
            assertEquals(listOf(8), random.bounds)
        }
    }

    @Test fun resourceMapsEveryDesignToItsExactLightAndDarkDrawable() {
        val covers = PlaceholderCovers()
        val expected = listOf(
            Triple("fan", R.drawable.placeholder_fan_light, R.drawable.placeholder_fan_dark),
            Triple("mound", R.drawable.placeholder_mound_light, R.drawable.placeholder_mound_dark),
            Triple("steps", R.drawable.placeholder_steps_light, R.drawable.placeholder_steps_dark),
            Triple("tilt", R.drawable.placeholder_tilt_light, R.drawable.placeholder_tilt_dark),
            Triple("veil", R.drawable.placeholder_veil_light, R.drawable.placeholder_veil_dark),
            Triple("wave", R.drawable.placeholder_wave_light, R.drawable.placeholder_wave_dark),
            Triple("peaks", R.drawable.placeholder_peaks_light, R.drawable.placeholder_peaks_dark),
            Triple("metropolis", R.drawable.placeholder_metropolis_light, R.drawable.placeholder_metropolis_dark),
            Triple("rising", R.drawable.placeholder_rising_light, R.drawable.placeholder_rising_dark)
        )

        for ((design, light, dark) in expected) {
            assertEquals("$design light", light, covers.resource(design, true))
            assertEquals("$design dark", dark, covers.resource(design, false))
        }
        assertNull(covers.current)
    }

    @Test fun resourceRejectsUnknownDesignsForBothThemes() {
        val covers = PlaceholderCovers()

        for (design in listOf("", "unknown", "ranges", "Fan", " fan ")) {
            for (light in listOf(true, false)) {
                assertThrows(IllegalArgumentException::class.java) {
                    covers.resource(design, light)
                }
            }
        }
    }

    private class ScriptedRandom(private vararg val indices: Int) : Random(0L) {
        val bounds = mutableListOf<Int>()

        override fun nextInt(bound: Int): Int {
            assertTrue("Unexpected random draw with bound $bound", bounds.size < indices.size)
            val index = indices[bounds.size]
            assertTrue("Scripted index $index is outside bound $bound", index in 0 until bound)
            bounds.add(bound)
            return index
        }
    }
}
