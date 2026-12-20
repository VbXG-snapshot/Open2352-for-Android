// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.remote

import org.open2352.player.rip.secure.CompletedPcmAccess
import org.open2352.player.rip.secure.VerificationCancellation
import org.open2352.player.rip.secure.VerificationDiscLayout
import org.open2352.player.rip.verification.CaptureManifest
import org.open2352.player.rip.verification.PcmArtifact
import org.open2352.player.rip.verification.VerificationJobStore
import org.open2352.player.rip.verification.checkActive
import org.open2352.player.rip.verification.ctdb.Ctdb
import org.open2352.player.rip.verification.digestHex
import org.open2352.player.rip.verification.net.ExpectedRepair
import org.open2352.player.rip.verification.net.Upload
import org.open2352.player.rip.verification.net.sha
import java.io.IOException
import java.io.InputStream
import java.io.SequenceInputStream
import java.security.MessageDigest
import java.util.Enumeration

/** Immutable local evidence. Only Upload's closed wire schema leaves the worker; no paths,
 * device, quality strings, raw capture metadata or reference records are sent. */
internal class RepairManifest private constructor(
    val jobId: String, val metadataSha256: String, val size: Long, val inputSha256: String,
    val tocId: String, val crc32: Long, val confidence: Int, val resultSha256: String,
    val manifestSha256: String, val layout: VerificationDiscLayout
) {
    val upload = Upload(jobId, size, inputSha256, manifestSha256)
    val expected = ExpectedRepair(layout, Ctdb.Entry(tocId, crc32, confidence), manifestSha256, resultSha256)

    companion object {
        fun prepare(lease: VerificationJobStore.Lease, candidate: Ctdb.Entry, resultSha256: String,
                    stop: VerificationCancellation): RepairManifest {
            val capture = requireNotNull(CaptureManifest.parse(lease))
            val layout = capture.layout
            require(capture.fields["ctdb"] == "true" && capture.fields["failed"] == "0")
            // Only ADR=1 position descriptors for two-channel audio, including the lead-out.
            require(capture.fields.getValue("layout").split('|').all { it.substringAfter(':').substringBefore(':').toInt() in 16..19 })
            require(candidate.tocId == Ctdb.tocId(layout) && candidate.confidence >= 2 && candidate.crc32 in 0..0xffffffffL)
            require(resultSha256.matches(Regex("[a-f0-9]{64}")))
            val tracks = ordered(lease, layout)
            val size = tracks.sumOf { it.length }
            require(size in 30L * 2352..1073741824L)
            val metadata = sha(lease.metadata)
            val input = hashPcm(tracks, stop)
            val binding = binding(lease.jobId, metadata, size, input, candidate, resultSha256, tracks)
            return RepairManifest(lease.jobId, metadata, size, input, candidate.tocId, candidate.crc32,
                candidate.confidence, resultSha256, binding, layout)
        }

        private fun ordered(lease: VerificationJobStore.Lease, layout: VerificationDiscLayout): List<PcmArtifact> {
            require(lease.canProcessIndependently()) { VerificationJobStore.LEGACY_BLOCK }
            require(lease.selectedTracks.toSet() == layout.tracks.toSet())
            val tracks = lease.tracks.sortedBy { it.track.number }
            require(tracks.map { it.track } == layout.tracks)
            return tracks
        }

        // Fixed ASCII alphabet and field order. Never use locale-dependent formatting or data class toString().
        private fun binding(job: String, metadata: String, size: Long, input: String, ref: Ctdb.Entry,
                            result: String, tracks: List<PcmArtifact>) = sha(buildString {
            append("v1:CTDB_REPAIR:$job:$metadata:$size:$input:${ref.tocId}:${ref.crc32}:${ref.confidence}:$result")
            for (item in tracks) append(":${item.track.number}:${item.length}:${item.sha256}")
        })

        private fun hashPcm(tracks: List<PcmArtifact>, stop: VerificationCancellation): String {
            val disc = MessageDigest.getInstance("SHA-256")
            val part = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(64 * 1024)
            for (track in tracks) {
                stop.checkActive()
                track.pcm.open().use { stream ->
                    var left = track.length
                    while (left > 0) {
                        stop.checkActive()
                        val n = stream.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                        if (n <= 0) throw IOException("Incomplete captured PCM")
                        disc.update(buffer, 0, n)
                        part.update(buffer, 0, n)
                        left -= n
                    }
                    if (stream.read() != -1 || part.digest().digestHex() != track.sha256) throw IOException("Captured PCM changed")
                }
            }
            stop.checkActive()
            return disc.digest().digestHex()
        }
    }

    /** acquire() already checked each track against the current checkpoint. Rebind those
     * exact track digests to the approved checkpoint before any request or publication. */
    fun source(lease: VerificationJobStore.Lease): CompletedPcmAccess {
        val tracks = ordered(lease, layout)
        val actual = binding(lease.jobId, sha(lease.metadata), tracks.sumOf { it.length }, inputSha256,
            expected.candidate, resultSha256, tracks)
        check(actual == manifestSha256) { "Capture no longer matches confirmation" }
        return CompletedPcmAccess {
            val iterator = tracks.iterator()
            SequenceInputStream(object : Enumeration<InputStream> {
                override fun hasMoreElements() = iterator.hasNext()
                override fun nextElement() = iterator.next().pcm.open()
            })
        }
    }
}
