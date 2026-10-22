// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.secure

import org.open2352.player.scsi.Drive

/** Native ledger lives from first worker I/O through final worker cleanup, not per track. */
class NativeTaskBudget(private val create: () -> Long = { NativeBridge.create() },
    cancel: (Long) -> Unit = { NativeBridge.cancel(it) }, destroy: (Long) -> Unit = { NativeBridge.destroy(it) }) {
    private val lifetime = NativeWorkerLifetime(cancel, destroy)
    private var value = 0L
    fun handle(): Long {
        if (value == 0L) { value = create(); lifetime.install(value) }
        return value
    }
    fun reserveEvidence(bytes: Long) { NativeBridge.reserveEvidence(handle(), bytes) }
    fun cancel() = lifetime.cancel()
    fun workerFinished() = lifetime.workerFinished()
}
data class CacheProbeExtent(val begin: Int, val end: Int, val trackIndex: Int) {
    init { require(begin >= 0 && end > begin && trackIndex >= 0) }
}
data class CacheEvaluationRequest(val drive: Drive, val generation: Long,
    val extents: List<CacheProbeExtent>, val taskBudget: NativeTaskBudget,
    val currentGeneration: () -> Long, val cancelled: () -> Boolean)
data class CacheTimingSample(val lba: Int, val trackIndex: Int, val worksetSectors: Int,
    val elapsedMs: Long, val commandSequence: Long, val afterWorkset: Boolean)
data class CacheProbeDiscrepancy(val lba: Int, val trackIndex: Int)
data class LocalCacheProbeResult(val assessment: CacheAssessment,
    val samples: List<CacheTimingSample>, val discrepancies: List<CacheProbeDiscrepancy>,
    val taskBudget: NativeTaskBudget?)

/** Real single-command native I/O. Timings/PCM never yield qualification. */
class LocalCacheEvaluationProvider(private val probe: (Long, NativeCallbackContract, LongArray, IntArray) -> LongArray =
    { handle, callbacks, identity, extents -> NativeBridge.probeCache(handle, callbacks, identity, extents) }) : CacheEvaluationProvider {
    override fun snapshot(drive: Drive, generation: Long): CacheEvaluationBinding {
        // Legacy compatibility call does not have legal audio or a task ledger; never performs I/O.
        val identity = longArrayOf(0, 0, 0, generation)
        return CacheEvaluationBinding(identity, CacheEvaluationSnapshot(LongArray(8)),
            LocalCacheProbeResult(CacheAssessment(ProbeExecution.NotRun, 1,
                CacheSessionIdentity(0, 0, 0, generation)), emptyList(), emptyList(), null))
    }
    override fun evaluate(request: CacheEvaluationRequest): CacheEvaluationBinding {
        require(request.generation > 0 && request.extents.size in 1..99)
        val extents = request.extents.toList()
        require(extents.zipWithNext().all { (a, b) -> a.end <= b.begin })
        val metadata = request.drive.sessionMetadata()
        // INQUIRY vendor/product and USB IDs are not a unique persistent device identity.
        val identity = longArrayOf(0, metadata.firmwareKey, metadata.bridgeKey, request.generation)
        val boundary = DriveReadBoundary(request.drive, request.generation, request.currentGeneration) {
            System.nanoTime() / 1_000_000L
        }
        val callbacks = NativeReadCallbacks(boundary, request.cancelled)
        var recoveryRequired = false
        callbacks.setFailureListener { _, _, result ->
            val cause = result.cause
            if (cause != null && cause.fault in listOf(
                    org.open2352.player.scsi.ScsiFault.DEADLINE,
                    org.open2352.player.scsi.ScsiFault.TRANSPORT,
                    org.open2352.player.scsi.ScsiFault.PROTOCOL,
                    org.open2352.player.scsi.ScsiFault.RECOVERY) &&
                cause.transportStage != org.open2352.player.scsi.TransportFailureStage.UNKNOWN) {
                recoveryRequired = true
            }
        }
        if (request.cancelled()) request.taskBudget.cancel()
        val wire = try {
            probe(request.taskBudget.handle(), callbacks, identity,
                extents.flatMap { listOf(it.begin, it.end, it.trackIndex) }.toIntArray())
        } finally {
            // Probe owns the exclusive worker here. Its expired child budget must
            // not prevent bounded transport cleanup before the loan is returned.
            if (recoveryRequired && request.currentGeneration() == request.generation) {
                request.drive.recoverPlaybackTransport(3000)
            }
        }
        val result = decode(wire, identity, request.taskBudget)
        return CacheEvaluationBinding(identity, CacheEvaluationSnapshot(LongArray(8)), result)
    }
    companion object {
        fun decode(wire: LongArray, identity: LongArray, budget: NativeTaskBudget? = null): LocalCacheProbeResult {
            require(identity.size == 4 && identity.all { it >= 0 } && identity[3] > 0)
            require(wire.size >= 12 && wire[0] == 1L && wire[2] == 1L)
            require(wire[1] in 1..4 && wire[3] in 0..18 && wire[4] >= 0 && wire[5] in 0..4096 &&
                wire[6] in 0..512 && wire[7] in 0..1 && wire[8] in 0..9 && wire[9] in 0..1 &&
                wire[10] in 0..24 && wire[11] in 0..3)
            val sampleCount = wire[10].toInt(); val discrepancyCount = wire[11].toInt()
            require(wire.size == 12 + sampleCount * 6 + discrepancyCount * 2)
            var cursor = 12
            val samples = List(sampleCount) {
                val fields = wire.copyOfRange(cursor, cursor + 6); cursor += 6
                require(fields[0] in 0..Int.MAX_VALUE.toLong() && fields[1] in 0..98 &&
                    fields[2] in listOf(0L, 32L, 128L, 512L) && fields[3] >= 0 && fields[4] > 0 && fields[5] in 0..1)
                CacheTimingSample(fields[0].toInt(), fields[1].toInt(), fields[2].toInt(), fields[3], fields[4], fields[5] == 1L)
            }
            val discrepancies = List(discrepancyCount) {
                val lba = wire[cursor++]; val index = wire[cursor++]
                require(lba in 0..Int.MAX_VALUE.toLong() && index in 0..98)
                CacheProbeDiscrepancy(lba.toInt(), index.toInt())
            }
            val session = CacheSessionIdentity(identity[0], identity[1], identity[2], identity[3])
            val assessment = CacheAssessment(ProbeExecution.entries.single { it.wireId.toLong() == wire[1] }, 1, session,
                ProbeBudgetConsumption(wire[4], wire[5], wire[6].toInt()),
                CacheClues(wire[7] == 1L, sampleCount, discrepancyCount, wire[8].toInt()),
                if (wire[9] == 1L) CacheStrategy.HeuristicRemoteRead else CacheStrategy.None,
                termination = wire[3].toInt())
            return LocalCacheProbeResult(assessment, java.util.Collections.unmodifiableList(samples),
                java.util.Collections.unmodifiableList(discrepancies), budget)
        }
    }
}
