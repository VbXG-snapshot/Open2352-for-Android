// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.secure

/** Explicit stable IDs, not ordinals. Probe completion is not qualification. */
enum class ProbeExecution(val wireId: Int) { NotRun(0), Completed(1), Incomplete(2), Failed(3), Cancelled(4) }
enum class CacheStrategy(val wireId: Int) { None(0), HeuristicRemoteRead(1), QualifiedNonCaching(2), QualifiedEviction(3) }
enum class CacheQualification(val wireId: Int) { Unknown(0), EvaluatedNonCaching(2), EvaluatedEviction(3) }
data class CacheSessionIdentity(val deviceKey: Long, val firmwareKey: Long, val bridgeKey: Long, val mediaGeneration: Long)
data class ProbeBudgetConsumption(val elapsedMs: Long = 0, val sectors: Long = 0, val commands: Int = 0) {
    init { require(elapsedMs >= 0 && sectors >= 0 && commands >= 0) }
}
data class CacheClues(val matchingPcm: Boolean = false, val timingSamples: Int = 0,
    val discrepantTargets: Int = 0, val skippedTargets: Int = 0) {
    init { require(timingSamples >= 0 && discrepantTargets >= 0 && skippedTargets >= 0) }
}
/** Immutable session-bound result; absent qualification is a normal outcome, not null.
 * Trusted evaluator supplies qualification: timings and identical PCM never establish it.
 * Zero device/firmware keys may bind ephemeral sessions but cannot qualify them.
 */
data class CacheAssessment(val execution: ProbeExecution = ProbeExecution.NotRun,
    val methodVersion: Int = 0, val session: CacheSessionIdentity? = null,
    val consumed: ProbeBudgetConsumption = ProbeBudgetConsumption(), val clues: CacheClues = CacheClues(),
    val suggestedStrategy: CacheStrategy = CacheStrategy.None,
    val qualification: CacheQualification = CacheQualification.Unknown,
    val qualificationMethodKey: Long = 0, val cacheBound: Int = 0, val prefetchBound: Int = 0,
    val termination: Int = 0) {
    init { require(methodVersion >= 0 && qualificationMethodKey >= 0 && cacheBound in 0..4096 && prefetchBound in 0..4096 && termination in 0..18) }
    fun qualifiedFor(expected: CacheSessionIdentity): Boolean {
        if (execution != ProbeExecution.Completed || termination != 0 || methodVersion == 0 ||
            session != expected || qualificationMethodKey <= 0 || expected.deviceKey <= 0 ||
            expected.firmwareKey <= 0 || expected.bridgeKey <= 0 || expected.mediaGeneration <= 0) return false
        return when (qualification) {
            CacheQualification.Unknown -> false
            CacheQualification.EvaluatedNonCaching -> cacheBound == 0 && prefetchBound == 0
            CacheQualification.EvaluatedEviction -> cacheBound > 0 && cacheBound.toLong() + prefetchBound + 32 <= 4096
        }
    }
}
