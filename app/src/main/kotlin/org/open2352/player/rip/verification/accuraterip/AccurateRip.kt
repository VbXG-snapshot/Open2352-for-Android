// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.accuraterip

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.CancellationException
import org.open2352.player.rip.secure.CompletedPcmAccess
import org.open2352.player.rip.secure.VerificationCancellation
import org.open2352.player.rip.secure.VerificationDiscLayout
import org.open2352.player.rip.secure.VerificationOffset

/** Offline calculations only. A checksum or a parsed pressing is not a match verdict. */
object AccurateRip {
    data class Checksums(val v1: Long, val v2: Long)
    data class DbarTrack(val confidence: Int, val checksum: Long, val frame450: Long)

    private const val MASK = 0xffffffffL
    private const val FRAMES = 588L
    private const val EDGE = 5 * FRAMES
    private const val MAX_PRESSINGS = 1024

    private data class Id(val count: Int, val sum: Long, val weighted: Long, val cddb: Long)

    private fun id(layout: VerificationDiscLayout): Id? {
        val tracks = layout.tracks
        val leadOut = layout.leadOutLba.toLong()
        if (tracks.size !in 1..99 || tracks.last().endLbaExclusive != layout.leadOutLba) return null
        var sum = leadOut
        var weighted = leadOut * (tracks.size + 1)
        var digits = 0
        for ((index, track) in tracks.withIndex()) {
            if (!track.audio || track.number != index + 1 || track.beginLba < 0 ||
                track.endLbaExclusive <= track.beginLba ||
                (index > 0 && tracks[index - 1].endLbaExclusive != track.beginLba)) return null
            val start = track.beginLba.toLong()
            sum += start
            weighted += maxOf(1L, start) * track.number
            digits += (start / 75 + 2).toString().sumOf { it.digitToInt() }
        }
        val seconds = leadOut / 75 - tracks.first().beginLba / 75
        if (seconds > 0xffff) return null
        val cddb = ((digits % 255).toLong() shl 24) or (seconds shl 8) or tracks.size.toLong()
        return Id(tracks.size, sum and MASK, weighted and MASK, cddb)
    }

    fun discId(layout: VerificationDiscLayout): String? = id(layout)?.let {
        String.format(Locale.ROOT, "%03d-%08x-%08x-%08x", it.count, it.sum, it.weighted, it.cddb)
    }

    /** Positive correction reads later source frames. Only the weighted region needs coverage.
     * Missing coverage returns null; cancellation and I/O errors propagate separately. */
    fun checksum(
        layout: VerificationDiscLayout,
        number: Int,
        sources: Map<Int, CompletedPcmAccess>,
        correction: VerificationOffset,
        cancellation: VerificationCancellation
    ): Checksums? {
        val shift = (correction as? VerificationOffset.Known)?.sampleFrames ?: return null
        val count = id(layout)?.count ?: return null
        if (number !in 1..count) return null
        val target = layout.tracks[number - 1]
        // One-based weights: first track includes 2940, last includes N - 2940.
        var weight = if (number == 1) EDGE else 1L
        var cursor = target.beginLba * FRAMES + weight - 1 + shift
        val end = target.endLbaExclusive * FRAMES + shift - if (number == count) EDGE else 0L
        if (cursor >= end || cursor < layout.tracks.first().beginLba * FRAMES ||
            end > layout.leadOutLba * FRAMES) return null

        val buffer = ByteBuffer.allocate(32 * 1024).order(ByteOrder.LITTLE_ENDIAN)
        var low = 0L
        var high = 0L
        for (track in layout.tracks) {
            val stop = minOf(end, track.endLbaExclusive * FRAMES)
            if (stop <= cursor) continue
            cancellation.checkActive()
            val source = sources[track.number] ?: return null
            source.open().use { input ->
                // Read rather than trust skip(), which can seek beyond EOF.
                var position = track.beginLba * FRAMES
                while (position < stop) {
                    val limit = if (position < cursor) cursor else stop
                    val bytes = minOf((limit - position) * 4, buffer.capacity().toLong()).toInt()
                    var filled = 0
                    while (filled < bytes) {
                        cancellation.checkActive()
                        val read = input.read(buffer.array(), filled, bytes - filled)
                        if (read <= 0) return null
                        filled += read
                    }
                    if (position >= cursor) {
                        for (i in 0 until bytes step 4) {
                            // The signed Long holds the same 64 product bits as unsigned multiplication.
                            val product = (buffer.getInt(i).toLong() and MASK) * weight++
                            low += product and MASK
                            high += product ushr 32
                        }
                    }
                    position += bytes / 4
                }
            }
            cursor = stop
            if (cursor == end) break
        }
        cancellation.checkActive()
        return Checksums(low and MASK, (low + high) and MASK)
    }

    private fun VerificationCancellation.checkActive() {
        if (isCancelled()) throw CancellationException("AccurateRip calculation cancelled")
    }

    /** One list per pressing, in physical track order. Reject the entire response if any
     * header differs or a record is incomplete. At most 1024 * (13 + 99 * 9) bytes. */
    fun parseDbar(layout: VerificationDiscLayout, bytes: ByteArray): List<List<DbarTrack>>? {
        val expected = id(layout) ?: return null
        val size = 13 + expected.count * 9
        if (bytes.size !in size..size * MAX_PRESSINGS || bytes.size % size != 0) return null
        val input = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        fun word() = input.int.toLong() and MASK
        return List(bytes.size / size) {
            if (input.get().toInt() != expected.count || word() != expected.sum ||
                word() != expected.weighted || word() != expected.cddb) return null
            List(expected.count) { DbarTrack(input.get().toInt() and 255, word(), word()) }
        }
    }
}
