// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.secure

import org.open2352.player.scsi.Drive

/** A transport value, NOT an evaluator or a claim that physical reads bypass caches. */
class CacheEvaluationSnapshot(fields: LongArray) {
    private val fields = fields.copyOf()

    /** Reject missing keys, stale identity, unknown methods, malformed states and unsafe bounds. */
    fun wireFor(identity: LongArray): LongArray {
        val unknown = LongArray(8)
        if (identity.size != 4 || identity.any { it <= 0 }) return unknown
        identity.copyInto(unknown)
        if (fields.size != 8 || (0..3).any { fields[it] != identity[it] } || fields[5] <= 0 ||
            fields[6] !in 0..4096L || fields[7] !in 0..4096L) return unknown
        if (fields[4] == 2L && fields[6] == 0L && fields[7] == 0L) return fields.copyOf()
        if (fields[4] == 3L && fields[6] > 0 && fields[6] + fields[7] + 32 <= 4096) return fields.copyOf()
        return unknown
    }
}

/** Identity and evaluated model are captured together by the app's trusted provider.
 * Keys must identify the actual device, firmware, USB bridge and live media generation.
 * Do not construct records from timing, matching PCM, speed, user preferences or defaults.
 */
class CacheEvaluationBinding(identity: LongArray, private val evaluation: CacheEvaluationSnapshot,
    val localProbe: LocalCacheProbeResult? = null) {
    private val identity = identity.copyOf()
    fun identityFor(generation: Long): LongArray =
        if (identity.size == 4 && identity.all { it >= 0 } && generation > 0 && identity[3] == generation) identity.copyOf()
        else longArrayOf(0, 0, 0, generation)
    fun wireFor(generation: Long): LongArray = evaluation.wireFor(identityFor(generation))
    fun reportAssessment(generation: Long, decoded: CacheAssessment): CacheAssessment {
        val probe = localProbe?.assessment ?: decoded
        val wire = wireFor(generation)
        if (wire[4] !in 2..3) return probe
        val keys = identityFor(generation)
        return probe.copy(execution = ProbeExecution.Completed, methodVersion = maxOf(1, probe.methodVersion),
            session = CacheSessionIdentity(keys[0], keys[1], keys[2], keys[3]),
            qualification = if (wire[4] == 2L) CacheQualification.EvaluatedNonCaching else CacheQualification.EvaluatedEviction,
            qualificationMethodKey = wire[5], cacheBound = wire[6].toInt(), prefetchBound = wire[7].toInt())
    }
    fun preflight(generation: Long, policy: PublicationPolicy = PublicationPolicy.RequireQualifiedCache): TrackQualityReport? {
        val termination = localProbe?.assessment?.termination ?: 0
        if (termination in listOf(5, 6, 8, 10, 11, 12, 17, 18)) return TrackQualityReport(2, termination, 0, 0, 6)
        return if (policy == PublicationPolicy.AllowLocalConsistency || wireFor(generation)[4] in 2..3) null
            else TrackQualityReport(2, 0, 0, 0, 1)
    }
}

/** App-owned qualification boundary. No qualified physical-device records ship yet. */
fun interface CacheEvaluationProvider {
    fun snapshot(drive: Drive, generation: Long): CacheEvaluationBinding?
    fun evaluate(request: CacheEvaluationRequest): CacheEvaluationBinding? = snapshot(request.drive, request.generation)

    companion object {
        val Unavailable = CacheEvaluationProvider { _, _ -> null }
    }
}
