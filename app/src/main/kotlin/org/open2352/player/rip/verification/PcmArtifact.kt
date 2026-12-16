// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification

import org.open2352.player.rip.secure.CompletedPcmAccess
import org.open2352.player.rip.secure.VerificationCancellation
import org.open2352.player.rip.secure.VerificationTrack
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.CancellationException

/** PCM access is scoped to the owning lease. Output references are never opened or deleted. */
class PcmArtifact internal constructor(
    val track: VerificationTrack,
    val length: Long,
    val sha256: String,
    val output: String,
    val quality: String,
    val pcm: CompletedPcmAccess
) {
    companion object {
        fun bytesForSectors(sectors: Long): Long {
            require(sectors in 0..Long.MAX_VALUE / 2352L)
            return sectors * 2352L
        }

        /** Call separately per volume, using zero for copies located elsewhere. */
        fun peakBytes(pcm: Long, repair: Long, encoding: Long, publication: Long): Long =
            longArrayOf(pcm, repair, encoding, publication).fold(0L) { sum, bytes ->
                require(bytes in 0..Long.MAX_VALUE - sum)
                sum + bytes
            }
    }
}

internal val VerificationTrack.pcmBytes: Long
    get() = PcmArtifact.bytesForSectors(endLbaExclusive.toLong() - beginLba)

internal fun VerificationCancellation.checkActive() {
    if (isCancelled()) throw CancellationException("PCM verification cancelled")
}

internal fun ByteArray.digestHex() = joinToString("") { "%02x".format(it) }

internal data class StoredTrack(val track: VerificationTrack, val length: Long, val sha256: String,
                                val output: String, val quality: String) {
    fun valid(dir: File, cancellation: VerificationCancellation): Boolean {
        val file = File(dir, "${track.number}.pcm")
        if (length != track.pcmBytes || !dir.containsEntry(file.name)) return false
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            if (input.channel.size() != length) return false
            val buffer = ByteArray(64 * 1024)
            while (true) {
                cancellation.checkActive()
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().digestHex() == sha256
    }
}

/** Exclusive synchronous sink for WriterPcmBatches, never for observations or retries. */
internal class PendingPcm(private val dir: File, val track: VerificationTrack) : Closeable {
    private val part = File(dir, "${track.number}.part")
    private val digest = MessageDigest.getInstance("SHA-256")
    private val stream = part.outputStream()
    private var written = 0L

    fun write(batch: ByteArray) {
        require(batch.isNotEmpty() && batch.size % 2352 == 0 && batch.size <= track.pcmBytes - written)
        stream.write(batch)
        digest.update(batch)
        written += batch.size
    }

    fun publish(output: String, quality: String): StoredTrack {
        check(written == track.pcmBytes) { "Incomplete PCM coverage" }
        require(output.isNotBlank())
        stream.fd.sync()
        stream.close()
        if (part.length() != written || !part.renameTo(File(dir, "${track.number}.pcm"))) {
            throw IOException("Cannot finalize PCM")
        }
        return StoredTrack(track, written, digest.digest().digestHex(), output, quality)
    }

    override fun close() {
        try { stream.close() } finally { part.delete() }
    }
}
