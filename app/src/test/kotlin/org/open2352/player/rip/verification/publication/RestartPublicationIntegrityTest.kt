// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.publication

import android.content.ContentResolver
import android.content.ContentValues
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.zip.CRC32
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.open2352.player.BuildConfig
import org.open2352.player.rip.*
import org.open2352.player.rip.secure.VerificationDiscLayout
import org.open2352.player.rip.secure.VerificationTrack
import org.open2352.player.rip.verification.VerificationJobStore
import org.open2352.player.rip.verification.ctdb.Ctdb
import org.open2352.player.rip.verification.jobs.VerificationJobs
import org.open2352.player.rip.verification.repair.CtdbRecovery
import org.open2352.player.ui.album.DiscAlbumSession
import org.open2352.player.ui.ripping.RipOutputAccess
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 37], shadows = [RestartPublicationIntegrityTest.Streams::class])
class RestartPublicationIntegrityTest {
    @get:Rule val temp = TemporaryFolder()
    private val context get() = RuntimeEnvironment.getApplication()
    private var customRoot: File? = null
    private val root get() = customRoot ?: context.noBackupFilesDir
    private var cleanupTime: Long? = null
    private fun access() = RipOutputAccess(context, context.getSharedPreferences("restart", 0),
        DiscAlbumSession(), { true }, {}, {}, {}, {}, {}, { cleanupTime ?: System.currentTimeMillis() })
    private val layout = VerificationDiscLayout(listOf(
        VerificationTrack(1, 0, 20, true), VerificationTrack(2, 20, 40, true)), 40)
    private val reference = Ctdb.Entry(Ctdb.tocId(layout)!!, CRC32().apply { update(ByteArray(20 * 2352)) }.value, 3)
    private val id by lazy {
        VerificationJobStore(root).begin(layout.tracks).use { capture ->
            for (n in 1..2) {
                capture.beginTrack(n)
                capture.write(ByteArray(20 * 2352).apply { if (n == 1) this[23520] = 42 })
                capture.published("original-$n", "ok")
            }
            capture.commit("v=1;source=original;failed=0;ar=false;ctdb=true;layout=1:16:0|2:16:20|170:16:40")
        }
    }
    private val job get() = File(root, "verification-jobs/$id")
    private fun attempt(gate: RipCommitGate = RipCommitGate(), scratch: File = root,
                        allocate: (String) -> RipOutputJob? = access()::allocateJob) =
        VerificationJobStore(root).acquire(id)!!.use { lease ->
            RepairCopyPublisher(allocate).recoverAndPublish(lease, layout, reference,
                ByteArray(CtdbRecovery.SYNDROME_BYTES), true, scratch, RepairFormat.WAV, gate)
        }

    @Config(sdk = [21, 22, 23, 28])
    @Test fun completedTrackMustStillExistAndMatchBeforePublishingTheRemainder() {
        val album = temp.newFolder()
        val occupied = File(album, "02-repaired.wav").apply { writeText("not ours") }
        val first = attempt { RipOutputJob(it, album, album, null) }
        assertEquals(setOf(1), first.outputs.keys)
        val track = first.outputs.getValue(1).legacyFile!!
        val good = track.readBytes()
        val other = temp.newFolder()
        for (bad in listOf(null, good.copyOf(47), good + 1.toByte(), good.clone().apply { this[44]++ })) {
            if (bad == null) assertTrue(track.delete()) else track.writeBytes(bad)
            val refused = attempt { RipOutputJob(it, other, other, null) }
            assertNotNull("a receipt alone is not proof of publication", refused.failure)
            assertTrue(refused.outputs.isEmpty())
            assertTrue(other.list()!!.isEmpty())
            if (bad == null) assertFalse(track.exists()) else assertArrayEquals(bad, track.readBytes())
        }
        track.writeBytes(good)
        val resumed = attempt { RipOutputJob(it, other, other, null) }
        assertNull(resumed.failure)
        assertEquals(first.outputs[1], resumed.outputs[1])
        assertEquals("not ours", occupied.readText())
    }

    @Config(sdk = [21, 22, 23, 28])
    @Test fun startupReclaimsOnlyThePublicPartReservedBeforeTheIntent() = interruptedEncoding { abandoned ->
        RepairPublicationJournal.sweep(root)
        assertFalse("abandoned public encoding survived the startup sweep", abandoned.exists())
        assertEquals(42, File(job, "1.pcm").readBytes()[23520].toInt())
        assertNull(attempt().failure)
    }

