// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.secure

import org.open2352.player.scsi.Toc

/** Value-only snapshot; mutable TOC lists never enlarge a running task's legal reads. */
class PlaybackAudioRanges(toc: Toc) {
    private data class Region(val begin: Int, val end: Int)
    private val regions: List<Region>
    init {
        val result = mutableListOf<Region>()
        var previousEnd: Int? = null
        for (track in toc.tracks.toList()) {
            require(track.startLba >= 0 && track.endLba > track.startLba)
            require(previousEnd == null || track.startLba >= previousEnd)
            previousEnd = track.endLba
            if (!track.audio) continue
            val previous = result.lastOrNull()
            if (previous != null && previous.end == track.startLba) {
                result[result.lastIndex] = Region(previous.begin, track.endLba)
            } else result.add(Region(track.startLba, track.endLba))
        }
        regions = result.toList()
    }
    fun containing(lba: Int, sectors: Int): IntArray {
        require(lba >= 0 && sectors in 1..16)
        val region = regions.firstOrNull { lba >= it.begin && lba.toLong() + sectors <= it.end }
        requireNotNull(region) { "No confirmed continuous audio range" }
        return intArrayOf(region.begin, region.end)
    }
}
