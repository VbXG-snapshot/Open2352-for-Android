// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification

import org.open2352.player.rip.secure.VerificationDiscLayout

/** Release gates, not preferences. No backend response or user option grants upstream access. */
enum class VerificationDatabase(
    val lookupAllowed: Boolean = false,
    val submissionAllowed: Boolean = false,
    val recoveryAllowed: Boolean = false
) {
    CTDB
}

/** Inputs are physical track numbers. Only published, closed, digest-checked PCM is ready.
 * A null block permits the local operation, never network access or original publication. */
class VerificationEligibility(layout: VerificationDiscLayout?, selected: Set<Int>, ready: Set<Int>,
                              private val cancelled: Boolean) {
    enum class Block { CANCELLED, LAYOUT, NOT_SELECTED, COVERAGE, CANDIDATE, CONSENT, LICENSE, DERIVED, EVIDENCE }

    private val audio = layout?.tracks?.filter { it.audio }?.map { it.number }.orEmpty()
    private val picks = selected.toSet()
    private val complete = ready.toSet()
    private val common = when {
        cancelled -> Block.CANCELLED
        audio.isEmpty() || audio.distinct().size != audio.size || !audio.containsAll(picks) -> Block.LAYOUT
        else -> null
    }

    fun trackBlock(number: Int): Block? = common ?: when (number) {
        !in picks -> Block.NOT_SELECTED
        !in complete -> Block.COVERAGE
        else -> null
    }

    val discBlock: Block? = common ?: when {
        picks != audio.toSet() -> Block.NOT_SELECTED
        complete != picks -> Block.COVERAGE
        else -> null
    }

    fun repairBlock(eligibleCandidate: Boolean, confirmed: Boolean): Block? = discBlock ?: when {
        !eligibleCandidate -> Block.CANDIDATE
        !confirmed -> Block.CONSENT
        else -> null
    }

    fun submissionBlock(licensed: Boolean, confirmed: Boolean, original: Boolean,
                        protocolEvidenceComplete: Boolean): Block? = discBlock ?: when {
        !licensed || !VerificationDatabase.CTDB.submissionAllowed -> Block.LICENSE
        !confirmed -> Block.CONSENT
        !original -> Block.DERIVED
        !protocolEvidenceComplete -> Block.EVIDENCE
        else -> null
    }
}
