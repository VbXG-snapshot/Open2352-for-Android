// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.publication

import android.system.OsConstants
import java.io.File
import java.io.IOException
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import org.open2352.player.rip.*
import org.open2352.player.rip.secure.*
import org.open2352.player.rip.verification.CaptureManifest
import org.open2352.player.rip.verification.VerificationEligibility
import org.open2352.player.rip.verification.digestHex
import org.open2352.player.rip.verification.accuraterip.AccurateRip
import org.open2352.player.rip.verification.checkActive
import org.open2352.player.rip.verification.ctdb.Ctdb
import org.open2352.player.rip.verification.ctdb.CtdbOffsetResolver
import org.open2352.player.rip.verification.ctdb.CtdbParity
import org.open2352.player.rip.verification.ctdb.CtdbWindow
import org.open2352.player.rip.verification.ctdb.directToc
import org.open2352.player.rip.verification.pcmBytes
import org.open2352.player.rip.verification.repair.CtdbRecovery
import org.open2352.player.rip.verification.repair.CtdbRecovery.Patch

enum class RepairFormat(val extension: String) { WAV("wav"), FLAC("flac") }

/** One pressing from AccurateRip.parseDbar for this layout, never mixed across pressings. */
data class AccurateRipCheck(val offset: VerificationOffset.Known, val pressing: List<AccurateRip.DbarTrack>,
                            val alternatives: List<List<AccurateRip.DbarTrack>> = emptyList())

/** The caller holds the private, immutable repaired files for the duration of publish.
 * allowedTracks is the selection authorized by the original complete job, not file discovery. */
data class RepairCopyRequest(
    val layout: VerificationDiscLayout,
    val repaired: Map<Int, File>,
    val allowedTracks: Set<Int>,
    val candidate: Ctdb.Entry,
    val eligibleCandidate: Boolean,
    val confirmed: Boolean,
    val format: RepairFormat,
    val accurateRip: AccurateRipCheck? = null
)

/** Present only after re-reading and validating every closed track. Null trackCrcs
 * means the selected reference supplied no independent track-level checks. */
data class RepairVerification(
    val recordId: Long?, val offsetFrames: Int, val xmlStride: Int, val npar: Int,
    val beforeCrc: Long, val afterCrc: Long, val trackCrcs: List<Long>?, val patches: List<Patch>,
    val startByte: Long, val endExclusive: Long, val totalBytes: Long
)

/** Commits are per track. Persist outputs even on cancellation or a later I/O failure. */
data class RepairCopyResult(val outputs: Map<Int, RipTrackOutput>, val cancelled: Boolean, val failure: Exception?,
                            val verification: RepairVerification? = null) {
    internal val publicationHint: String? get() = (failure as? LinkRejected)?.hint
}

/** Only failures known not to have installed a directory entry may roll back an intent. */
private class LinkRejected(val hint: String?, cause: Throwable? = null) :
    IOException(hint ?: "Cannot publish repair without replacement", cause)

private data class RecoveryEvidence(val report: RepairVerification, val matrix: ByteArray,
                                    val originals: Map<Int, ByteArray>, val expiresAtMillis: Long)

/** Reverse exactly the proposed XORs on the closed copy, in memory, then compare to
 * captured SHA-256. This checks even the excluded edges, independently of the writer. */
internal fun verifyClosedRepair(layout: VerificationDiscLayout, sources: Map<Int, CompletedPcmAccess>,
                                offsetFrames: Int, matrix: ByteArray, trackCrcs: List<Long>?,
                                originals: Map<Int, ByteArray>, patches: List<Patch>,
                                cancellation: VerificationCancellation): Map<Int, ByteArray> {
    require(CtdbRecovery.syndrome(layout, sources, offsetFrames, cancellation)?.contentEquals(matrix) == true) {
        "CTDB syndrome mismatch"
    }
    if (trackCrcs != null) require(Ctdb.trackCrcs(layout, sources, offsetFrames, cancellation) == trackCrcs) {
        "CTDB track CRC mismatch"
    }
    val window = requireNotNull(CtdbWindow.create(layout, offsetFrames))
    val buffer = ByteArray(65536)
    var position = 0L
    var next = 0
    val hashes = layout.tracks.associate { track ->
        val original = MessageDigest.getInstance("SHA-256")
        val repaired = MessageDigest.getInstance("SHA-256")
        java.io.DataInputStream(sources.getValue(track.number).open()).use { input ->
            var remaining = track.pcmBytes
            while (remaining > 0) {
                cancellation.checkActive()
                val count = minOf(remaining, buffer.size.toLong()).toInt()
                input.readFully(buffer, 0, count)
                repaired.update(buffer, 0, count)
                while (next < patches.size && patches[next].byteOffset < position + count) {
                    val patch = patches[next]
                    require(patch.byteOffset in window.start until window.endExclusive && patch.byteOffset % 2 == 0L &&
                        patch.xorMask in 1..65535 && (next == 0 || patch.byteOffset > patches[next - 1].byteOffset))
                    val i = (patch.byteOffset - position).toInt()
                    val word = (buffer[i].toInt() and 255) or (buffer[i + 1].toInt() shl 8)
                    val unpatched = word xor patch.xorMask
                    buffer[i] = unpatched.toByte()
                    buffer[i + 1] = (unpatched ushr 8).toByte()
                    next++
                }
                original.update(buffer, 0, count)
                position += count
                remaining -= count
            }
            require(input.read() == -1 && original.digest().contentEquals(originals.getValue(track.number))) {
                "Unexpected changes to track ${track.number}"
            }
        }
        track.number to repaired.digest()
    }
    require(next == patches.size)
    return hashes
}

