// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.secure

import org.open2352.player.scsi.Drive
import org.open2352.player.scsi.ScsiException
import org.open2352.player.scsi.ScsiFault
import org.open2352.player.scsi.Toc

/** Native history is exclusive to this playback worker, never reused by extraction. */
class NativePlaybackReader(private val drive: Drive, private val toc: Toc,
                           private val generation: Long, private val currentGeneration: () -> Long) : PlaybackReader {
    private val audioRanges = PlaybackAudioRanges(toc)
    private var lifetime = NativeWorkerLifetime(NativeBridge::cancel, NativeBridge::destroy)
    override var positionUnverified: Boolean = false
        private set
    private var handle = 0L
    private var rangeBegin = 0
    private var rangeEnd = 0
    @Volatile private var cancelled = false
    private val boundary = DriveReadBoundary(drive, generation, currentGeneration) { System.nanoTime() / 1_000_000L }
    private val callbacks = NativeReadCallbacks(boundary) { cancelled }
    private var unfinishedTransportCause: ScsiException? = null

    init {
        callbacks.setFailureListener { _, _, result ->
            val cause = result.cause
            if (cause != null && cause.fault in listOf(ScsiFault.DEADLINE, ScsiFault.TRANSPORT,
                    ScsiFault.PROTOCOL, ScsiFault.RECOVERY, ScsiFault.CANCELLED) && cause.transportStage in listOf(
                    org.open2352.player.scsi.TransportFailureStage.CBW,
                    org.open2352.player.scsi.TransportFailureStage.DATA_IN,
                    org.open2352.player.scsi.TransportFailureStage.DATA_OUT,
                    org.open2352.player.scsi.TransportFailureStage.CSW,
                    org.open2352.player.scsi.TransportFailureStage.RECOVERY_REQUIRED)) {
                if (unfinishedTransportCause == null) unfinishedTransportCause = cause
            }
        }
    }

    override fun read(lba: Int, sectors: Int, queuedSectors: Int, exhaustionMilliseconds: Long): ByteArray {
        if (cancelled) throw ScsiException("Playback cancelled", fault = ScsiFault.CANCELLED)
        if (currentGeneration() != generation) throw ScsiException("Playback media changed", fault = ScsiFault.REMOVED)
        val range = try { audioRanges.containing(lba, sectors) }
        catch (failure: IllegalArgumentException) { throw ScsiException("Unconfirmed audio boundary", fault = ScsiFault.PROTOCOL) }
        val begin = range[0]
        val end = range[1]
        if (handle != 0L && (rangeBegin != begin || rangeEnd != end)) {
            lifetime.workerFinished()
            lifetime = NativeWorkerLifetime(NativeBridge::cancel, NativeBridge::destroy)
            handle = 0L
        }
        if (handle == 0L) {
            positionUnverified = false
            // #region agent log (Open2352.Playback channel: session/range lifecycle, H2/H5)
            org.open2352.player.diag.DiagLog.i("Open2352.Playback", "CREATE range=$begin..$end lba=$lba generation=$generation")
            // #endregion
            org.open2352.player.diag.DiagLog.filePath?.let { NativeBridge.setDiagnosticFile(it) }
            handle = NativeBridge.createPlayback(begin, end, generation)
            lifetime.install(handle)
            if (cancelled) lifetime.cancel()
            rangeBegin = begin
            rangeEnd = end
        }
        val wire = NativeBridge.readPlayback(handle, callbacks, lba, sectors, queuedSectors, exhaustionMilliseconds)
        val metadata = wire[0] as LongArray
        val pcm = wire[1] as ByteArray
        // Field 4 (optional): trailing frames omitted because drift moved them past the
        // audio range end. Only legal on the final block and within the native cap.
        val shortfall = metadata.getOrNull(4) ?: 0L
        val shortfallLegal = shortfall == 0L || (shortfall in 1L..MAXIMUM_TAIL_SHORTFALL_FRAMES &&
            lba + sectors == end)
        if (metadata[0] != 0L || metadata[2] != 0L || !shortfallLegal ||
            pcm.size.toLong() != sectors * 2352L - shortfall * 4L) {
            val fault = when (metadata[0].toInt()) {
                8, 10, 11, 17 -> ScsiFault.REMOVED
                12 -> ScsiFault.CANCELLED
                13 -> ScsiFault.DEADLINE
                3 -> ScsiFault.SHORT_DATA
                else -> ScsiFault.PROTOCOL
            }
            // #region agent log (Open2352.Playback channel: Kotlin-side rejection, H4)
            org.open2352.player.diag.DiagLog.w("Open2352.Playback", "REJECT lba=$lba sectors=$sectors range=$begin..$end " +
                "meta=${metadata.joinToString(",")} pcm=${pcm.size} expected=${sectors * 2352L - shortfall * 4L} " +
                "shortfallLegal=$shortfallLegal queued=$queuedSectors")
            // #endregion
            throw ScsiException("Playback error ${metadata[0]}, extra reads ${metadata[1]}", fault = fault)
        }
        // Older native libraries provide only the first three fields.
        positionUnverified = positionUnverified || metadata.getOrNull(3) == 1L
        return pcm
    }
    override fun reset() {
        // #region agent log (Open2352.Playback channel: seek resets history, H5)
        org.open2352.player.diag.DiagLog.i("Open2352.Playback", "RESET handle=${handle != 0L} range=$rangeBegin..$rangeEnd")
        // #endregion
        if (handle != 0L) NativeBridge.resetPlayback(handle)
        positionUnverified = false
    }
    override fun cancel() { cancelled = true; lifetime.cancel() }
    override fun workerFinished() {
        positionUnverified = false
        lifetime.workerFinished()
        handle = 0L
        // Control acknowledgements cannot prove that an abandoned BOT command
        // was discarded. Fail cleanup so the owner quarantines this connection,
        // including cancellation/media transitions, rather than submitting new CBWs.
        unfinishedTransportCause?.let { cause ->
            throw ScsiException("Playback transport unfinished; reconnect required", -1, null,
                cause, -1, -1, ScsiFault.RECOVERY)
        }
    }

    companion object {
        /** Mirrors PlaybackPolicy::maximum_tail_shortfall_frames in native playback.hpp. */
        const val MAXIMUM_TAIL_SHORTFALL_FRAMES = 588L
    }
}
