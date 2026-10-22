// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.secure

import org.open2352.player.scsi.Drive
import org.open2352.player.scsi.ScsiException
import org.open2352.player.scsi.ScsiFault

/** Mirrors core read errors by name, not enum ordinal; JNI must explicitly map them. */
enum class ReadBoundaryError {
    NONE, INVALID_RANGE, SHORT_READ, TIMEOUT, TRANSPORT, PROTOCOL, MEDIUM,
    UNIT_ATTENTION, NO_MEDIA, REMOVED, CANCELLED, DEADLINE, MEMORY_LIMIT, STALE_IDENTITY
}

data class BoundaryReadResult(
    val error: ReadBoundaryError,
    val pcm: ByteArray? = null,
    val cause: ScsiException? = null,
    val dispatched: Boolean = false
)

/** Borrowed by one exclusive worker; does not own Drive or perform media retries.
 * All deadlines and clock values use the same monotonic milliseconds origin.
 * Generation invalidation is sticky, including a change observed after blocking I/O.
 */
class DriveReadBoundary(
    private val drive: Drive,
    private val mediaGeneration: Long,
    private val currentGeneration: () -> Long,
    private val nowMilliseconds: () -> Long
) {
    private var invalidated = false

    internal fun acceptsProgress(): Boolean = !invalidated && currentGeneration() == mediaGeneration
    internal fun progressTimeMilliseconds(): Long = nowMilliseconds()

    @JvmOverloads
    fun readOnce(lba: Int, sectors: Int, deadline: Long, maximumBytes: Long,
                 cancelled: Boolean, cancellationCheck: () -> Boolean = { cancelled }): BoundaryReadResult {
        if (currentGeneration() != mediaGeneration) invalidated = true
        if (invalidated) return BoundaryReadResult(ReadBoundaryError.STALE_IDENTITY)
        if (cancelled) return BoundaryReadResult(ReadBoundaryError.CANCELLED)
        if (lba < 0 || sectors !in 1..0xFFFFFF ||
            lba.toLong() + sectors > Int.MAX_VALUE || sectors.toLong() * 2352 > Int.MAX_VALUE) {
            return BoundaryReadResult(ReadBoundaryError.INVALID_RANGE)
        }
        val bytes = sectors.toLong() * 2352
        if (maximumBytes < bytes) return BoundaryReadResult(ReadBoundaryError.MEMORY_LIMIT)
        val now = nowMilliseconds()
        if (now < 0 || deadline <= now) return BoundaryReadResult(ReadBoundaryError.DEADLINE)
        // Recheck live state at the actual device-call boundary, after preparation.
        if (currentGeneration() != mediaGeneration) invalidated = true
        if (invalidated) return BoundaryReadResult(ReadBoundaryError.STALE_IDENTITY)
        if (cancellationCheck()) return BoundaryReadResult(ReadBoundaryError.CANCELLED)
        val dispatchTime = nowMilliseconds()
        if (dispatchTime < 0 || deadline <= dispatchTime) return BoundaryReadResult(ReadBoundaryError.DEADLINE)
        val remaining = minOf(deadline - dispatchTime, Int.MAX_VALUE.toLong()).toInt()
        var response = try {
            val pcm = drive.readCdOnce(lba, sectors, remaining)
            if (pcm.size.toLong() != bytes) BoundaryReadResult(ReadBoundaryError.SHORT_READ)
            else BoundaryReadResult(ReadBoundaryError.NONE, pcm)
        } catch (error: ScsiException) {
            if (error.invalidatesMediaSession()) invalidated = true
            BoundaryReadResult(classify(error), cause = error)
        }
        if (currentGeneration() != mediaGeneration) {
            invalidated = true
            response = BoundaryReadResult(ReadBoundaryError.STALE_IDENTITY, cause = response.cause)
        } else if (nowMilliseconds() >= deadline && response.error !in listOf(
                ReadBoundaryError.TRANSPORT, ReadBoundaryError.PROTOCOL, ReadBoundaryError.UNIT_ATTENTION,
                ReadBoundaryError.NO_MEDIA, ReadBoundaryError.REMOVED, ReadBoundaryError.CANCELLED,
                ReadBoundaryError.STALE_IDENTITY)) {
            response = BoundaryReadResult(ReadBoundaryError.DEADLINE, cause = response.cause)
        }
        return response.copy(dispatched = true)
    }

    private fun classify(error: ScsiException): ReadBoundaryError = when (error.fault) {
        ScsiFault.REMOVED -> ReadBoundaryError.REMOVED
        ScsiFault.CANCELLED -> ReadBoundaryError.CANCELLED
        ScsiFault.DEADLINE -> ReadBoundaryError.DEADLINE
        ScsiFault.SHORT_DATA -> ReadBoundaryError.SHORT_READ
        ScsiFault.TRANSPORT -> ReadBoundaryError.TRANSPORT
        ScsiFault.PROTOCOL, ScsiFault.RECOVERY, ScsiFault.UNKNOWN -> ReadBoundaryError.PROTOCOL
        ScsiFault.COMMAND -> when (error.senseKey()) {
            3 -> ReadBoundaryError.MEDIUM
            6 -> ReadBoundaryError.UNIT_ATTENTION
            2 -> if (error.asc() == 0x3A) ReadBoundaryError.NO_MEDIA else ReadBoundaryError.TIMEOUT
            else -> ReadBoundaryError.PROTOCOL
        }
    }
}
