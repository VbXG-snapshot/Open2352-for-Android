// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.secure

import org.open2352.player.scsi.Drive

/** Historical two-read fixture ONLY for writer/worker rejection tests. Production aliases
 * use NativeTrackReader; native recovery is tested by host and instrumentation suites. */
class LegacyComparisonFixture(drive: Drive, generation: Long, currentGeneration: () -> Long,
    private val nowMilliseconds: () -> Long = { System.nanoTime() / 1_000_000L }) : SecureTrackReader {
    private val boundary = DriveReadBoundary(drive, generation, currentGeneration, nowMilliseconds)
    private var cancelled = false
    private var reads = 0
    private var used = false
    override fun cancel() { cancelled = true }
    override fun extract(begin: Int, end: Int, output: WriterPcmBatches): TrackQualityReport {
        check(!used); used = true
        val deadline = nowMilliseconds() + 1_800_000L
        fun stopped(pair: Long = deadline): TrackQualityReport? = when {
            cancelled -> TrackQualityReport(4, 1, reads, 0, 1)
            !boundary.acceptsProgress() -> TrackQualityReport(2, 17, reads, 0, 1)
            nowMilliseconds() >= minOf(deadline, pair) -> TrackQualityReport(2, 18, reads, 0, 1)
            else -> null
        }
        var lba = begin
        var lastPair = deadline
        while (lba < end) {
            stopped()?.let { return it }
            val sectors = minOf(16, end - lba)
            val pair = minOf(deadline, nowMilliseconds() + 30_000L)
            lastPair = pair
            var first: ByteArray? = null
            repeat(2) { observation ->
                stopped(pair)?.let { return it }
                val value = boundary.readOnce(lba, sectors, pair, 37632L, cancelled)
                reads++
                value.cause?.let { throw it }
                if (value.error != ReadBoundaryError.NONE) return TrackQualityReport(2, 18, reads, 0, 1)
                stopped(pair)?.let { return it }
                if (observation == 0) first = value.pcm!!.copyOf()
                else if (!first!!.contentEquals(value.pcm!!)) {
                    val differences = (0 until sectors).filter { sector ->
                        (sector * 2352 until (sector + 1) * 2352).any { first[it] != value.pcm[it] }
                    }.map { lba + it }
                    return TrackQualityReport(2, 18, reads, 0, 1, audioErrors = AudioErrorEvidence(differences))
                }
            }
            output.append(lba, first!!)
            stopped(pair)?.let { return it }
            lba += sectors
        }
        stopped(lastPair)?.let { return it }
        output.finish()
        stopped(lastPair)?.let { return it }
        return TrackQualityReport(5, 0, reads, 0, 1, true)
    }
}