    @Config(sdk = [21, 22, 23, 28])
    @Test fun workerFirstAfterExpiryReconcilesPublicPartBeforeDeletingCapture() = interruptedEncoding { abandoned ->
        val store = VerificationJobStore(root)
        val marker = File(job, "repair-pcm/legacy")
        store.acquire(id)!!.use {
            // Advance only the durable expiry, retaining a valid checkpoint checksum.
            val checkpoint = File(job, "checkpoint")
            val body = checkpoint.readBytes().let { it.copyOf(it.size - 32) }
            java.nio.ByteBuffer.wrap(body).putLong(8 + id.length, 1L)
            checkpoint.writeBytes(body + java.security.MessageDigest.getInstance("SHA-256").digest(body))
            assertNull(store.acquire(id))
            assertTrue(store.cleanup().isEmpty())
            assertFalse(store.delete(id))
            assertTrue(marker.isFile && abandoned.isFile)
        }
        fun drain() = org.open2352.player.rip.verification.jobs.VerificationQueue(root).drain({ false }) { _, _ ->
            error("expired capture must not run")
        }
        val album = abandoned.parentFile!!
        val offline = File(album.parentFile, "offline-${UUID.randomUUID()}")
        assertTrue(album.renameTo(offline))
        assertTrue("worker must retry an unavailable volume", drain())
        assertTrue(marker.isFile)
        assertFalse(store.delete(id))
        assertTrue(marker.isFile)
        assertTrue(offline.renameTo(album))
        assertFalse(drain())
        assertFalse(abandoned.exists())
        assertFalse(job.exists())
        assertFalse(drain())
    }

