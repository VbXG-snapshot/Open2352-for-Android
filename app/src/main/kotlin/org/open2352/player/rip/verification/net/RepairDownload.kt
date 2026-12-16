// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.net

import org.open2352.player.rip.RipCommitGate
import org.open2352.player.rip.secure.CompletedPcmAccess
import org.open2352.player.rip.secure.VerificationDiscLayout
import org.open2352.player.rip.verification.ctdb.Ctdb
import org.open2352.player.rip.verification.digestHex
import org.open2352.player.rip.verification.pcmBytes
import org.open2352.player.rip.verification.publication.*
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.UUID

class RepairPublication(val publisher: RepairCopyPublisher, allowedTracks: Set<Int>, val confirmed: Boolean,
                        val format: RepairFormat, val accurateRip: AccurateRipCheck? = null) {
    internal val tracks = allowedTracks.toSet()
}

class RepairDownload internal constructor(val status: UploadStatus, val verified: Boolean = false,
                                          val publication: RepairCopyResult? = null)

/** Trusted local evidence only. The expected digest covers the entire headerless, stereo
 * signed 16-bit LE 44100 Hz disc in TOC order, including bytes omitted by the CTDB CRC. */
class ExpectedRepair(val layout: VerificationDiscLayout, val candidate: Ctdb.Entry,
                     val manifestSha256: String, val resultSha256: String) {
    internal fun validate(op: Upload, publish: RepairPublication?) {
        require(op.manifestSha256 == manifestSha256 && resultSha256.matches(Regex("[0-9a-f]{64}")))
        require(candidate.confidence >= 2 && candidate.tocId == Ctdb.tocId(layout))
        require(layout.tracks.sumOf { it.pcmBytes } == op.size)
        if (publish != null) require(publish.confirmed && publish.tracks == layout.tracks.map { it.number }.toSet())
    }

    internal fun checkHeaders(headers: Map<String, String>, size: Long) {
        fun header(name: String) = headers.entries.filter { it.key.equals(name, true) }.singleOrNull()?.value
        valid(header("Content-Type") == "application/octet-stream" && header("Content-Length") == size.toString() &&
            header("X-Result-SHA256") == resultSha256 && header("Cache-Control") == "no-store")
        valid(headers.none { (name, value) -> name.equals("Transfer-Encoding", true) ||
            (name.equals("Content-Encoding", true) && value != "identity") })
    }

    internal fun receive(scratch: File, gate: RipCommitGate, publish: RepairPublication?, active: () -> Unit,
                         download: ((InputStream) -> Unit) -> Unit): RepairCopyResult? {
        val dir = File(scratch, UUID.randomUUID().toString())
        if (!dir.mkdir()) throw IOException("Cannot allocate private download directory")
        try {
            val files = layout.tracks.associate { it.number to File(dir, "${it.number}.pcm") }
            download { input ->
                val buffer = ByteArray(65536)
                for (track in layout.tracks) {
                    active()
                    files.getValue(track.number).outputStream().use { output ->
                        var left = track.pcmBytes
                        while (left > 0) {
                            active()
                            val n = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                            active()
                            valid(n > 0)
                            output.write(buffer, 0, n)
                            left -= n
                        }
                    }
                }
                active()
                valid(input.read() == -1)
            }
            // Hash the closed files, not a transport buffer. Ctdb reads all tracks in layout order.
            val digest = MessageDigest.getInstance("SHA-256")
            val sources = files.mapValues { (_, file) -> CompletedPcmAccess { DigestInputStream(file.inputStream(), digest) } }
            valid(Ctdb.checksum(layout, sources) { active(); false } == candidate.crc32)
            valid(digest.digest().digestHex() == resultSha256)
            active()
            return publish?.publisher?.publish(RepairCopyRequest(layout, files, publish.tracks, candidate,
                true, publish.confirmed, publish.format, publish.accurateRip), gate)
        } finally { dir.deleteRecursively() }
    }
}
