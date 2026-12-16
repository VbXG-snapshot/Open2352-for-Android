// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.ctdb

import org.open2352.player.rip.secure.CompletedPcmAccess
import org.open2352.player.rip.secure.VerificationCancellation
import org.open2352.player.rip.secure.VerificationDiscLayout
import org.open2352.player.rip.verification.PcmArtifact
import org.open2352.player.rip.verification.checkActive
import org.open2352.player.rip.verification.pcmBytes

/** Source coordinates, relative to the first captured INDEX 01. Positive means later
 * stereo frames, never a drive calibration or a request to shift the output audio. */
class CtdbWindow private constructor(
    private val layout: VerificationDiscLayout,
    val offsetFrames: Int, val totalBytes: Long, val start: Long, val rows: Int, val endExclusive: Long
) {
    companion object {
        const val STRIDE_FRAMES = 5880
        const val LANES = STRIDE_FRAMES * 2
        const val ROW_BYTES = LANES * 2
        // CRC search includes both endpoints; CUETools FindOffset excludes them.
        const val MAX_REPAIR_OFFSET = STRIDE_FRAMES - 1

        fun create(layout: VerificationDiscLayout, offsetFrames: Int): CtdbWindow? {
            if (offsetFrames !in -STRIDE_FRAMES..STRIDE_FRAMES || Ctdb.tocId(layout) == null) return null
            val sectors = layout.leadOutLba.toLong() - layout.tracks.first().beginLba
            val total = PcmArtifact.bytesForSectors(sectors)
            val rows = total / ROW_BYTES - 2
            val start = ROW_BYTES + 4L * offsetFrames
            // Bound both multiplication and addition by the measured PCM length.
            if (start !in 0..total || rows !in 1..Int.MAX_VALUE.toLong() || rows > (total - start) / ROW_BYTES) return null
            return CtdbWindow(layout, offsetFrames, total, start, rows.toInt(), start + rows * ROW_BYTES)
        }
    }

    fun byteOffset(row: Int, lane: Int): Long {
        require(row in 0 until rows && lane in 0 until LANES)
        return start + row.toLong() * ROW_BYTES + 2L * lane
    }

    /** TrackCRC partitions the protected interval at *shifted* internal INDEX 01s.
     * A track wholly outside protection cannot supply comparable evidence. */
    internal fun trackEnds(): LongArray? {
        var position = start
        return LongArray(layout.tracks.size) { i ->
            val boundary = if (i == layout.tracks.lastIndex) endExclusive else {
                val sectors = layout.tracks[i].endLbaExclusive.toLong() - layout.tracks.first().beginLba
                PcmArtifact.bytesForSectors(sectors) + offsetFrames * 4L
            }
            if (boundary <= position || boundary > endExclusive) return null
            position = boundary
            boundary
        }
    }

    /** Read every byte exactly once, including the excluded edges. The buffer is reused.
     * For localization only, also supply row -1 so both signs can be tested in one pass. */
    internal inline fun scan(sources: Map<Int, CompletedPcmAccess>, cancellation: VerificationCancellation,
                             precedingRow: Boolean = false, consume: (Int, ByteArray) -> Unit): Boolean {
        cancellation.checkActive()
        if (sources.size != layout.tracks.size || layout.tracks.any { it.number !in sources }) return false
        val first = if (precedingRow) start - ROW_BYTES else start
        if (first < 0) return false
        val bytes = ByteArray(ROW_BYTES)
        var position = 0L
        var used = 0
        var row = if (precedingRow) -1 else 0
        for (track in layout.tracks) {
            cancellation.checkActive()
            val limit = position + track.pcmBytes
            sources.getValue(track.number).open().use { input ->
                while (position < limit) {
                    cancellation.checkActive()
                    val inside = position >= first && position < endExclusive
                    val stop = if (position < first) minOf(first, limit) else limit
                    val n = input.read(bytes, used, minOf(stop - position, (ROW_BYTES - used).toLong()).toInt())
                    if (n <= 0) return false
                    position += n
                    if (inside) {
                        used += n
                        if (used == ROW_BYTES) {
                            consume(row++, bytes)
                            used = 0
                        }
                    }
                }
                if (input.read() != -1) return false
            }
        }
        cancellation.checkActive()
        return position == totalBytes && row == rows && used == 0
    }
}
