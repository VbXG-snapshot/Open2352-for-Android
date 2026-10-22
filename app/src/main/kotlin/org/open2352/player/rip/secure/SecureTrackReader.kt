// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.secure

import org.open2352.player.scsi.Drive

/** Replaceable synchronous exclusive-worker API. Implementations never own the drive. */
interface SecureTrackReader {
    fun extract(begin: Int, end: Int, output: WriterPcmBatches): TrackQualityReport
    fun cancel()
    fun diagnosticEvidence(): LongArray = LongArray(0)
    /** Interrupted extraction observations only; never publication-credit resolutions. */
    fun interruptedEvidence(): AudioErrorEvidence = AudioErrorEvidence()
    fun setProgressListener(listener: (Int, Boolean) -> Unit) {}
}

/** Retains only a view of the already-budgeted decoded bitmap until final output succeeds. */
internal class TrackOutputFinalization {
    var interrupted = AudioErrorEvidence()
        private set

    fun finish(report: TrackQualityReport, output: WriterPcmBatches, publishable: Boolean) {
        interrupted = AudioErrorEvidence(report.audioErrors.observedLbas,
            trackBeginLba = report.audioErrors.trackBeginLba,
            trackEndLbaExclusive = report.audioErrors.trackEndLbaExclusive,
            unlocalizedDiscrepancies = report.audioErrors.unlocalizedDiscrepancies)
        if (publishable) output.finish()
        interrupted = AudioErrorEvidence()
    }
}

/** Each reader owns one extraction lifetime; playback must create its own mutable session. */
class NativeTrackReader(drive: Drive, private val generation: Long,
                        currentGeneration: () -> Long,
                        private val mode: ExtractionMode,
                        private val audioBegin: Int, private val audioEnd: Int,
                        private val evaluation: CacheEvaluationBinding? = null,
                        private val publicationPolicy: PublicationPolicy = PublicationPolicy.AllowLocalConsistency,
                        private val taskBudget: NativeTaskBudget? = evaluation?.localProbe?.taskBudget) : SecureTrackReader {
    private val boundary = DriveReadBoundary(drive, generation, currentGeneration) {
        System.nanoTime() / 1_000_000L
    }
    private val lifetime = NativeWorkerLifetime(NativeBridge::cancel, NativeBridge::destroy)
    @Volatile private var cancelled = false
    private var used = false
    private var interrupted = AudioErrorEvidence()
    private val finalization = TrackOutputFinalization()
    private var diagnostics = LongArray(0)
    override fun diagnosticEvidence(): LongArray = diagnostics
    override fun interruptedEvidence(): AudioErrorEvidence = interrupted
    private var progressListener: ((Int, Boolean) -> Unit)? = null
    override fun setProgressListener(listener: (Int, Boolean) -> Unit) {
        check(!used)
        progressListener = listener
    }

    override fun cancel() {
        cancelled = true
        lifetime.cancel()
        taskBudget?.cancel()
    }

    override fun extract(begin: Int, end: Int, output: WriterPcmBatches): TrackQualityReport {
        check(!used)
        used = true
        val sharedTask = taskBudget
        val handle = sharedTask?.handle() ?: NativeBridge.create()
        if (sharedTask == null) lifetime.install(handle)
        try {
            val callbacks = NativeReadCallbacks(boundary, output) { cancelled }
            progressListener?.let { callbacks.setProgressListener(it) }
            val wire = NativeBridge.extractV2(handle, callbacks, begin, end, audioBegin, audioEnd,
                generation, if (org.open2352.player.BuildConfig.DEBUG) 3 else ExtractionWire.VERSION, publicationPolicy.wireId, mode == ExtractionMode.FastReadOnly,
                evaluation?.identityFor(generation) ?: longArrayOf(0, 0, 0, generation),
                evaluation?.wireFor(generation) ?: LongArray(8))
            check(wire.size == if (org.open2352.player.BuildConfig.DEBUG) 3 else 2)
            if (org.open2352.player.BuildConfig.DEBUG)
                diagnostics = ExtractionWire.decodeDiagnostics(wire[2] as LongArray, begin, end)
            val decoded = ExtractionWire.decode(wire[0] as LongArray, wire[1] as ByteArray)
            val report = evaluation?.let { decoded.copy(cacheAssessment = it.reportAssessment(generation, decoded.cacheAssessment)) } ?: decoded
            finalization.finish(report, output, if (mode == ExtractionMode.FastReadOnly) report.mayPublish(true)
                else report.mayPublish(publicationPolicy))
            return report
        } catch (failure: Throwable) {
            interrupted = finalization.interrupted
            try {
                val bytes = NativeBridge.takeInterruptedEvidence(handle, begin, end)
                if (bytes.isNotEmpty()) interrupted = AudioErrorEvidence(
                    CompactLbaSet(begin, end, bytes, 0), trackBeginLba = begin, trackEndLbaExclusive = end)
            } catch (handoff: Throwable) { failure.addSuppressed(handoff) }
            throw failure
        } finally {
            if (sharedTask == null) lifetime.workerFinished()
        }
    }
}
