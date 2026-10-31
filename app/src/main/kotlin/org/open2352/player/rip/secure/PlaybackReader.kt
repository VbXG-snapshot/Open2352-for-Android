// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.secure

/** Exclusive cd-reader worker owns read/reset/finalization. Only cancel is concurrent.
 * Output is exactly the requested sectors, except that the final block of a continuous
 * audio range may omit up to [NativePlaybackReader.MAXIMUM_TAIL_SHORTFALL_FRAMES] trailing
 * frames that drift placed beyond the range end (never filled). Failure throws without
 * publishing partial PCM.
 */
interface PlaybackReader {
    /** Sticky playback-only nominal origin; not archival or independent-read evidence. */
    val positionUnverified: Boolean get() = false
    @Throws(org.open2352.player.scsi.ScsiException::class)
    fun read(lba: Int, sectors: Int, queuedSectors: Int, exhaustionMilliseconds: Long): ByteArray
    fun reset()
    fun cancel()
    fun workerFinished()
}
