// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification

import java.util.Collections
import org.open2352.player.rip.secure.VerificationDiscLayout
import org.open2352.player.rip.secure.VerificationTrack

/** All eight format-0 bytes, including the unmasked ADR/control and reserved bytes. */
data class TocDescriptor(
    val reserved0: Int, val adrControl: Int, val number: Int, val reserved3: Int, val startLba: Int
) {
    val isLeadOut: Boolean get() = number == 0xAA
    val audio: Boolean get() = !isLeadOut && adrControl and 4 == 0
}

/**
 * Format 0 supplies INDEX 01 boundaries, including mixed-mode physical numbering.
 * A structural layout is not authorization to compute any protocol ID: session gaps
 * require separate session evidence, INDEX 00 and HTOA require index evidence.
 * Drive currently acquires neither full TOC nor subchannel indices. Do not infer
 * them, read before track one or extend audio through data or past lead-out.
 */
class DiscSnapshot internal constructor(
    val firstTrack: Int,
    val lastTrack: Int,
    val responseComplete: Boolean,
    descriptors: List<TocDescriptor>
) {
    val descriptors: List<TocDescriptor> = Collections.unmodifiableList(ArrayList(descriptors))
    val audioTrackNumbers: List<Int> = Collections.unmodifiableList(
        this.descriptors.filter { it.audio }.map { it.number }
    )
    val reportedLeadOutLba: Int? = this.descriptors.lastOrNull { it.isLeadOut }?.startLba
    val leadOutLba: Int = reportedLeadOutLba?.takeUnless { it == 0 } ?: this.descriptors.lastOrNull()?.startLba ?: 0
    val layout: VerificationDiscLayout? = validatedLayout()

    private fun validatedLayout(): VerificationDiscLayout? {
        if (!responseComplete || firstTrack !in 1..99 || lastTrack !in firstTrack..99 ||
            descriptors.size != lastTrack - firstTrack + 2 || !descriptors.last().isLeadOut ||
            audioTrackNumbers.isEmpty()) return null
        val tracks = descriptors.zipWithNext().mapIndexed { index, (current, next) ->
            if (current.number != firstTrack + index || current.startLba < 0 ||
                next.startLba <= current.startLba) return null
            VerificationTrack(current.number, current.startLba, next.startLba, current.audio)
        }
        return VerificationDiscLayout(tracks, leadOutLba)
    }
}
