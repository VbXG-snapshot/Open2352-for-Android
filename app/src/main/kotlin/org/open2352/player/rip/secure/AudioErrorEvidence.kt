// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.secure

/** Observed PCM discrepancies at sector addresses; never a physical disc diagnosis.
 * Corrected addresses require replacement comparison confirmation at that same address.
 * Resolution retains local/qualified provenance and is not correction until publication.
 */
class AudioErrorEvidence @JvmOverloads constructor(observed: Collection<Int> = emptySet(), corrected: Collection<Int> = emptySet(),
    val recoveryBasis: RecoveryBasis = RecoveryBasis.None,
    val trackBeginLba: Int? = null, val trackEndLbaExclusive: Int? = null,
    val unlocalizedDiscrepancies: Int = 0,
    localResolved: Collection<Int> = if (recoveryBasis == RecoveryBasis.LocalObservations) corrected else emptySet(),
    qualifiedResolved: Collection<Int> = if (recoveryBasis == RecoveryBasis.QualifiedEpochs) corrected else emptySet()) {
    private fun immutable(values: Collection<Int>): Set<Int> = if (values is CompactLbaSet) values
        else java.util.Collections.unmodifiableSet(HashSet(values))
    val localResolvedLbas: Set<Int> = immutable(localResolved)
    val qualifiedResolvedLbas: Set<Int> = immutable(qualifiedResolved)
    val localPositions: Set<Int> get() = localResolvedLbas
    val qualifiedPositions: Set<Int> get() = qualifiedResolvedLbas
    fun hasPositionBasis(): Boolean = correctedLbas.all { (it in localResolvedLbas) xor (it in qualifiedResolvedLbas) }
    companion object {
        /** Internal ownership transfer; arrays are never exposed or mutated afterwards. */
        internal fun compact(begin: Int, end: Int, bytes: ByteArray, basis: RecoveryBasis = RecoveryBasis.LocalObservations): AudioErrorEvidence {
            val width = (end - begin + 7) / 8
            require(bytes.size == width * 2)
            return AudioErrorEvidence(CompactLbaSet(begin, end, bytes, 0), CompactLbaSet(begin, end, bytes, width), basis, begin, end)
        }
    }
    /** Local resolution is counted as corrected only after this track is published. */
    fun correctedCountForPublication(published: Boolean): Int = if (published) correctedLbas.size else 0
    val observedLbas: Set<Int> = if (observed is CompactLbaSet) observed else java.util.Collections.unmodifiableSet(HashSet(observed))
    val correctedLbas: Set<Int> = if (corrected is CompactLbaSet) corrected else java.util.Collections.unmodifiableSet(HashSet(corrected))
    init {
        require(observedLbas.all { it >= 0 })
        require(observedLbas.containsAll(correctedLbas))
        require(correctedLbas.containsAll(localResolvedLbas) && correctedLbas.containsAll(qualifiedResolvedLbas))
        require(localResolvedLbas.none { it in qualifiedResolvedLbas })
        require(unlocalizedDiscrepancies >= 0)
        require((trackBeginLba == null) == (trackEndLbaExclusive == null))
        if (trackBeginLba != null && trackEndLbaExclusive != null) {
            require(trackBeginLba >= 0 && trackEndLbaExclusive > trackBeginLba)
            require(observedLbas.all { it >= trackBeginLba && it < trackEndLbaExclusive })
        }
    }
}
