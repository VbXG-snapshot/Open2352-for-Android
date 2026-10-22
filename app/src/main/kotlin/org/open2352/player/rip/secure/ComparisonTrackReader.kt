// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.secure

import org.open2352.player.scsi.Drive

/** Compatibility name only: comparison uses the same native alignment/recovery engine.
 * The former clock parameter remains source compatible, not a second scheduling policy. */
class ComparisonTrackReader(
    private val drive: Drive,
    private val generation: Long,
    private val currentGeneration: () -> Long,
    @Suppress("UNUSED_PARAMETER") nowMilliseconds: () -> Long = { System.nanoTime() / 1_000_000L },
    private val factory: (Drive, Long, () -> Long, Int, Int) -> SecureTrackReader =
        { d, g, current, begin, end -> NativeTrackReader(d, g, current,
            ExtractionMode.ComparisonUnverified, begin, end, publicationPolicy = PublicationPolicy.AllowLocalConsistency) }
) : SecureTrackReader {
    private var delegate: SecureTrackReader? = null
    @Volatile private var cancelled = false
    private var used = false
    private var interrupted = AudioErrorEvidence()
    override fun interruptedEvidence(): AudioErrorEvidence = interrupted
    private var progress: ((Int, Boolean) -> Unit)? = null
    override fun cancel() { cancelled = true; delegate?.cancel() }
    override fun setProgressListener(listener: (Int, Boolean) -> Unit) { check(!used); progress = listener }
    override fun extract(begin: Int, end: Int, output: WriterPcmBatches): TrackQualityReport {
        check(!used); used = true
        require(begin >= 0 && end > begin)
        val reader = factory(drive, generation, currentGeneration, begin, end)
        delegate = reader
        progress?.let(reader::setProgressListener)
        if (cancelled) reader.cancel()
        return try {
            reader.extract(begin, end, output)
        } catch (failure: Throwable) {
            try { interrupted = reader.interruptedEvidence() }
            catch (handoff: Throwable) { if (handoff !== failure) failure.addSuppressed(handoff) }
            throw failure
        } finally { delegate = null }
    }
}
