// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.remote

import android.os.Looper
import org.open2352.player.rip.RipCommitGate
import org.open2352.player.rip.secure.VerificationCancellation
import org.open2352.player.rip.verification.VerificationJobStore
import org.open2352.player.rip.verification.checkActive
import org.open2352.player.rip.verification.ctdb.Ctdb
import org.open2352.player.rip.verification.net.*
import org.open2352.player.rip.verification.publication.RepairCopyPublisher
import org.open2352.player.rip.verification.publication.RepairFormat
import java.io.File
import java.io.IOException

/** Blocking work for VerificationJobs.worker. Only Offer.confirm is UI-safe. No credentials,
 * consent, lease or session are persisted. There is deliberately no production transport. */
internal class RemoteRepairWorker private constructor(
    private val root: File, private val origin: String, private val clock: () -> Long,
    private val fixture: Fixture?
) {
    constructor(noBackupFilesDir: File, endpoint: String) : this(noBackupFilesDir, endpoint, System::currentTimeMillis, null)

    init { validateOrigin(origin) }

    companion object {
        internal fun mock(root: File, endpoint: String, token: String, clock: () -> Long,
                          exchange: (WireRequest) -> WireResponse): RemoteRepairWorker {
            require(token.matches(Regex("[A-Za-z0-9._~-]{32,128}")))
            return RemoteRepairWorker(root, endpoint, clock,
                Fixture(VerificationClient.mock(endpoint, token, clock, exchange), token, exchange))
        }
    }

    private class Fixture(val client: VerificationClient, val token: String, val exchange: (WireRequest) -> WireResponse)

    private fun checkWorker() = check(Looper.myLooper() != Looper.getMainLooper()) { "Worker thread required" }

    /** resultSha256 must come from independent trusted evidence, never the service response.
     * A null format offers verification only; a copy format authorizes that format for all tracks. */
    fun prepare(jobId: String, candidate: Ctdb.Entry, resultSha256: String, expiresAtMillis: Long,
                format: RepairFormat? = null, gate: RipCommitGate = RipCommitGate()): Offer {
        checkWorker()
        require(expiresAtMillis > clock())
        val stop = VerificationCancellation(gate::isCancelled)
        stop.checkActive()
        return checkNotNull(VerificationJobStore(root).acquire(jobId, stop)).use { lease ->
            require(expiresAtMillis <= lease.expiresAtMillis)
            val manifest = RepairManifest.prepare(lease, candidate, resultSha256, stop)
            require(expiresAtMillis > clock())
            Prepared(manifest, expiresAtMillis, format)
        }
    }

    /** Display this exact offer and call once with the user's decision. No permission can be
     * transferred to another worker, origin, format, job, purpose, digest or expiry. */
    interface Offer {
        val manifest: RepairManifest
        val endpoint: String
        val purpose: String
        val expiresAtMillis: Long
        val format: RepairFormat?
        fun confirm(accepted: Boolean): Session
    }

    private inner class Prepared(override val manifest: RepairManifest, override val expiresAtMillis: Long,
                                 override val format: RepairFormat?) : Offer {
        override val endpoint = origin
        override val purpose = "CTDB_REPAIR"
        private var decided = false

        @Synchronized override fun confirm(accepted: Boolean): Session {
            if (decided) throw SecurityException("Confirmation already used")
            decided = true
            if (!accepted || clock() >= expiresAtMillis) throw SecurityException("Repair not confirmed")
            return Approved(this, Consent.confirm(manifest.upload, endpoint, expiresAtMillis))
        }
    }

    interface Session {
        fun uploadOrResume(gate: RipCommitGate = RipCommitGate()): UploadStatus
        fun status(): UploadStatus
        fun cancel(): UploadStatus
        fun download(gate: RipCommitGate = RipCommitGate(), publisher: RepairCopyPublisher? = null): RepairDownload
    }

    private inner class Approved(private val offer: Offer, private val consent: Consent) : Session {
        private val manifest = offer.manifest
        private val op = manifest.upload
        private var closedForTransfer = false

        private fun transferClient(): VerificationClient? {
            val transport = authorize() ?: return null
            if (closedForTransfer) throw SecurityException("Repair confirmation consumed")
            return transport.client
        }

        private fun authorize(): Fixture? {
            checkWorker()
            if (!consent.permits(op, origin, clock())) throw SecurityException("Repair confirmation expired")
            return fixture
        }

        private fun <T> leased(gate: RipCommitGate, block: (VerificationJobStore.Lease, VerificationCancellation) -> T): T {
            val stop = VerificationCancellation(gate::isCancelled)
            stop.checkActive()
            return checkNotNull(VerificationJobStore(root).acquire(op.jobId, stop)).use { lease ->
                check(offer.expiresAtMillis <= lease.expiresAtMillis)
                stop.checkActive()
                block(lease, stop)
            }
        }

        // Serialize transfers. Signal the active gate from the UI before queuing a remote DELETE.
        @Synchronized override fun uploadOrResume(gate: RipCommitGate): UploadStatus {
            val client = transferClient() ?: return UploadStatus.NOT_AUTHORIZED
            return leased(gate) { lease, stop -> client.upload(op, consent, manifest.source(lease), stop) }
        }

        @Synchronized override fun cancel(): UploadStatus {
            val client = authorize()?.client ?: return UploadStatus.NOT_AUTHORIZED
            closedForTransfer = true // Even if the DELETE reply is lost, never send PCM again.
            return client.cancel(op, consent)
        }

        // VerificationClient has no status-only operation. Never use upload/download as a poll:
        // both can create a new session. Only the injected fixture is reachable here.
        override fun status(): UploadStatus {
            val transport = authorize() ?: return UploadStatus.NOT_AUTHORIZED
            val id = sha("${sha(transport.token)}:${op.jobId}")
            val request = WireRequest("GET", "/v1/uploads/$id", mapOf("Authorization" to "Bearer ${transport.token}",
                "Accept" to "application/json"), byteArrayOf())
            val response = transport.exchange(request)
            return response.stream.use { stream ->
                if (response.code != 200) throw IOException("Verification HTTP ${response.code}")
                val bytes = ByteArray(512)
                var used = 0
                while (true) {
                    val n = stream.read(bytes, used, bytes.size - used)
                    if (n < 0) break
                    used += n
                    if (n == 0 || used == bytes.size) throw IOException("Invalid session response")
                }
                authorize()
                Replies.session(bytes.decodeToString(0, used), id, op.size, clock()).status
            }
        }

        @Synchronized override fun download(gate: RipCommitGate, publisher: RepairCopyPublisher?): RepairDownload {
            val client = transferClient() ?: return RepairDownload(UploadStatus.NOT_AUTHORIZED)
            require((publisher == null) == (offer.format == null))
            return leased(gate) { lease, _ ->
                manifest.source(lease) // Recheck original evidence without opening a new upload stream.
                val publish = publisher?.let {
                    RepairPublication(it, manifest.layout.tracks.map { track -> track.number }.toSet(), true,
                        requireNotNull(offer.format), lease)
                }
                client.downloadResult(op, consent, manifest.expected, root, gate, publish).also {
                    // Partial publication is irreversible too. A new copy needs new confirmation.
                    if (it.verified) closedForTransfer = true
                }
            }
        }
    }
}