    private fun interruptedEncoding(restart: (File) -> Unit) {
        val music = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC)
        val album = File(music, "Open2352/${UUID.randomUUID()}").apply { check(mkdirs()) }.canonicalFile
        val original = File(album, "original.wav").apply { writeText("original") }
        val stranger = File(album, ".repair-${UUID.randomUUID()}.part").apply { writeText("not ours") }
        val snapshot = temp.newFolder()
        lateinit var abandoned: File
        // Observe the existing display-location boundary after encoding, before intent/rename.
        // Restore the crash image after normal exception unwinding has run the finally blocks.
        val interrupted = object : File(album.path) {
            override fun getAbsolutePath(): String {
                val part = album.listFiles()!!.singleOrNull { it != stranger && it.extension == "part" }
                    ?: return super.getAbsolutePath()
                assertFalse(File(job, "repair-1.intent").exists())
                RepairPublicationJournal.sweep(root)
                assertTrue(part.isFile)
                abandoned = part
                root.copyRecursively(snapshot)
                throw IOException("process interrupted before intent")
            }
        }
        val stopped = attempt { RipOutputJob(it, interrupted, interrupted, null) }
        assertNotNull(stopped.failure)
        assertFalse(abandoned.exists())
        snapshot.copyRecursively(root, overwrite = true)
        abandoned.writeText("interrupted encoding")
        restart(abandoned)
        assertEquals("not ours", stranger.readText())
        assertEquals("original", original.readText())
    }

    @Implements(ContentResolver::class)
    class Streams : ShadowContentResolver() {
        @Implementation override fun openOutputStream(uri: Uri, mode: String) = open(uri)
        @Implementation override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int =
            onDelete?.invoke(uri, selection, args) ?: super.delete(uri, selection, args)
        companion object {
            lateinit var open: (Uri) -> ByteArrayOutputStream
            var onDelete: ((Uri, String?, Array<out String>?) -> Int)? = null
        }
    }

    private val audio = linkedMapOf<Uri, ByteArrayOutputStream>()
    private val media by lazy {
        StorageProviderFixture.register().first.also { provider ->
            Streams.open = { uri ->
                provider.entries.getValue(uri).put("owner_package_name", BuildConfig.APPLICATION_ID)
                ByteArrayOutputStream().also { audio[uri] = it }
            }
        }
    }
    private fun registerAudio() {
        for ((uri, bytes) in audio) shadowOf(context.contentResolver).registerInputStream(uri, bytes.toByteArray().inputStream())
    }
    private fun interruptedMedia(): Uri {
        media.rejectCommit = true
        val failed = attempt()
        assertNotNull(failed.failure)
        assertTrue(File(job, "repair-1.intent").isFile)
        media.rejectCommit = false
        return media.entries.keys.single()
    }

    // Exercise real exception unwinding (including the publisher's outer finally and
    // close retry), not the independent process-death snapshot below.
    private fun failSecondCopy(deleteFailures: Int) {
        val provider = media
        val open = Streams.open
        lateinit var second: Uri
        lateinit var encoded: ByteArray
        lateinit var stage: File
        var deletes = 0
        Streams.open = { uri ->
            val output = open(uri)
            if (provider.entries.size == 1) output else object : ByteArrayOutputStream() {
                override fun write(bytes: ByteArray, offset: Int, length: Int) {
                    second = uri
                    output.write(bytes, offset, 4096)
                    stage = File(context.filesDir, "rip-staging").listFiles()!!.single()
                    encoded = File(stage, "02-repaired.wav").readBytes()
                    throw IOException("partial copy failed")
                }
            }
        }
        Streams.onDelete = { uri, where, args ->
            assertEquals(second, uri)
            if (++deletes <= deleteFailures) 0 else provider.delete(uri, where, args)
        }
        val result = try { attempt() } finally { Streams.open = open; Streams.onDelete = null }
        assertNotNull(result.failure)
        assertEquals(setOf(1), result.outputs.keys)
        val first = requireNotNull(result.outputs.getValue(1).uri)
        assertEquals(minOf(2, deleteFailures + 1), deletes)
        assertTrue(File(job, "repair-1.done").isFile)
        assertFalse(File(job, "repair-2.intent").exists())
        if (deleteFailures == 2) {
            assertTrue(provider.deleted.isEmpty())
            assertEquals(1, provider.entries.getValue(second).getAsInteger("is_pending"))
            assertEquals(second.toString(), File(stage, ".pending").readText())
            val source = File(stage, "02-repaired.wav")
            assertTrue("both deletes failed but the private copy proof was lost", source.isFile)
            assertArrayEquals(encoded, source.readBytes())
            registerAudio()
            recoverExpired()
            assertTrue(provider.deleted.isEmpty())
            assertTrue(source.isFile)
            assertEquals(1, provider.entries.getValue(second).getAsInteger("is_pending"))
            expireCapture()
            registerAudio()
            recoverExpired()
        }
        assertEquals(listOf(second), provider.deleted)
        assertEquals(setOf(first), provider.entries.keys)
        assertEquals(0, provider.entries.getValue(first).getAsInteger("is_pending"))
        assertFalse("successful cleanup leaked private audio or journals", stage.exists())
    }

    @Test fun failedSecondCopyKeepsProofAfterBothDeletesFailUntilExpiry() = failSecondCopy(2)
    @Test fun failedSecondCopyReleasesProofOnCloseRetrySuccess() = failSecondCopy(1)
    @Test fun failedSecondCopyReleasesProofOnFirstDeleteSuccess() = failSecondCopy(0)

    // Snapshot the actual provider-copy boundary; ordinary exception unwinding would
    // delete both the partial row and the encoded track instead of simulating death.
    private fun interruptSecondCopy(bytesWritten: Int): Pair<Uri, Uri> {
        val snapshot = temp.newFolder()
        val provider = media
        val open = Streams.open
        lateinit var directory: File
        lateinit var second: Uri
        lateinit var row: ContentValues
        Streams.open = { uri ->
            val output = open(uri)
            if (provider.entries.size == 1) output else object : ByteArrayOutputStream() {
                override fun write(bytes: ByteArray, offset: Int, length: Int) {
                    second = uri
                    row = ContentValues(provider.entries.getValue(uri))
                    output.write(bytes, offset, minOf(length, bytesWritten))
                    directory = File(context.filesDir, "rip-staging").listFiles()!!.single()
                    assertTrue(File(job, "repair-1.done").isFile)
                    assertFalse(File(job, "repair-2.intent").exists())
                    assertEquals(uri.toString(), File(directory, ".pending").readText())
                    assertTrue(directory.copyRecursively(snapshot))
                    throw IOException("process died copying track 2")
                }
            }
        }
        val result = try { attempt() } finally { Streams.open = open }
        assertEquals(result.failure?.toString(), setOf(1), result.outputs.keys)
        val first = requireNotNull(result.outputs.getValue(1).uri)
        assertEquals(0, provider.entries.getValue(first).getAsInteger("is_pending"))
        assertEquals(listOf(second), provider.deleted)
        provider.deleted.clear()
        provider.entries[second] = row
        assertTrue(snapshot.copyRecursively(directory))
        assertEquals(1, row.getAsInteger("is_pending"))
        return first to second
    }

    @Test fun secondCopyInterruptionReclaimsOnlyTheExpiredTrackAndPreservesTheReceipt() {
        val (first, second) = interruptSecondCopy(8192)
        val original = audio.getValue(first).toByteArray()
        val receipt = File(job, "repair-1.done").readBytes()
        registerAudio()
        recoverExpired()
        assertTrue(media.deleted.isEmpty())
        assertArrayEquals(receipt, File(job, "repair-1.done").readBytes())
        val stage = expireCapture()
        val other = media.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            ContentValues(media.entries.getValue(second)).apply { put("_display_name", "another.wav") })
        registerAudio()
        recoverExpired()
        assertEquals(listOf(second), media.deleted)
        assertEquals(setOf(first, other), media.entries.keys)
        assertEquals(0, media.entries.getValue(first).getAsInteger("is_pending"))
        assertArrayEquals(original, audio.getValue(first).toByteArray())
        assertFalse(stage.exists())
    }

    @Test fun secondCopyFinishedBytesBeforeCloseDoNotAuthorizeReplayOrDeleteTheCommittedRetry() {
        val (first, abandoned) = interruptSecondCopy(Int.MAX_VALUE)
        registerAudio()
        val retry = attempt()
        assertNull(retry.failure)
        assertEquals(first, retry.outputs.getValue(1).uri)
        val published = requireNotNull(retry.outputs.getValue(2).uri)
        assertNotEquals(abandoned, published)
        assertEquals(1, media.entries.getValue(abandoned).getAsInteger("is_pending"))
        assertTrue(media.deleted.isEmpty())
        val stage = expireCapture()
        registerAudio()
        recoverExpired()
        assertEquals(listOf(abandoned), media.deleted)
        assertEquals(setOf(first, published), media.entries.keys)
        assertTrue(media.entries.values.all { it.getAsInteger("is_pending") == 0 })
        assertFalse(stage.exists())
    }

    @Test fun secondCopyInterruptionReleasesVerifiedStagingWhenTheSystemReclaimedTheRow() {
        val (first, second) = interruptSecondCopy(0)
        val stage = expireCapture()
        registerAudio()
        recoverExpired()
        // No bytes to establish content identity: wait for MediaStore to reap the empty row.
        assertTrue(media.deleted.isEmpty())
        assertEquals(setOf(first, second), media.entries.keys)
        assertTrue(File(stage, "02-repaired.wav").isFile)
        media.entries.remove(second)
        recoverExpired()
        assertEquals(setOf(first), media.entries.keys)
        assertTrue(media.deleted.isEmpty())
        assertFalse(stage.exists())
    }

    @Test fun secondCopyInterruptionCannotBePublishedOrReclaimedWhileAnotherJobReservesTheItem() {
        val (first, second) = interruptSecondCopy(4096)
        val active = access().allocateJob("Busy")!!
        val store = VerificationJobStore(root)
        val receipt = File(job, "repair-1.done").readBytes()
        val expiry = store.acquire(id)!!.use { it.expiresAtMillis }
        assertEquals(mapOf(id to true), store.cleanup(expiry))
        cleanupTime = expiry
        try {
            File(active.stagingDirectory, ".pending").writeText(second.toString())
            registerAudio()
            recoverExpired()
            assertTrue(media.deleted.isEmpty())
        } finally { active.close() }
        // A separate capture referencing the same item vetoes cleanup, even on ID reuse.
        val other = File(root, "verification-jobs/${UUID.randomUUID()}").apply { check(mkdirs()) }
        val body = receipt.copyOf(receipt.size - 32)
        val old = first.toString().toByteArray()
        val offset = body.asList().windowed(old.size).indexOf(old.asList())
        assertTrue(offset > 0)
        second.toString().toByteArray().copyInto(body, offset)
        File(other, "repair-1.intent").writeBytes(body + java.security.MessageDigest.getInstance("SHA-256").digest(body))
        registerAudio()
        recoverExpired()
        assertTrue(media.deleted.isEmpty())
        assertEquals(1, media.entries.getValue(second).getAsInteger("is_pending"))
        assertEquals(0, media.entries.getValue(first).getAsInteger("is_pending"))
    }

    @Test fun secondCopyInterruptionRequiresTheExactPendingIdentityAndIntactEncodedTrack() {
        val (first, second) = interruptSecondCopy(4096)
        val stage = expireCapture()
        val source = File(stage, "02-repaired.wav")
        val encoded = source.readBytes()
        val partial = audio.getValue(second).toByteArray()
        val row = media.entries.getValue(second)
        fun retain(bytes: ByteArray = partial) {
            shadowOf(context.contentResolver).registerInputStream(second, bytes.inputStream())
            recoverExpired()
            assertTrue(media.deleted.isEmpty())
            assertTrue(File(stage, ".repair-pending").isFile)
            assertEquals(setOf(first, second), media.entries.keys)
        }
        for ((key, value) in listOf("owner_package_name" to null, "owner_package_name" to "foreign",
                "_display_name" to "01-repaired.wav", "relative_path" to "Music/Open2352/Other/")) {
            val saved = row.getAsString(key)
            row.put(key, value)
            retain()
            row.put(key, saved)
        }
        val pending = File(stage, ".pending")
        pending.writeText(first.toString())
        retain()
        pending.writeText(second.toString())
        retain(partial.clone().apply { this[44]++ })
        retain(encoded + 0.toByte())
        source.writeBytes(encoded.clone().apply { this[lastIndex]++ })
        retain()
        assertTrue(source.delete())
        retain()
        source.writeBytes(encoded)
        val stranger = File(stage, "other").apply { writeText("untouched") }
        registerAudio()
        recoverExpired()
        assertEquals(listOf(second), media.deleted)
        assertFalse(source.exists())
        assertEquals("untouched", stranger.readText())
    }

    private fun expireCapture(): File {
        val staging = File(context.filesDir, "rip-staging").listFiles()!!.single()
        assertTrue(File(staging, ".repair-pending").isFile)
        val store = VerificationJobStore(root)
        val expiry = store.acquire(id)!!.use { it.expiresAtMillis }
        assertEquals(mapOf(id to true), store.cleanup(expiry))
        cleanupTime = expiry
        assertFalse(job.exists())
        return staging
    }

    @Test fun missingCaptureAloneAndElapsedTimeAloneNeverReleaseAMediaReservation() {
        val uri = interruptedMedia()
        val store = VerificationJobStore(root)
        val expiry = store.acquire(id)!!.use { it.expiresAtMillis }
        cleanupTime = expiry
        registerAudio()
        recoverExpired()
        assertTrue(media.deleted.isEmpty())
        assertTrue(store.delete(id))
        cleanupTime = expiry - 1
        registerAudio()
        recoverExpired()
        assertTrue(media.deleted.isEmpty())
        assertEquals(setOf(uri), media.entries.keys)
    }

    private fun recoverExpired() {
        access().allocateJob("After expiry")!!.close()
        VerificationJobs.worker.submit {}.get(10, java.util.concurrent.TimeUnit.SECONDS)
    }

    @Test fun expiredRepairIsVerifiedOffTheUiThreadAndOnlyOnceDuringConcurrentAllocation() {
        val uri = interruptedMedia()
        val stage = expireCapture()
        val ui = Thread.currentThread()
        val opened = java.util.concurrent.CountDownLatch(1)
        val resume = java.util.concurrent.CountDownLatch(1)
        var reader: Thread? = null
        shadowOf(context.contentResolver).registerInputStream(uri,
            object : java.io.ByteArrayInputStream(audio.getValue(uri).toByteArray()) {
                override fun close() {
                    super.close()
                    reader = Thread.currentThread()
                    opened.countDown()
                    if (reader != ui) check(resume.await(10, java.util.concurrent.TimeUnit.SECONDS))
                }
            })
        try {
            access().allocateJob("First")!!.close()
            assertTrue(opened.await(10, java.util.concurrent.TimeUnit.SECONDS))
            assertNotSame(ui, reader)
            access().allocateJob("Concurrent")!!.close()
            assertTrue(media.deleted.isEmpty())
            assertTrue(stage.isDirectory)
        } finally { resume.countDown() }
        VerificationJobs.worker.submit {}.get(10, java.util.concurrent.TimeUnit.SECONDS)
        assertEquals(listOf(uri), media.deleted)
        assertFalse(stage.exists())
    }

    @Test fun expiredUncertainRepairReclaimsOnlyItsOwnExactPendingRowAndStaging() {
        val uri = interruptedMedia()
        val stage = expireCapture()
        val sibling = media.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            ContentValues(media.entries.getValue(uri)).apply { put("_display_name", "unrelated.wav") })
        registerAudio()
        recoverExpired()
        assertEquals(listOf(uri), media.deleted)
        assertEquals(setOf(sibling), media.entries.keys)
        assertFalse(stage.exists())
    }

    @Test fun expiredReservationIsReleasedWhenTheSystemAlreadyRemovedTheRow() {
        val uri = interruptedMedia()
        val stage = expireCapture()
        File(stage, "01-repaired.wav").writeBytes(audio.getValue(uri).toByteArray())
        media.entries.remove(uri)
        recoverExpired()
        assertTrue(media.deleted.isEmpty())
        assertFalse(stage.exists())
    }

    @Test fun expiredRepairRejectsUnprovenRowsAndChangedBytesAndPreservesUnknownFiles() {
        val uri = interruptedMedia()
        val stage = expireCapture()
        val stranger = File(stage, "unrelated").apply { writeText("not ours") }
        val row = media.entries.getValue(uri)
        fun mustRetain() {
            recoverExpired()
            assertTrue(media.deleted.isEmpty())
            assertTrue(File(stage, ".repair-pending").exists())
        }
        for ((key, value) in listOf("owner_package_name" to null, "owner_package_name" to "foreign",
                "_display_name" to "original.wav", "relative_path" to "Music/Open2352/Other/")) {
            val saved = row.getAsString(key)
            row.put(key, value)
            registerAudio()
            mustRetain()
            row.put(key, saved)
        }
        val bytes = audio.getValue(uri).toByteArray()
        for (bad in listOf(bytes.copyOf(32), bytes + 0.toByte(), bytes.clone().apply { this[44]++ })) {
            shadowOf(context.contentResolver).registerInputStream(uri, bad.inputStream())
            mustRetain()
        }
        registerAudio()
        recoverExpired()
        assertEquals(listOf(uri), media.deleted)
        assertEquals("not ours", stranger.readText())
        assertEquals(listOf("unrelated"), stage.list()!!.toList())
    }

    @Test fun expiredRepairNeverDeletesAVisibleCopyEvenIfItChangesDuringRecovery() {
        val uri = interruptedMedia()
        val stage = expireCapture()
        val row = media.entries.getValue(uri)
        shadowOf(context.contentResolver).registerInputStream(uri,
            object : java.io.ByteArrayInputStream(audio.getValue(uri).toByteArray()) {
                override fun close() { super.close(); row.put("is_pending", 0) }
            })
        recoverExpired()
        assertEquals(0, row.getAsInteger("is_pending"))
        assertTrue(media.deleted.isEmpty())
        recoverExpired()
        assertFalse(stage.exists())
        assertEquals(setOf(uri), media.entries.keys)
    }

    @Test fun expiredRepairDeleteIsConditionalAtTheProviderAndZeroRowsRetainsTheJournal() {
        val uri = interruptedMedia()
        val stage = expireCapture()
        registerAudio()
        var attempted = false
        val row = media.entries.getValue(uri)
        Streams.onDelete = { target, selection, args ->
            assertEquals(uri, target)
            assertEquals("is_pending = 1 AND owner_package_name = ? AND relative_path = ? AND _display_name = ?", selection)
            assertEquals(listOf(BuildConfig.APPLICATION_ID, row.getAsString("relative_path"), "01-repaired.wav"), args?.toList())
            attempted = true
            row.put("is_pending", 0)
            0
        }
        try { recoverExpired() } finally { Streams.onDelete = null }
        assertTrue(attempted)
        assertTrue(File(stage, ".repair-pending").isFile)
        assertTrue(media.deleted.isEmpty())
        assertEquals(setOf(uri), media.entries.keys)
    }

    @Test fun missingRepairMarkerDoesNotLetGenericAlbumCleanupDeleteThePendingCopy() {
        val uri = interruptedMedia()
        val stage = expireCapture()
        assertTrue(File(stage, ".repair-pending").delete())
        recoverExpired()
        assertEquals(setOf(uri), media.entries.keys)
        assertTrue(media.deleted.isEmpty())
        assertTrue(File(stage, ".pending").exists())
    }

    @Test fun expiredForeignScratchIsNotReclaimedByTheDefaultStore() {
        customRoot = temp.newFolder()
        val uri = interruptedMedia()
        val stage = expireCapture()
        registerAudio()
        recoverExpired()
        assertTrue(media.deleted.isEmpty())
        assertTrue(File(stage, ".repair-pending").isFile)
        assertEquals(setOf(uri), media.entries.keys)
    }

    @Test fun expiredRepairDefersToAnActiveItemOrAnotherCapturesReservation() {
        val uri = interruptedMedia()
        val intent = File(job, "repair-1.intent").readBytes()
        val stage = expireCapture()
        val expired = cleanupTime
        cleanupTime = null
        val active = access().allocateJob("Busy")!!
        cleanupTime = expired
        try {
            File(active.stagingDirectory, ".pending").writeText(uri.toString())
            registerAudio()
            recoverExpired()
            assertTrue(media.deleted.isEmpty())
        } finally { active.close() }
        val other = File(root, "verification-jobs/${UUID.randomUUID()}").apply { check(mkdirs()) }
        File(other, "repair-1.intent").writeBytes(intent)
        registerAudio()
        recoverExpired()
        assertTrue(media.deleted.isEmpty())
        assertTrue(File(stage, ".repair-pending").isFile)
        assertEquals(setOf(uri), media.entries.keys)
    }

    @Test fun expiredRepairRechecksTheReservationAfterTheStreamCloses() {
        val uri = interruptedMedia()
        val stage = expireCapture()
        val journal = File(stage, ".pending")
        shadowOf(context.contentResolver).registerInputStream(uri,
            object : java.io.ByteArrayInputStream(audio.getValue(uri).toByteArray()) {
                override fun close() { super.close(); journal.writeText("content://media/external/audio/media/999") }
            })
        recoverExpired()
        assertTrue(media.deleted.isEmpty())
        assertTrue(File(stage, ".repair-pending").isFile)
        assertEquals(setOf(uri), media.entries.keys)
    }

    @Test fun expiredRepairRequiresTheOriginalReservationAndNeverGuessesLegacyExpiry() {
        val uri = interruptedMedia()
        val legacy = File(job, "repair-1.intent").readBytes()
        val stage = expireCapture()
        val marker = File(stage, ".repair-pending")
        val current = marker.readBytes()
        fun mustRetain() {
            registerAudio()
            recoverExpired()
            assertTrue(media.deleted.isEmpty())
            assertEquals(setOf(uri), media.entries.keys)
        }
        marker.writeBytes(legacy)
        mustRetain()
        marker.writeBytes(current.clone().apply { this[lastIndex]++ })
        mustRetain()
        marker.writeBytes(current)
        File(stage, ".pending").writeText("")
        mustRetain()
        File(stage, ".pending").writeText(uri.toString())
        assertTrue(stage.renameTo(File(stage.parentFile, UUID.randomUUID().toString())))
        mustRetain()
    }

    @Test fun retryFinishesExactPendingIntentOnceEvenAfterUnrelatedAllocation() {
        val uri = interruptedMedia()
        access().allocateJob("Unrelated")!!.close()
        assertTrue("generic cleanup deleted the durable intent", media.deleted.isEmpty())
        assertEquals(1, media.entries.getValue(uri).getAsInteger("is_pending"))
        registerAudio()
        val resumed = attempt()
        assertNull(resumed.failure)
        assertEquals(uri, resumed.outputs.getValue(1).uri)
        assertEquals(2, media.entries.size)
        assertTrue(media.entries.values.all { it.getAsInteger("is_pending") == 0 })
        assertTrue(File(job, "repair-1.done").isFile)
        registerAudio()
        val replay = attempt()
        assertNull(replay.failure)
        assertEquals(resumed.outputs, replay.outputs)
        assertEquals(2, audio.size)
        assertTrue(media.deleted.isEmpty())
    }

    @Test fun dedicatedCaptureStoreDoesNotLoseItsPendingIntentOnAnotherAllocation() {
        customRoot = temp.newFolder()
        val uri = interruptedMedia()
        access().allocateJob("Other job")!!.close()
        assertTrue(media.deleted.isEmpty())
        registerAudio()
        val retry = attempt()
        assertNull(retry.failure)
        assertEquals(uri, retry.outputs.getValue(1).uri)
        assertEquals(2, audio.size)
    }

    @Test fun interruptedDetachedJournalSurvivesAllocationAndIsReleasedAfterCommit() {
        val scratch = temp.newFolder()
        media.rejectCommit = true
        assertNotNull(attempt(scratch = scratch).failure)
        val uri = media.entries.keys.single()
        media.rejectCommit = false
        access().allocateJob("Another job")!!.close()
        assertTrue(media.deleted.isEmpty())
        registerAudio()
        val resumed = attempt(scratch = scratch)
        assertNull(resumed.failure)
        assertEquals(uri, resumed.outputs.getValue(1).uri)
        assertEquals(2, audio.size)
        assertTrue(scratch.list()!!.isEmpty())
    }

    @Test fun staleIntentWithoutTheReservedPendingAlbumCannotRevealAReusedId() {
        val uri = interruptedMedia()
        val staging = File(context.filesDir, "rip-staging").listFiles()!!.single()
        assertTrue(staging.deleteRecursively())
        registerAudio()
        val retry = attempt()
        assertNotNull(retry.failure)
        assertTrue(retry.outputs.isEmpty())
        assertEquals(1, media.entries.getValue(uri).getAsInteger("is_pending"))
        assertTrue(media.deleted.isEmpty())
        assertEquals(1, audio.size)
    }

    @Test fun legacyBindingOnVerifiedStreamCloseBlocksPendingIntentReplay() {
        val uri = interruptedMedia()
        val intent = File(job, "repair-1.intent")
        val original = intent.readBytes()
        val binding = File(job, "ar-binding")
        shadowOf(context.contentResolver).registerInputStream(uri,
            object : java.io.ByteArrayInputStream(audio.getValue(uri).toByteArray()) {
                override fun close() { super.close(); binding.writeBytes(ByteArray(32)) }
            })
        val refused = attempt()
        assertTrue(binding.isFile)
        assertEquals(1, media.entries.getValue(uri).getAsInteger("is_pending"))
        assertEquals(VerificationJobStore.LEGACY_BLOCK, refused.failure?.message)
        assertTrue(refused.outputs.isEmpty())
        assertFalse(File(job, "repair-1.done").exists())
        assertArrayEquals(original, intent.readBytes())
        assertEquals(setOf(uri), media.entries.keys)
        assertEquals(setOf(uri), audio.keys)
        assertTrue(media.deleted.isEmpty())
    }

    @Test fun cancelledAfterClosingVerifiedStreamCannotClearPending() {
        val uri = interruptedMedia()
        val gate = RipCommitGate()
        shadowOf(context.contentResolver).registerInputStream(uri,
            object : java.io.ByteArrayInputStream(audio.getValue(uri).toByteArray()) {
                override fun close() { super.close(); gate.cancel() }
            })
        val cancelled = attempt(gate)
        assertTrue(cancelled.cancelled)
        assertTrue(cancelled.outputs.isEmpty())
        assertTrue(media.deleted.isEmpty())
        assertEquals(1, media.entries.getValue(uri).getAsInteger("is_pending"))
        registerAudio()
        assertNull(attempt().failure)
    }

    @Test fun lostAcknowledgementOfVisibleRowDoesNotAttemptAnotherCommit() {
        val uri = interruptedMedia()
        media.entries.getValue(uri).put("is_pending", 0)
        media.rejectCommit = true
        registerAudio()
        val resumed = attempt()
        assertNotNull(resumed.failure) // second track is refused by the provider
        assertEquals(uri, resumed.outputs.getValue(1).uri)
        assertEquals(2, media.entries.size)
        media.rejectCommit = false
        registerAudio()
        assertNull(attempt().failure)
        assertEquals(2, audio.size)
        assertTrue(media.deleted.isEmpty())
    }

    @Test fun changedPendingAudioAndReusedOrMissingRowsNeverBecomeVisibleOrDuplicate() {
        val uri = interruptedMedia()
        val row = media.entries.getValue(uri)
        val path = row.getAsString("relative_path")
        val original = audio.getValue(uri).toByteArray()
        for (bytes in listOf(original.copyOf(40), original.clone().apply { this[45]++ })) {
            shadowOf(context.contentResolver).registerInputStream(uri, bytes.inputStream())
            assertNotNull(attempt().failure)
            assertTrue(media.deleted.isEmpty())
            assertEquals(1, row.getAsInteger("is_pending"))
        }
        for ((field, value) in listOf("relative_path" to "Music/Open2352/Other/", "_display_name" to "other.wav",
                "owner_package_name" to "someone.else", "owner_package_name" to null)) {
            val was = row.getAsString(field)
            row.put(field, value)
            registerAudio()
            assertNotNull(attempt().failure)
            assertTrue(media.deleted.isEmpty())
            assertEquals(1, row.getAsInteger("is_pending"))
            row.put(field, was)
        }
        assertEquals(path, row.getAsString("relative_path"))
        media.entries.remove(uri)
        assertNotNull(attempt().failure)
        assertTrue(media.entries.isEmpty())
        assertEquals(1, audio.size)
    }

    @Test fun committedMediaReceiptRequiresTheSameOwnerAlbumNameAndExactBytes() {
        val provider = media
        val published = attempt()
        assertNull(published.failure)
        val uri = published.outputs.getValue(1).uri!!
        val row = provider.entries.getValue(uri)
        for ((field, value) in listOf("relative_path" to "Music/Open2352/Other/", "_display_name" to "other.wav",
                "owner_package_name" to "someone.else", "is_pending" to "1")) {
            val was = row.getAsString(field)
            row.put(field, value)
            registerAudio()
            val rejected = attempt()
            assertNotNull(rejected.failure)
            assertTrue(rejected.outputs.isEmpty())
            row.put(field, was)
        }
        registerAudio()
        shadowOf(context.contentResolver).registerInputStream(uri, audio.getValue(uri).toByteArray().apply { this[44]++ }.inputStream())
        assertNotNull(attempt().failure)
        provider.entries.remove(uri)
        assertNotNull(attempt().failure)
        assertEquals(2, audio.size)
        assertTrue(provider.deleted.isEmpty())
    }

    @Test fun staleUriCannotDeleteAnotherLiveAlbumEvenAfterProviderIdReuse() {
        val provider = media
        val active = access().allocateJob("In use")!!
        val uri = provider.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put("owner_package_name", BuildConfig.APPLICATION_ID); put("is_pending", 1)
            put("relative_path", active.relativePath); put("_display_name", "busy.wav")
        })
        File(active.stagingDirectory, ".pending").writeText(uri.toString())
        for (old in listOf("Unrelated", active.albumIdentifier, null)) {
            val stale = File(context.filesDir, "rip-staging/${UUID.randomUUID()}").apply { check(mkdirs()) }
            if (old != null) File(stale, ".album").writeText(old)
            File(stale, ".pending").writeText(uri.toString())
            access().allocateJob("Next")!!.close()
            assertTrue("stale journal deleted an active row", provider.deleted.isEmpty())
            assertTrue(provider.entries.containsKey(uri))
        }
        active.close()
    }

    @Test fun orphanCleanupRequiresReservedPathAndPositiveOwnership() {
        val directory = File(context.filesDir, "rip-staging/${UUID.randomUUID()}").apply { check(mkdirs()) }
        File(directory, ".album").writeText("Reserved")
        fun pending(path: String, owner: String?) = media.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            ContentValues().apply {
                put("relative_path", "Music/Open2352/$path/"); put("is_pending", 1)
                put("owner_package_name", owner); put("_display_name", "$path.wav")
            })
        val stale = pending("Elsewhere", BuildConfig.APPLICATION_ID)
        val unknown = pending("Reserved", null)
        val foreign = pending("Reserved", "another.package")
        val owned = pending("Reserved", BuildConfig.APPLICATION_ID)
        File(directory, ".pending").writeText(stale.toString())
        access().allocateJob("New")!!.close()
        assertEquals(listOf(owned), media.deleted)
        assertEquals(setOf(stale, unknown, foreign), media.entries.keys)
    }
}
