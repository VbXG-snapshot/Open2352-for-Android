// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.net

import org.open2352.player.rip.secure.ExtractionMode
import org.open2352.player.rip.secure.LocalConsistency
import org.open2352.player.rip.secure.PublicationPolicy
import org.open2352.player.rip.secure.VerificationCancellation
import org.open2352.player.rip.secure.VerificationOffset
import org.open2352.player.rip.verification.CaptureManifest
import org.open2352.player.rip.verification.PcmArtifact
import org.open2352.player.rip.verification.VerificationDatabase
import org.open2352.player.rip.verification.VerificationEligibility
import org.open2352.player.rip.verification.VerificationJobStore
import org.open2352.player.rip.verification.accuraterip.AccurateRip
import org.open2352.player.rip.verification.checkActive
import org.open2352.player.rip.verification.ctdb.Ctdb

/** A consent target, not a reusable permission. Only the private capture store supplies evidence. */
class Submission private constructor(internal val disc: Lookup, private val payloadSha256: String,
                                     internal val offset: Int) : Operation(disc.jobId, disc.database) {
    val key = sha("${disc.body}:$payloadSha256:$offset")
    override val body = disc.body.dropLast(1) +
        """, "key":"$key","consent":true,"source":"ORIGINAL","quality":"SECURE","complete":true,"offset":$offset,"payloadSha256":"$payloadSha256"}"""

    internal companion object {
        private val fieldsV1 = setOf("v", "generation", "ar", "ctdb", "offset", "mode", "policy", "source", "failed", "layout")
        // Position descriptors for two-channel audio (ADR 1, controls 0..3), including lead-out.
        private val descriptorV1 = Regex("(?:[1-9][0-9]?|170):1[6-9]:(?:0|[1-9][0-9]{0,5})")
        // RipEngine v1 stores TrackQualityReport.summary() plus consistency and evidence counts.
        // Only quality 1 is cache-qualified. Quality 5 can be published but never submitted.
        private val qualityV1 = Regex("quality=1, termination=0, reads=([1-9][0-9]{0,9}), recoveries=(0|[1-9][0-9]{0,9}), reason=-1;" +
            "consistency=([A-Za-z]{1,32});observed=(0|[1-9][0-9]{0,5});corrected=(0|[1-9][0-9]{0,5})")

        private fun secure(artifact: PcmArtifact): Boolean {
            val (reads, recoveries, consistency, observed, corrected) =
                qualityV1.matchEntire(artifact.quality)?.destructured ?: return false
            val count = reads.toIntOrNull() ?: return false
            val retries = recoveries.toIntOrNull() ?: return false
            if (count < 2 || retries > count || observed != corrected ||
                observed.toInt() > artifact.track.endLbaExclusive - artifact.track.beginLba) return false
            return if (observed == "0") consistency == LocalConsistency.NoObservedDiscrepancy.name
            else retries > 0 && consistency == LocalConsistency.RecoveredByLocalConsensus.name
        }

        /** Called only with a fresh acquire: it rehashes *all* PCM, including CRC-excluded edges. */
        fun derive(lease: VerificationJobStore.Lease, database: VerificationDatabase,
                   cancellation: VerificationCancellation): Submission? {
            val capture = CaptureManifest.parse(lease) ?: return null // v1 original, physical layout and selection
            val fields = capture.fields
            if (fields.keys != fieldsV1 || fields["failed"] != "0" ||
                fields["mode"] != ExtractionMode.SafeLocalConsistency.name ||
                PublicationPolicy.entries.none { it.name == fields["policy"] }) return null
            val generation = fields.getValue("generation").toLongOrNull() ?: return null
            if (generation < 0 || generation.toString() != fields["generation"]) return null
            val ar = fields.getValue("ar").toBooleanStrictOrNull() ?: return null
            val ctdb = fields.getValue("ctdb").toBooleanStrictOrNull() ?: return null
            if (!(if (database == VerificationDatabase.ACCURATE_RIP) ar else ctdb)) return null
            val offset = fields.getValue("offset").toIntOrNull() ?: return null
            if (offset !in -100000..100000 || offset.toString() != fields["offset"]) return null

            val layout = capture.layout
            val tracks = lease.tracks.sortedBy { it.track.number }
            val sources = tracks.associate { it.track.number to it.pcm }
            val selected = lease.selectedTracks.map { it.number }.toSet()
            if (VerificationEligibility(layout, selected, sources.keys, false).discBlock != null ||
                tracks.map { it.track } != layout.tracks || tracks.any { !secure(it) }) return null
            if (fields.getValue("layout").split('|').any { !descriptorV1.matches(it) }) return null
            val disc = try { Lookup(lease.jobId, database, layout) } catch (_: IllegalArgumentException) { return null }
            // Version the canonical payload independently of the server envelope. Keep per-job
            // identity in consent, not in the cross-job deduplication key; never include output paths.
            val evidence = buildString {
                appendLine("submission-v1:ORIGINAL:$database:${fields["layout"]}:$offset:${fields["mode"]}:${fields["policy"]}")
                for (artifact in tracks) {
                    val number = artifact.track.number
                    appendLine("$number:${artifact.length}:${artifact.sha256}:${artifact.quality}")
                    if (database == VerificationDatabase.ACCURATE_RIP) {
                        val sums = AccurateRip.checksum(layout, number, sources, VerificationOffset.Known(offset), cancellation)
                            ?: return null
                        appendLine("v1=${sums.v1}:v2=${sums.v2}")
                    }
                }
                if (database == VerificationDatabase.CTDB) {
                    if (offset !in -5880..5880) return null
                    appendLine("crc=${Ctdb.checksum(layout, sources, cancellation) ?: return null}")
                }
            }
            cancellation.checkActive()
            if (lease.expiresAtMillis <= System.currentTimeMillis()) return null
            return Submission(disc, sha(evidence), offset)
        }
    }
}
