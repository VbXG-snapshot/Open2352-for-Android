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
    private fun access() = RipOutputAccess(context, context.getSharedPreferences("restart", 0),
        DiscAlbumSession(), { true }, {}, {}, {}, {}, {})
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
        companion object { lateinit var open: (Uri) -> ByteArrayOutputStream }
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
