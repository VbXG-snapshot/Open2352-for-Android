// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification

import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import org.open2352.player.rip.secure.VerificationOffset
import org.open2352.player.rip.verification.accuraterip.AccurateRip
import org.open2352.player.rip.verification.publication.AccurateRipCheck

internal class AccurateRipEvidenceException(override val message: String) : IllegalArgumentException(message)

/** Single verification worker, under a live PCM lease. An offline import is not permission to
 * cache a database response on disk. The checkpoint commits to the first comparable file
 * before the two digest markers are created. All three are reclaimed with the PCM. */
internal class AccurateRipEvidenceStore(private val root: File, private val clock: () -> Long = System::currentTimeMillis) {
    private class Imported(val expires: Long, val bytes: ByteArray)
    // At most two parser-bounded imports in this session. Eviction requires an exact reimport.
    private val imports = linkedMapOf<String, Imported>()

    private fun invalid(): Nothing = throw AccurateRipEvidenceException(
        "AccurateRip 离线复验绑定缺失或损坏，不能跳过复验。请重新抓轨。")

    private class Binding(val dir: File, val identity: ByteArray) {
        val required = File(dir, "ar-required")
        val reference = File(dir, "ar-binding")
        private fun digest(domain: String, data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").run {
            update(domain.toByteArray())
            update(identity)
            digest(data)
        }
        fun fingerprint(data: ByteArray) = digest("dbar-v1", data)
        fun marker(fingerprint: ByteArray) = digest("required-v1", fingerprint)
    }

    private fun binding(lease: VerificationJobStore.Lease): Binding {
        val now = clock()
        imports.entries.removeAll { it.value.expires <= now }
        if (lease.expiresAtMillis <= now) throw AccurateRipEvidenceException("AccurateRip 校验任务已过期。")
        val dir = File(root.canonicalFile, "verification-jobs/${lease.jobId}")
        if (dir.canonicalFile != dir || !dir.containsEntry("checkpoint")) invalid()
        // The immutable manifest includes the full raw layout, local choices and drive offset.
        val identity = buildString {
            append("${lease.jobId}:${lease.expiresAtMillis}:")
            append(MessageDigest.getInstance("SHA-256").digest(lease.metadata.toByteArray()).digestHex())
            for (t in lease.selectedTracks) append(";${t.number}:${t.beginLba}:${t.endLbaExclusive}")
            for (t in lease.tracks) append("|${t.track.number}:${t.length}:${t.sha256}")
        }
        return Binding(dir, identity.toByteArray())
    }

    private fun File.readDigest(): ByteArray {
        if (!isFile || canonicalFile != this) invalid()
        return inputStream().use { stream ->
            val digest = ByteArray(32)
            DataInputStream(stream).readFully(digest)
            if (stream.read() != -1) invalid()
            digest
        }
    }

    private fun Binding.expected(lease: VerificationJobStore.Lease, reimport: ByteArray? = null): ByteArray? = try {
        val files = dir.list()?.filter { it.startsWith("ar-") } ?: invalid()
        val anchor = lease.accurateRipBinding()
        if (files.isEmpty()) {
            // A bound checkpoint without either marker is NOT a first repair. Recreate the
            // pair only from an explicit, comparable reimport of the exact original file.
            if (anchor != null) {
                if (!anchor.contentEquals(reimport)) throw AccurateRipEvidenceException(
                    "AccurateRip 离线复验绑定缺失或损坏。请重新导入此任务原来的 dBAR 文件。")
                createPair(anchor)
            } else if (dir.name in imports) invalid()
            anchor
        } else {
            if (files.size != 2 || required.name !in files || reference.name !in files) invalid()
            val digest = reference.readDigest()
            if (!required.readDigest().contentEquals(marker(digest))) invalid()
            // Migrate an intact legacy pair before relying on it, including on a headless read.
            if (anchor == null) lease.accurateRipBinding(digest) else if (!anchor.contentEquals(digest)) invalid()
            digest
        }
    } catch (e: AccurateRipEvidenceException) { throw e }
      catch (_: IllegalArgumentException) { invalid() }
      catch (_: IOException) { invalid() }

    private fun Binding.createPair(fingerprint: ByteArray) {
        required.createDigest(marker(fingerprint))
        reference.createDigest(fingerprint)
    }

    private fun File.createDigest(bytes: ByteArray) {
        if (!createNewFile()) invalid()
        outputStream().use { it.write(bytes); it.fd.sync() }
    }

    /** Never replace an earlier requirement, even if the new file contains more pressings:
     * an extra alternative could turn a rejected repair into a match. */
    fun remember(lease: VerificationJobStore.Lease, data: ByteArray, comparable: Boolean): String? {
        val binding = binding(lease)
        val fingerprint = if (comparable) binding.fingerprint(data) else null
        val expected = binding.expected(lease, fingerprint)
        if (fingerprint == null && expected == null) return null
        if (fingerprint == null || expected != null && !expected.contentEquals(fingerprint))
            return "本次文件仅供比对，未替换原 AccurateRip 复验绑定。修复时须使用原 dBAR 文件。"
        if (expected == null) {
            // Commit the requirement first. Even a crash before creating the first marker
            // leaves a compulsory, identity-bound check in the retained checkpoint.
            lease.accurateRipBinding(fingerprint)
            binding.createPair(fingerprint)
        }
        imports[lease.jobId] = Imported(lease.expiresAtMillis, data)
        if (imports.size > 2) imports.remove(imports.keys.first())
        return "修复副本须通过此 AccurateRip 复验。未保存 dBAR 文件，重启后请重新导入原文件。"
    }

    fun check(lease: VerificationJobStore.Lease): AccurateRipCheck? {
        val binding = binding(lease)
        val expected = binding.expected(lease) ?: return null
        val capture = CaptureManifest.parse(lease) ?: invalid()
        if (capture.fields["ar"] != "true") invalid()
        val shift = capture.fields["offset"]?.toIntOrNull() ?: invalid()
        val bytes = imports[lease.jobId]?.bytes ?: throw AccurateRipEvidenceException(
            "修复前请重新导入此任务原来的 AccurateRip dBAR 文件，不能跳过独立复验。")
        if (!binding.fingerprint(bytes).contentEquals(expected)) invalid()
        val complete = AccurateRip.parseDbar(capture.layout, bytes)?.filter { row -> row.all { it.confidence > 0 } }
            ?.takeIf { it.isNotEmpty() } ?: invalid()
        return AccurateRipCheck(VerificationOffset.Known(shift), complete.first(), complete.drop(1))
    }
}
