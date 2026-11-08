package org.open2352.player.ui.appearance

import org.open2352.player.R
import java.util.Collections
import java.util.Random

class PlaceholderCovers(private val random: Random = Random()) {
    val designs: List<String> = Collections.unmodifiableList(
        listOf("fan", "mound", "steps", "tilt", "veil", "wave", "peaks", "metropolis", "rising")
    )

    var current: String? = null
        private set
    private var pinned = false

    fun next(): String {
        if (pinned) {
            pinned = false
            return checkNotNull(current)
        }
        val candidates = designs.filter { it != current }
        return candidates[random.nextInt(candidates.size)].also { current = it }
    }

    fun restore(design: String?) {
        if (design == null || design !in designs) return
        current = design
        pinned = true
    }

    fun resource(design: String, light: Boolean): Int = when (design) {
        "fan" -> if (light) R.drawable.placeholder_fan_light else R.drawable.placeholder_fan_dark
        "mound" -> if (light) R.drawable.placeholder_mound_light else R.drawable.placeholder_mound_dark
        "steps" -> if (light) R.drawable.placeholder_steps_light else R.drawable.placeholder_steps_dark
        "tilt" -> if (light) R.drawable.placeholder_tilt_light else R.drawable.placeholder_tilt_dark
        "veil" -> if (light) R.drawable.placeholder_veil_light else R.drawable.placeholder_veil_dark
        "wave" -> if (light) R.drawable.placeholder_wave_light else R.drawable.placeholder_wave_dark
        "peaks" -> if (light) R.drawable.placeholder_peaks_light else R.drawable.placeholder_peaks_dark
        "metropolis" -> if (light) R.drawable.placeholder_metropolis_light else R.drawable.placeholder_metropolis_dark
        "rising" -> if (light) R.drawable.placeholder_rising_light else R.drawable.placeholder_rising_dark
        else -> throw IllegalArgumentException("Unknown placeholder design: $design")
    }
}