/** Worker-only. Inject RipOutputAccess::allocateJob after legacy storage permission is granted.
 * The allocator must supply a fresh, exclusive job, never the original or PCM directory. */
class RepairCopyPublisher internal constructor(private val allocateJob: (String) -> RipOutputJob?,
                                               private val link: (File, File) -> Unit) {
    constructor(allocateJob: (String) -> RipOutputJob?) : this(allocateJob, { part, target ->
        if (System.getProperty("java.vm.name") == "Dalvik") android.system.Os.link(part.path, target.path)
        else HostFiles.link(part, target)
    })

    /** The caller holds the original lease throughout. Recovery and staging throw on invalid
     * evidence, I/O failure or cancellation; only publish returns per-track commit results.
     * No output job is allocated until every unpatched track matches its captured SHA-256. */
    fun recoverAndPublish(lease: org.open2352.player.rip.verification.VerificationJobStore.Lease,
                          layout: VerificationDiscLayout, candidate: Ctdb.Entry, syndrome: ByteArray,
                          confirmed: Boolean, scratch: File, format: RepairFormat, gate: RipCommitGate,
                          accurateRip: AccurateRipCheck? = null, offsetFrames: Int = 0,
                          recordId: Long? = null, xmlStride: Int = 5880, npar: Int = 8,
                          locator: ByteArray? = null, trackCrcs: List<Long>? = candidate.evidence?.trackCrcs): RepairCopyResult {
        val cancel = VerificationCancellation(gate::isCancelled)
        cancel.checkActive()
        require(confirmed && candidate.confidence >= 2 && candidate.tocId == Ctdb.tocId(layout))
        require(lease.selectedTracks.toSet() == layout.tracks.toSet() && lease.expiresAtMillis > System.currentTimeMillis())
        val capture = requireNotNull(CaptureManifest.parse(lease))
        require(capture.fields["failed"] == "0" && capture.fields["ctdb"] == "true")
        require(accurateRip == null || capture.fields["ar"] == "true")
        require(capture.layout.tracks == layout.tracks && capture.layout.leadOutLba == layout.leadOutLba)
        val artifacts = lease.tracks.associateBy { it.track.number }
        val sources = artifacts.mapValues { it.value.pcm }
        val selected = lease.selectedTracks.map { it.number }.toSet()
        require(VerificationEligibility(layout, selected, sources.keys, false).repairBlock(true, confirmed) == null)
        require(CtdbParity.supports(xmlStride, npar) && syndrome.size == CtdbRecovery.SYNDROME_BYTES)
        require(trackCrcs == null || trackCrcs.size == layout.tracks.size)
        val tracks = trackCrcs?.toList()?.also { require(it.all { crc -> crc in 0..0xffffffffL }) }
        val window = requireNotNull(CtdbWindow.create(layout, offsetFrames))
        require(locator == null || locator.size == npar * 2)
        val witness = locator?.copyOf()
        val xml = candidate.evidence
        require(xml == null || tracks == xml.trackCrcs) { "CTDB track checks changed or missing" }
        val matrix = if (candidate.allowsRawManual) {
            // Only legacy, ID-less imports without recovery fields use a fixed raw
            // matrix at zero offset. Optional track checks remain mandatory.
            require(recordId == null && offsetFrames == 0 && witness == null)
            syndrome.copyOf()
        } else {
            require(layout.tracks.first().beginLba == 0 && witness != null && recordId != null)
            if (xml != null) {
                require(xml.toc == directToc(layout) && xml.xmlStride == xmlStride && xml.npar == npar &&
                    witness.contentEquals(xml.locator)) { "CTDB recovery record changed or incomplete" }
            }
            requireNotNull(CtdbParity.toSyndrome(requireNotNull(candidate.recordId), recordId, xmlStride, npar,
                witness, syndrome, CtdbParity.Source.HASPARITY_SYNDROME_V3)) { "Invalid CTDB recovery evidence" }.bytes
        }
        // Re-hash the whole original before solving. The writer also checks the exact
        // pre-patch bytes again in case a file changed after this read.
        val digests = sources.mapValues { MessageDigest.getInstance("SHA-256") }
        val checked = sources.mapValues { (number, source) ->
            CompletedPcmAccess { DigestInputStream(source.open(), digests.getValue(number)) }
        }
        val before = Ctdb.checksum(layout, checked, offsetFrames, cancel) ?: throw IOException("Incomplete original PCM")
        val originals = digests.mapValues { (number, digest) ->
            digest.digest().also {
                if (it.digestHex() != artifacts.getValue(number).sha256) throw IOException("Captured PCM changed on track $number")
            }
        }
        if (witness != null) {
            require(before != candidate.crc32) { "No correction required" }
            require(CtdbOffsetResolver.resolve(layout, sources, witness, cancel, xmlStride, npar) == offsetFrames) {
                "Unconfirmed or ambiguous CTDB offset"
            }
        }
        val patches = requireNotNull(CtdbRecovery.recover(layout, sources, matrix, candidate.crc32, offsetFrames, cancel)) {
            "Recovery record does not correct this image"
        }
        require(patches.isNotEmpty()) { "No correction required" }
        val report = RepairVerification(recordId, offsetFrames, xmlStride, npar, before, candidate.crc32, tracks,
            patches, window.start, window.endExclusive, window.totalBytes)
        RepairPublicationJournal.open(scratch, lease, candidate, report, matrix, format).use { journal ->
            val dir = journal.stage
            val buffer = ByteArray(65536)
            var position = 0L
            var next = 0
            val repaired = layout.tracks.associate { track ->
                val file = File(dir, "${track.number}.pcm")
                val artifact = artifacts.getValue(track.number)
                val digest = MessageDigest.getInstance("SHA-256")
                java.io.DataInputStream(artifact.pcm.open()).use { input ->
                    file.outputStream().use { output ->
                        var remaining = track.pcmBytes
                        while (remaining > 0) {
                            cancel.checkActive()
                            val n = minOf(remaining, buffer.size.toLong()).toInt()
                            input.readFully(buffer, 0, n)
                            // Hash the exact pre-patch bytes, including both edges excluded by CTDB.
                            digest.update(buffer, 0, n)
                            while (next < patches.size && patches[next].byteOffset < position + n) {
                                val patch = patches[next++]
                                val i = (patch.byteOffset - position).toInt()
                                buffer[i] = (buffer[i].toInt() xor patch.xorMask).toByte()
                                buffer[i + 1] = (buffer[i + 1].toInt() xor (patch.xorMask ushr 8)).toByte()
                            }
                            output.write(buffer, 0, n)
                            remaining -= n
                            position += n
                        }
                        if (input.read() != -1 || digest.digest().digestHex() != artifact.sha256) {
                            throw IOException("Captured PCM changed on track ${track.number}")
                        }
                    }
                }
                track.number to file
            }
            check(next == patches.size && lease.expiresAtMillis > System.currentTimeMillis())
            return publish(RepairCopyRequest(layout, repaired, selected, candidate, true, confirmed, format, accurateRip),
                gate, RecoveryEvidence(report, matrix, originals, lease.expiresAtMillis), journal)
        }
    }

    fun publish(request: RepairCopyRequest, gate: RipCommitGate): RepairCopyResult = publish(request, gate, null, null)

    private fun publish(request: RepairCopyRequest, gate: RipCommitGate, evidence: RecoveryEvidence?,
                        journal: RepairPublicationJournal?): RepairCopyResult {
        val outputs = linkedMapOf<Int, RipTrackOutput>()
        val cancellation = VerificationCancellation(gate::isCancelled)
        var job: RipOutputJob? = null
        var cancelled = false
        var failure: Exception? = null
        var verified: RepairVerification? = null
        try {
            cancellation.checkActive()
            val files = request.repaired.toMap()
            val hashes = verify(request, files, cancellation, evidence)
            verified = evidence?.report
            cancellation.checkActive()
            require(evidence == null || evidence.expiresAtMillis > System.currentTimeMillis())
            fun destination(): RipOutputJob = job ?: (allocateJob("Repaired ${request.candidate.tocId}")
                ?: throw IOException("Cannot allocate repair copy")).also { job = it }
            journal?.restore(outputs, cancellation, gate, ::destination)
            for (track in request.layout.tracks) {
                val number = track.number
                if (number in outputs) continue
                cancellation.checkActive()
                val album = destination()
                cancellation.checkActive()
                val target = album.trackFile("${number.toString().padStart(2, '0')}-repaired.${request.format.extension}")
                val legacy = album.legacyDirectory
                val part = if (legacy != null) journal?.reservePart(legacy) ?: File.createTempFile(".repair-", ".part", legacy)
                    else target.apply { if (!createNewFile()) throw IOException("Staging collision") }
                try {
                    encode(files.getValue(number), part, track, hashes.getValue(number), request.format, cancellation)
                    val prepare = journal?.prepare(number, part, cancellation)
                    val output = if (legacy != null) {
                        gate.commit {
                            checkDestination(legacy, target)
                            val result = RipTrackOutput(null, target, album.displayLocation)
                            prepare?.invoke(result)
                            try {
                                checkDestination(legacy, target)
                                linkClosedPart(part, target)
                            } catch (rejected: LinkRejected) {
                                // The link never took effect. Never adopt a collision winner
                                // or block a retry after permissions/storage are corrected.
                                journal?.discardUnpublishedIntent(number)
                                throw rejected
                            }
                            result
                        }
                    } else album.publish(part, gate, prepare)
                    outputs[number] = output ?: throw RipCancelledException()
                    journal?.committed(number)
                } finally {
                    if (legacy != null && journal != null) journal.releasePart(part) else part.delete()
                }
            }
        } catch (_: CancellationException) {
            cancelled = true
        } catch (_: RipCancelledException) {
            cancelled = true
        } catch (e: Exception) {
            failure = e
        } finally {
            try { job?.close() } catch (e: Exception) {
                if (failure == null) failure = e else failure.addSuppressed(e)
            }
        }
        return RepairCopyResult(outputs.toMap(), cancelled, failure, verified)
    }

    private companion object {
        const val OCCUPIED = "目标文件已存在，未覆盖。请更换输出目录后重试。"
        const val UNSUPPORTED = "当前存储不支持硬链接，无法安全发布副本。请更换存储位置后重试。"
        const val DENIED = "系统拒绝创建硬链接。请检查存储权限，或更换存储位置后重试。"
    }

    // Also reject case variants on case-sensitive hosts. Listing is policy, not exclusion.
    private fun checkDestination(album: File, target: File) {
        val names = try { album.list() } catch (e: SecurityException) { throw LinkRejected(DENIED, e) }
            ?: throw LinkRejected("无法读取输出目录，请检查存储权限和存储设备后重试。")
        if (names.any { it.equals(target.name, ignoreCase = true) }) throw LinkRejected(OCCUPIED)
    }

    // link(2) installs the entire closed file or fails, including for filesystem aliases
    // created after the listing. No replacement rename or visible copy fallback on FAT/FUSE.
    private fun linkClosedPart(part: File, target: File) {
        try {
            link(part, target)
        } catch (e: android.system.ErrnoException) {
            // A lost reply (EIO, interruption, unknown status) must remain reconcilable.
            val hint = when (e.errno) {
                OsConstants.EEXIST -> OCCUPIED
                OsConstants.EACCES, OsConstants.EPERM -> DENIED
                OsConstants.EOPNOTSUPP, OsConstants.ENOSYS, OsConstants.EXDEV -> UNSUPPORTED
                OsConstants.EROFS -> "目标存储为只读，请更换可写存储后重试。"
                OsConstants.ENOSPC, OsConstants.EDQUOT -> "目标存储空间不足，请清理空间后重试。"
                OsConstants.ENOENT, OsConstants.ENOTDIR, OsConstants.ENAMETOOLONG,
                OsConstants.ELOOP, OsConstants.EMLINK, OsConstants.EINVAL -> null
                else -> throw IOException("Uncertain repair publication", e)
            }
            throw LinkRejected(hint, e)
        } catch (e: SecurityException) {
            throw LinkRejected(DENIED, e)
        } catch (e: UnsupportedOperationException) {
            throw LinkRejected(UNSUPPORTED, e)
        }
    }

    private object HostFiles {
        @android.annotation.SuppressLint("NewApi")
        fun link(part: File, target: File) {
            try {
                java.nio.file.Files.createLink(target.toPath(), part.toPath())
            } catch (e: java.nio.file.FileAlreadyExistsException) { throw LinkRejected(OCCUPIED, e) }
            catch (e: java.nio.file.AccessDeniedException) { throw LinkRejected(DENIED, e) }
        }
    }

    private fun verify(request: RepairCopyRequest, files: Map<Int, File>,
                       cancellation: VerificationCancellation, evidence: RecoveryEvidence?): Map<Int, ByteArray> {
        val layout = request.layout
        val eligibility = VerificationEligibility(layout, request.allowedTracks, files.keys, cancellation.isCancelled())
        require(eligibility.repairBlock(request.eligibleCandidate, request.confirmed) == null) { "Repair not authorized" }
        require(request.candidate.confidence > 0 && Ctdb.tocId(layout) == request.candidate.tocId)
        require(evidence != null || request.candidate.allowsRawManual) { "Missing CTDB recovery evidence" }
        require(files.values.map { it.canonicalFile }.distinct().size == files.size)
        for (track in layout.tracks) {
            val file = files.getValue(track.number)
            require(file.isFile && file.length() == track.pcmBytes && track.pcmBytes <= 0xffffffffL - 4096)
        }
        // CTDB excludes the disc edges; bind the entire stream to the subsequent encoder pass.
        val digests = files.mapValues { MessageDigest.getInstance("SHA-256") }
        val sources = files.mapValues { (number, file) ->
            CompletedPcmAccess { DigestInputStream(file.inputStream(), digests.getValue(number)) }
        }
        val offset = evidence?.report?.offsetFrames ?: 0
        require(Ctdb.checksum(layout, sources, offset, cancellation) == request.candidate.crc32) { "CTDB mismatch" }
        val hashes = digests.mapValues { it.value.digest() }
        val pcm = files.mapValues { (_, file) -> CompletedPcmAccess { file.inputStream() } }
        if (evidence != null) {
            val checked = verifyClosedRepair(layout, pcm, offset, evidence.matrix, evidence.report.trackCrcs,
                evidence.originals, evidence.report.patches, cancellation)
            require(hashes.all { (number, hash) -> hash.contentEquals(checked.getValue(number)) }) { "Repair PCM changed" }
        } else request.candidate.evidence?.trackCrcs?.let { tracks ->
            require(Ctdb.trackCrcs(layout, pcm, offset, cancellation) == tracks) { "CTDB track CRC mismatch" }
        }
        request.accurateRip?.let { check ->
            val possible = (listOf(check.pressing) + check.alternatives).toMutableList()
            require(possible.size <= 1024 && possible.all { it.size == layout.tracks.size })
            for (index in layout.tracks.indices) {
                val actual = requireNotNull(AccurateRip.checksum(layout, index + 1, pcm, check.offset, cancellation))
                possible.removeAll { pressing ->
                    val expected = pressing[index]
                    expected.confidence <= 0 || (actual.v1 != expected.checksum && actual.v2 != expected.checksum)
                }
                require(possible.isNotEmpty()) { "AccurateRip mismatch on track ${index + 1}" }
            }
        }
        return hashes
    }

    private fun encode(source: File, destination: File, track: VerificationTrack, expected: ByteArray,
                       format: RepairFormat, cancellation: VerificationCancellation) {
        fun stream(write: (ByteArray, Int, Int) -> Unit) {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(64 * 1024)
            DigestInputStream(source.inputStream(), digest).use { input ->
                var remaining = track.pcmBytes
                while (remaining > 0) {
                    cancellation.checkActive()
                    val count = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                    if (count <= 0) throw IOException("Truncated repair PCM")
                    write(buffer, 0, count)
                    remaining -= count
                }
                if (input.read() != -1 || !digest.digest().contentEquals(expected)) throw IOException("Repair PCM changed")
            }
        }
        val title = "Repaired track ${track.number}"
        when (format) {
            RepairFormat.WAV -> WavWriter(destination, title, null, null, track.number).use { stream(it::write) }
            RepairFormat.FLAC -> FlacWriter(destination, title, null, null, track.number).use {
                it.setTotalSamples(track.pcmBytes / 4)
                stream(it::write)
            }
        }
    }
}
