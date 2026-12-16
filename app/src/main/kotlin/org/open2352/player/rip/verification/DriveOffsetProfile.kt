// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification

import org.open2352.player.rip.secure.VerificationOffset

private const val FRAMES_PER_SECTOR = 588L

/** One contiguous, authorized, actually retained extent. Both intervals are half-open,
 * disc-relative. 44.1 kHz stereo signed 16-bit LE: 588 frames = 2352 bytes/sector. */
data class PcmCoverage(
    val beginLba: Int,
    val endLbaExclusive: Int,
    val beginFrame: Long = beginLba * FRAMES_PER_SECTOR,
    val endFrameExclusive: Long = endLbaExclusive * FRAMES_PER_SECTOR
) {
    init {
        require(beginLba >= 0 && beginLba < endLbaExclusive)
        require(beginFrame >= beginLba * FRAMES_PER_SECTOR && beginFrame < endFrameExclusive &&
            endFrameExclusive <= endLbaExclusive * FRAMES_PER_SECTOR)
    }
}

/** Fixed drive correction only. Positive means take later source frames. A pressing
 * shift belongs to a reference comparison; read jitter belongs to extraction and
 * must not be applied again. Neither supplies a missing drive calibration. */
data class DriveOffsetProfile(val correction: VerificationOffset = VerificationOffset.Unknown) {
    /** Whole-track source interval, never padded. Format 0 cannot prove mixed-session
     * audio extents, so only contiguous all-audio layouts are supported here. */
    fun sourceFrames(snapshot: DiscSnapshot, trackNumber: Int, available: PcmCoverage): LongRange? {
        val shift = (correction as? VerificationOffset.Known)?.sampleFrames ?: return null
        val layout = snapshot.layout ?: return null
        if (layout.tracks.any { !it.audio }) return null
        val track = layout.tracks.firstOrNull { it.number == trackNumber } ?: return null
        val begin = track.beginLba * FRAMES_PER_SECTOR + shift
        val end = track.endLbaExclusive * FRAMES_PER_SECTOR + shift
        if (begin < layout.tracks.first().beginLba * FRAMES_PER_SECTOR ||
            end > layout.leadOutLba * FRAMES_PER_SECTOR ||
            begin < available.beginFrame || end > available.endFrameExclusive) return null
        return begin until end
    }
}
