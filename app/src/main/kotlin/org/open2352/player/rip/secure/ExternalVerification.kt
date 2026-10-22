// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.secure

import java.io.InputStream

/** Sector boundaries, including data tracks when supplied; never inferred from a WAV hash. */
data class VerificationTrack(val number: Int, val beginLba: Int, val endLbaExclusive: Int, val audio: Boolean)
class VerificationDiscLayout(tracks: Collection<VerificationTrack>, val leadOutLba: Int) {
    val tracks: List<VerificationTrack> = java.util.Collections.unmodifiableList(ArrayList(tracks))
}

/** Signed stereo-sample-frame offset. Unknown is not a zero-offset assertion. */
sealed interface VerificationOffset {
    data object Unknown : VerificationOffset
    data class Known(val sampleFrames: Int) : VerificationOffset
}

/** Completed 44.1 kHz, stereo, signed 16-bit little-endian PCM, without container bytes.
 * The requester owns the capability lifetime; the verifier closes every stream it opens.
 * A future verifier must honour cancellation during reads and must not retain this capability.
 */
fun interface CompletedPcmAccess { fun open(): InputStream }
fun interface VerificationCancellation { fun isCancelled(): Boolean }

/** Optional future input. No device access, ownership transfer or protocol checksum is implied.
 * A whole-disc request has trackNumber=null; coverage must still be stated by the result.
 */
data class ExternalVerificationRequest(
    val layout: VerificationDiscLayout,
    val trackNumber: Int?,
    val offset: VerificationOffset,
    val pcm: CompletedPcmAccess,
    val cancellation: VerificationCancellation
)

data class VerificationCoverage(val beginLba: Int, val endLbaExclusive: Int)
data class VerificationReference(val protocol: String, val version: String,
                                 val coverage: VerificationCoverage)

/** External evidence only: never authorizes publication, cache epochs or local corrections.
 * Matched/Mismatched reserve a future protocol-specific comparison, not bit-perfect certification.
 * Future repair must be a separate provenance-preserving stage.
 */
sealed interface ExternalVerificationResult {
    data object NotPerformed : ExternalVerificationResult
    data class Unavailable(val reference: VerificationReference? = null) : ExternalVerificationResult
    data class NoReference(val reference: VerificationReference) : ExternalVerificationResult
    data class Matched(val reference: VerificationReference) : ExternalVerificationResult
    data class Mismatched(val reference: VerificationReference) : ExternalVerificationResult
    /** A future verifier reports cancellation explicitly, not as a mismatch or local read failure. */
    data class Failed(val reason: Failure, val reference: VerificationReference? = null) : ExternalVerificationResult
    enum class Failure { Cancelled, VerificationFailed }
}

fun interface ExternalVerifier {
    fun verify(request: ExternalVerificationRequest?): ExternalVerificationResult
}

/** Offline production default. Deliberately has no I/O, client, executor or PCM dependency.
 * Even a cancelled request is NotPerformed: no verification has started and no input is accessed.
 */
object NotPerformedExternalVerifier : ExternalVerifier {
    override fun verify(request: ExternalVerificationRequest?): ExternalVerificationResult =
        ExternalVerificationResult.NotPerformed
}
