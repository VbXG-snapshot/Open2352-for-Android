// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.scsi

import org.open2352.player.rip.verification.DiscSnapshot

/** Only SINGLE is evidence. STALE means the installed medium is no longer safe to use. */
internal enum class SessionProof { SINGLE, MULTIPLE, MALFORMED, UNSUPPORTED, FAILED, SKIPPED, STALE }

/** MMC READ TOC/PMA/ATIP, MSF=0. Format 1 reports the first track of the last
 * complete session, not the complete disc layout. Never use it as a disc identifier. */
internal object SessionInfo {
    fun candidate(snapshot: DiscSnapshot): Boolean = snapshot.layout != null && snapshot.firstTrack == 1 &&
        snapshot.descriptors.first().startLba == 0 && snapshot.descriptors.all {
            it.reserved0 == 0 && it.reserved3 == 0 && it.adrControl in 0x10..0x13
        }

    fun parse(data: ByteArray?, snapshot: DiscSnapshot): SessionProof {
        if (data == null || data.size != 12 || data[0].toInt() != 0 || data[1].toInt() != 10 ||
            data[4].toInt() != 0 || data[7].toInt() != 0 || data[2].toInt() != 1 ||
            data[3].toInt() !in 1..99 || (data[5].toInt() and 0xf0) != 0x10) return SessionProof.MALFORMED
        if (data[3].toInt() != 1) return SessionProof.MULTIPLE
        val first = snapshot.descriptors.first()
        if (data[5].toInt() != first.adrControl || data[6].toInt() != first.number ||
            (8..11).any { data[it].toInt() != 0 }) return SessionProof.STALE
        return SessionProof.SINGLE
    }

    fun matches(data: ByteArray?, snapshot: DiscSnapshot): SessionProof {
        if (data == null || data.size !in 20..804 ||
            ((data[0].toInt() and 255) shl 8) + (data[1].toInt() and 255) + 2 != data.size) return SessionProof.MALFORMED
        val observed = Toc.parse(data).discSnapshot
        // DiscSnapshot.layout excludes data-only media. A complete different TOC is
        // contradictory evidence even when it is not eligible for audio verification.
        if (!observed.responseComplete || observed.reportedLeadOutLba == null) return SessionProof.MALFORMED
        return if (observed.firstTrack == snapshot.firstTrack && observed.lastTrack == snapshot.lastTrack &&
            observed.descriptors == snapshot.descriptors) SessionProof.SINGLE else SessionProof.STALE
    }
}
