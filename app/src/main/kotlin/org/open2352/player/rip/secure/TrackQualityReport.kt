// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.secure

enum class PublicationPolicy(val wireId: Int) {
    AllowLocalConsistency(0), RequireQualifiedCache(1);
    companion object { fun fromWire(id: Int): PublicationPolicy = entries.firstOrNull { it.wireId == id }
        ?: throw IllegalArgumentException("Unknown publication policy: $id") }
}
enum class LocalConsistency(val wireId: Int) { Unresolved(0), NoObservedDiscrepancy(1), RecoveredByLocalConsensus(2) }
enum class BitPerfect(val wireId: Int) { UNVERIFIED(0) }
enum class ExternalVerificationStatus(val wireId: Int) { NOT_PERFORMED(0) }
enum class RecoveryBasis(val wireId: Int) { None(0), LocalObservations(1), QualifiedEpochs(2) }

enum class ExtractionMode(val wireId: Int) {
    SafeLocalConsistency(0), FastReadOnly(1), ComparisonUnverified(2);
    companion object { fun fromWire(id: Int): ExtractionMode = entries.singleOrNull { it.wireId == id }
        ?: throw IllegalArgumentException("Unknown extraction mode: $id") }
}
enum class ComparisonResult { MATCH, MISMATCH, NOT_RUN }

/** Numeric wire fields are validated here, never interpreted as physical certification. */
data class TrackQualityReport(val quality: Int, val termination: Int, val reads: Int,
                               val recoveries: Int, val reason: Int, val allCompared: Boolean = false,
                               val audioErrors: AudioErrorEvidence = AudioErrorEvidence(),
                               val publicationPolicy: PublicationPolicy = PublicationPolicy.AllowLocalConsistency,
                               val cacheAssessment: CacheAssessment = CacheAssessment(),
                               val extractionCacheState: Int = 0) {
    val bitPerfect = BitPerfect.UNVERIFIED
    val externalVerification = ExternalVerificationStatus.NOT_PERFORMED
    val consistency: LocalConsistency get() = when {
        termination != 0 || quality !in listOf(1, 5) || (quality == 5 && !allCompared) -> LocalConsistency.Unresolved
        audioErrors.unlocalizedDiscrepancies > 0 || !audioErrors.hasPositionBasis() -> LocalConsistency.Unresolved
        audioErrors.correctedLbas.isNotEmpty() && audioErrors.recoveryBasis !in
            listOf(RecoveryBasis.LocalObservations, RecoveryBasis.QualifiedEpochs) -> LocalConsistency.Unresolved
        audioErrors.observedLbas.isEmpty() -> LocalConsistency.NoObservedDiscrepancy
        audioErrors.correctedLbas.containsAll(audioErrors.observedLbas) -> LocalConsistency.RecoveredByLocalConsensus
        else -> LocalConsistency.Unresolved
    }
    fun mayPublish(policy: PublicationPolicy): Boolean = termination == 0 && consistency != LocalConsistency.Unresolved &&
        (policy != PublicationPolicy.RequireQualifiedCache ||
            audioErrors.correctedLbas.all { it in audioErrors.qualifiedResolvedLbas }) &&
        (quality == 1 || (policy == PublicationPolicy.AllowLocalConsistency && quality == 5 &&
            allCompared && reads >= 2 && consistency != LocalConsistency.Unresolved))
    init { require(extractionCacheState in 0..3); require(quality in 0..5 && termination in 0..18 && reads >= 0 && recoveries >= 0 && reason in -1..6) }
    fun mayPublish(explicitFast: Boolean): Boolean = termination == 0 &&
        if (explicitFast) quality == 0 else quality == 1
    fun mayPublish(mode: ExtractionMode): Boolean = when (mode) {
        ExtractionMode.SafeLocalConsistency -> mayPublish(false)
        ExtractionMode.FastReadOnly -> mayPublish(true)
        ExtractionMode.ComparisonUnverified -> termination == 0 && quality == 5 && allCompared && reads >= 2
    }
    fun summary(context: android.content.Context): String = when (quality) {
        5 -> context.getString(org.open2352.player.R.string.rip_quality_comparison_fmt, reads)
        0 -> context.getString(org.open2352.player.R.string.rip_quality_fast_fmt, reads)
        1 -> context.getString(org.open2352.player.R.string.rip_quality_safe_fmt, reads, recoveries)
        4 -> context.getString(org.open2352.player.R.string.rip_quality_cancelled)
        else -> if (reason == 1) context.getString(org.open2352.player.R.string.rip_quality_cache_unknown)
            else context.getString(org.open2352.player.R.string.rip_quality_failed_fmt, quality, termination)
    }

    val comparisonResult: ComparisonResult get() = when {
        audioErrors.observedLbas.isNotEmpty() -> ComparisonResult.MISMATCH
        allCompared -> ComparisonResult.MATCH
        else -> ComparisonResult.NOT_RUN
    }

    /** Worker diagnostics remain resource-independent; UI formats the value using its Context. */
    fun summary(): String = "quality=$quality, termination=$termination, reads=$reads, recoveries=$recoveries, reason=$reason"
}
