// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.publication

import android.content.ContentProvider
import android.content.ContentUris
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import java.io.File
import java.io.IOException
import java.util.zip.CRC32
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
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
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class CrashRepairCopyPublisherTest {
    @get:Rule val temp = TemporaryFolder()
    private val layout = VerificationDiscLayout(listOf(
        VerificationTrack(1, 0, 20, true), VerificationTrack(2, 20, 40, true)), 40)
    private val reference = Ctdb.Entry(Ctdb.tocId(layout)!!, CRC32().apply { update(ByteArray(20 * 2352)) }.value, 3)
    private val root by lazy { temp.newFolder() }
    private val id by lazy { capture() }
    private val job get() = File(root, "verification-jobs/$id")

    private fun capture() = VerificationJobStore(root).begin(layout.tracks).use { capture ->
        for (track in layout.tracks) {
            capture.beginTrack(track.number)
            capture.write(ByteArray(20 * 2352).apply { if (track.number == 1) this[23520] = 42 })
            capture.published("original-${track.number}", "ok")
        }
        capture.commit("v=1;source=original;failed=0;ar=false;ctdb=true;layout=1:16:0|2:16:20|170:16:40")
    }

    // Each attempt reopens the immutable capture and builds a new publisher and output job.
    private fun recover(gate: RipCommitGate = RipCommitGate(), format: RepairFormat = RepairFormat.WAV,
                        jobId: String = id, candidate: Ctdb.Entry = reference,
                        allocate: (String) -> RipOutputJob): RepairCopyResult =
        VerificationJobStore(root).acquire(jobId)!!.use { lease ->
            RepairCopyPublisher(allocate).recoverAndPublish(lease, layout, candidate,
                ByteArray(CtdbRecovery.SYNDROME_BYTES), true, root, format, gate)
        }

    private class Media : AudioPublication {
        val inserted = mutableListOf<String>()
        val published = mutableListOf<Uri>()
        val deleted = mutableListOf<Uri>()
        var afterCommit: () -> Unit = {}
        override fun insert(name: String, mime: String, relativePath: String): Uri {
            inserted += name
            return Uri.parse("content://media/external/audio/media/${inserted.size}")
        }
        override fun copy(source: File, uri: Uri, cancelled: () -> Boolean) = Unit
        override fun commit(uri: Uri) { published += uri; afterCommit() }
        override fun delete(uri: Uri) { deleted += uri }
    }

    // Unlike the write-only fault injector above, a restart needs actual provider
    // reads. Keep the encoded files separate from both staging and the journal,
    // and let SQLite evaluate the production query/update/delete predicates.
    private class ReadableMedia(private val directory: File) : ContentProvider() {
        val db = SQLiteDatabase.create(null)
        val inserted = mutableListOf<String>()
        val published = mutableListOf<Uri>()
        val deleted = mutableListOf<Uri>()
        var afterCommit: () -> Unit = {}
        var failCopy = false
        override fun onCreate(): Boolean {
            db.execSQL("CREATE TABLE audio (_id INTEGER PRIMARY KEY AUTOINCREMENT, _display_name TEXT, " +
                "mime_type TEXT, relative_path TEXT, owner_package_name TEXT, is_pending INTEGER)")
            return true
        }
        override fun insert(uri: Uri, values: ContentValues?): Uri {
            assertEquals(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, uri)
            val row = ContentValues(requireNotNull(values))
            inserted += row.getAsString("_display_name")
            row.put("owner_package_name", context!!.packageName)
            return ContentUris.withAppendedId(uri, db.insertOrThrow("audio", null, row))
        }
        fun file(uri: Uri) = File(directory, ContentUris.parseId(uri).toString())
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            if (mode == "w" && failCopy && inserted.size == 2) throw java.io.FileNotFoundException("out of space")
            return ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.parseMode(mode))
        }
        override fun getType(uri: Uri) = "audio/*"
        private fun where(uri: Uri, selection: String?) = if (uri == MediaStore.Audio.Media.EXTERNAL_CONTENT_URI)
            selection else android.database.DatabaseUtils.concatenateWhere("_id = ${ContentUris.parseId(uri)}", selection)
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                           args: Array<out String>?, order: String?) =
            db.query("audio", projection, where(uri, selection), args, null, null, order)
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int {
            val count = db.update("audio", values, where(uri, selection), args)
            if (count == 1) { published += uri; afterCommit() }
            return count
        }
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int {
            val count = db.delete("audio", where(uri, selection), args)
            if (count == 1) { deleted += uri; file(uri).delete() }
            return count
        }
    }

    private val context get() = RuntimeEnvironment.getApplication()
    private val provider = lazy {
        ReadableMedia(temp.newFolder()).apply {
            attachInfo(this@CrashRepairCopyPublisherTest.context, ProviderInfo().apply { authority = "media" })
            ShadowContentResolver.registerProviderInternal("media", this)
        }
    }
    @After fun closeProvider() { if (provider.isInitialized()) provider.value.db.close() }
    private fun allocate(album: String) = RipOutputAccess(context, context.getSharedPreferences("repair", 0),
        DiscAlbumSession(), { true }, {}, {}, {}, {}, {}).allocateJob(album)!!

    @Test fun legacyBindingDuringMediaCopyPreventsVisibilityAndCleansOnlyThePendingTrack() {
        var deleted = 0
        val media = object : AudioPublication {
            override fun insert(name: String, mime: String, relativePath: String) = Uri.parse("content://media/1")
            override fun copy(source: File, uri: Uri, cancelled: () -> Boolean) {
                File(job, "ar-binding").writeBytes(ByteArray(32))
            }
            override fun commit(uri: Uri) = error("A late binding must veto publication")
            override fun delete(uri: Uri) { deleted++ }
        }
        val result = recover { RipOutputJob(it, temp.newFolder(), null, media) }
        assertTrue(result.failure?.message.orEmpty().contains("旧任务"))
        assertTrue(result.outputs.isEmpty())
        assertEquals(1, deleted)
        assertFalse(File(job, "repair-1.intent").exists())
        assertTrue(File(job, "1.pcm").isFile)
    }

    @Test fun copyFailureThenRestartReturnsBothUrisWithoutRepeatingFirstInsert() {
        val media = provider.value.apply { failCopy = true }
        fun attempt() = recover(allocate = ::allocate)
        val failed = attempt()
        assertTrue(failed.failure is IOException)
        assertEquals(setOf(1), failed.outputs.keys)
        assertEquals(listOf(Uri.parse("content://media/external/audio/media/2")), media.deleted)
        val resumed = attempt()
        assertNull(resumed.failure)
        assertEquals(listOf("01-repaired.wav", "02-repaired.wav", "02-repaired.wav"), media.inserted)
        assertEquals(failed.outputs[1], resumed.outputs[1])
        assertEquals(media.published, resumed.outputs.values.map { it.uri })
        // The allocator also supplies the read handle. A replay may open it, but
        // cannot insert, commit, delete or replace a single provider row.
        val replay = attempt()
        assertNull(replay.failure)
        assertEquals(resumed.outputs, replay.outputs)
        assertEquals(listOf("01-repaired.wav", "02-repaired.wav", "02-repaired.wav"), media.inserted)
        assertEquals(media.published, replay.outputs.values.map { it.uri })
        assertEquals(listOf(Uri.parse("content://media/external/audio/media/2")), media.deleted)
    }

    @Test fun cancellationBetweenTracksDoesNotForgetACommittedUri() {
        val media = provider.value
        val gate = RipCommitGate()
        media.afterCommit = { gate.cancel() }
        val first = recover(gate) { allocate("First") }
        assertTrue(first.cancelled)
        assertEquals(setOf(1), first.outputs.keys)
        val resumed = recover { allocate("Second") }
        assertNull(resumed.failure)
        assertEquals(first.outputs[1], resumed.outputs[1])
        assertEquals(2, media.published.size)
        assertEquals("Music/Open2352/Second/", resumed.outputs[2]!!.displayLocation)
    }

    @Test fun lostMediaCommitAcknowledgementRetainsPendingJournalForTheAllocator() {
        val staging = temp.newFolder()
        val media = Media().apply { afterCommit = { throw IOException("unknown provider state") } }
        val result = recover { RipOutputJob(it, staging, null, media) }
        assertNotNull(result.failure)
        assertEquals(media.published.single().toString(), File(staging, ".pending").readText())
        assertTrue(media.deleted.isEmpty())
        assertFalse(staging.listFiles()!!.any { it.extension == "wav" })
    }

    @Config(sdk = [29, 30, 37])
    @Test fun ambiguousMediaCommitNeedsOwnerPathNamePendingStateAndExactBytes() {
        val media = provider.value
        fun attempt() = recover(allocate = ::allocate)
        val first = attempt()
        assertNull(first.failure)
        val uri = first.outputs.getValue(2).uri!!
        val file = media.file(uri)
        val audio = file.readBytes()
        assertTrue(File(job, "repair-2.done").renameTo(File(job, "repair-2.intent")))
        fun refuse() {
            val result = attempt()
            assertNotNull(result.failure)
            assertEquals(first.outputs.filterKeys { it == 1 }, result.outputs)
            assertTrue(File(job, "repair-2.intent").isFile)
        }
        fun change(values: ContentValues) {
            assertEquals(1, media.db.update("audio", values, "_id = ?", arrayOf(uri.lastPathSegment!!)))
            refuse()
        }
        change(ContentValues().apply { putNull("owner_package_name") })
        change(ContentValues().apply { put("owner_package_name", "org.example.another") })
        // This row has no live .album/.pending reservation; never expose it.
        change(ContentValues().apply { put("owner_package_name", context.packageName); put("is_pending", 1) })
        change(ContentValues().apply { put("is_pending", 0); put("_display_name", "other.wav") })
        change(ContentValues().apply { put("_display_name", "02-repaired.wav"); put("relative_path", "Music/Open2352/Another/") })
        val location = first.outputs.getValue(2).displayLocation
        assertEquals(1, media.db.update("audio", ContentValues().apply { put("relative_path", location) },
            "_id = ?", arrayOf(uri.lastPathSegment!!)))
        file.writeBytes(audio.copyOf().apply { this[45]++ })
        refuse()
        file.writeBytes(audio)
        val good = attempt()
        assertNull(good.failure)
        assertEquals(first.outputs, good.outputs)
        assertEquals(2L, android.database.DatabaseUtils.queryNumEntries(media.db, "audio"))
        assertEquals(2, media.inserted.size)
        assertEquals(2, media.published.size)
        assertTrue(media.deleted.isEmpty())
    }

    @Config(sdk = [29, 30, 37])
    @Test fun missingOrAlteredFirstTrackNeverCountsAsAReceiptOrAuthorizesAnotherInsert() {
        val media = provider.value
        val gate = RipCommitGate()
        media.afterCommit = gate::cancel
        val first = recover(gate, allocate = ::allocate)
        assertTrue(first.cancelled)
        val uri = first.outputs.getValue(1).uri!!
        val file = media.file(uri)
        val audio = file.readBytes()
        for (replacement in listOf(null, audio.copyOf(12), audio.clone().apply { this[45]++ })) {
            if (replacement == null) assertTrue(file.delete()) else file.writeBytes(replacement)
            val refused = recover(allocate = ::allocate)
            assertNotNull(refused.failure)
            assertTrue(refused.outputs.isEmpty())
            assertEquals(listOf("01-repaired.wav"), media.inserted)
            assertEquals(listOf(uri), media.published)
            assertTrue(media.deleted.isEmpty())
            if (replacement == null) assertFalse(file.exists()) else assertArrayEquals(replacement, file.readBytes())
        }
        file.writeBytes(audio)
        val resumed = recover(allocate = ::allocate)
        assertNull(resumed.failure)
        assertEquals(first.outputs.getValue(1), resumed.outputs.getValue(1))
        assertEquals(listOf("01-repaired.wav", "02-repaired.wav"), media.inserted)
    }

    @Test fun lostMediaCommitAcknowledgementNeverDeletesOrReplaysAnUnverifiableRow() {
        val media = Media()
        media.afterCommit = { throw IOException("lost response after IS_PENDING cleared") }
        fun attempt() = recover { RipOutputJob(it, temp.newFolder(), null, media) }
        assertNotNull(attempt().failure)
        media.afterCommit = {}
        assertTrue(media.deleted.isEmpty())
        val retry = attempt()
        assertNotNull(retry.failure)
        assertTrue(retry.outputs.isEmpty())
        assertEquals(1, media.inserted.size)
        assertTrue(media.deleted.isEmpty())
    }

    private fun linkAttempt(album: File, link: (File, File) -> Unit) =
        VerificationJobStore(root).acquire(id)!!.use { lease ->
            RepairCopyPublisher({ RipOutputJob(it, album, album, null) }, link).recoverAndPublish(
                lease, layout, reference, ByteArray(CtdbRecovery.SYNDROME_BYTES), true, root,
                RepairFormat.WAV, RipCommitGate())
        }

    @Config(sdk = [21, 22, 23, 28])
    @Test fun legacyDefinitiveLinkFailureDropsOnlyCurrentIntentAndRetries() {
        val album = temp.newFolder()
        val original = File(album, "original.wav").apply { writeText("original") }
        val first = File(album, "01-repaired.wav")
        val failures = listOf(android.system.OsConstants.EPERM, android.system.OsConstants.EOPNOTSUPP,
            android.system.OsConstants.EACCES, android.system.OsConstants.ENOSPC)
        var receipt: ByteArray? = null
        for (code in failures) {
            val failed = linkAttempt(album) { part, target ->
                if (target == first) java.nio.file.Files.createLink(target.toPath(), part.toPath())
                else {
                    assertTrue(File(job, "repair-2.intent").isFile)
                    assertFalse(target.exists())
                    throw android.system.ErrnoException("link", code)
                }
            }
            assertEquals(setOf(1), failed.outputs.keys)
            assertNotNull(failed.failure)
            assertFalse("stale intent after errno $code", File(job, "repair-2.intent").exists())
            assertFalse(File(job, "repair-pcm").exists())
            assertEquals(setOf(original.name, first.name), album.list()!!.toSet())
            val saved = File(job, "repair-1.done").readBytes()
            if (receipt == null) receipt = saved else assertArrayEquals(receipt, saved)
        }
        val fresh = temp.newFolder()
        val resumed = recover { RipOutputJob(it, fresh, fresh, null) }
        assertNull(resumed.failure)
        assertEquals(first, resumed.outputs.getValue(1).legacyFile)
        assertEquals(listOf("02-repaired.wav"), fresh.list()!!.toList())
        assertEquals("original", original.readText())
    }

    @Config(sdk = [21, 22, 23, 28])
    @Test fun legacyDenialCannotDiscardASubstitutedIntent() {
        val album = temp.newFolder()
        val intent = File(job, "repair-1.intent")
        val failed = linkAttempt(album) { _, _ ->
            assertTrue(intent.isFile)
            intent.writeText("another operation")
            throw android.system.ErrnoException("link", android.system.OsConstants.EACCES)
        }
        assertNotNull(failed.failure)
        assertEquals("another operation", intent.readText())
        assertTrue(album.list()!!.isEmpty())
    }

    @Config(sdk = [21, 22, 23, 28])
    @Test fun legacyLostLinkReplyAndDeathBeforeUnlinkKeepPublishedBytes() {
        val music = android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_MUSIC)
        val album = File(music, "Open2352/${java.util.UUID.randomUUID()}").apply { check(mkdirs()) }.canonicalFile
        val snapshot = temp.newFolder()
        lateinit var staged: File
        lateinit var audio: ByteArray
        val final = File(album, "01-repaired.wav")
        val failed = linkAttempt(album) { part, target ->
            staged = part
            audio = part.readBytes()
            java.nio.file.Files.createLink(target.toPath(), part.toPath())
            assertTrue(java.nio.file.Files.isSameFile(part.toPath(), final.toPath()))
            job.copyRecursively(snapshot)
            throw android.system.ErrnoException("link", android.system.OsConstants.EIO)
        }
        assertNotNull(failed.failure)
        assertTrue(failed.outputs.isEmpty())
        assertTrue(File(job, "repair-1.intent").isFile)
        assertFalse(staged.exists())
        // Restore the two-name crash image after finally blocks have unwound.
        snapshot.copyRecursively(job, overwrite = true)
        java.nio.file.Files.createLink(staged.toPath(), final.toPath())
        RepairPublicationJournal.sweep(root)
        assertFalse(staged.exists())
        assertArrayEquals(audio, final.readBytes())
        val fresh = temp.newFolder()
        val resumed = recover { RipOutputJob(it, fresh, fresh, null) }
        assertNull(resumed.failure)
        assertEquals(final, resumed.outputs.getValue(1).legacyFile)
        assertEquals(listOf("02-repaired.wav"), fresh.list()!!.toList())
        assertArrayEquals(audio, final.readBytes())
    }

    @Config(sdk = [21, 22, 23, 28])
    @Test fun legacyCaseAliasNeverReplacesOrAdoptsForeignOutput() {
        val album = temp.newFolder()
        val foreign = File(album, "01-REPAIRED.WAV").apply { writeText("user audio") }
        val failed = recover { RipOutputJob(it, album, album, null) }
        assertEquals("user audio", foreign.readText())
        assertTrue(failed.failure is IOException)
        assertTrue(failed.outputs.isEmpty())
        assertEquals(listOf(foreign.name), album.list()!!.toList())
        assertFalse(File(job, "repair-1.intent").exists())
        val fresh = temp.newFolder()
        assertNull(recover { RipOutputJob(it, fresh, fresh, null) }.failure)
        assertEquals("user audio", foreign.readText())
        assertEquals(42, File(job, "1.pcm").readBytes()[23520].toInt())
    }

    @Config(sdk = [21, 22, 23, 28])
    @Test fun legacyCollisionAfterLastListingPreservesWinnerAndAllowsRestart() {
        val album = temp.newFolder()
        val winner = File(album, "01-repaired.wav")
        val racing = object : File(album.path) {
            override fun list(): Array<String>? {
                val snapshot = super.list()
                if (File(job, "repair-1.intent").isFile && !winner.exists()) {
                    assertTrue(album.listFiles()!!.single().length() > 44)
                    assertTrue(winner.createNewFile())
                    winner.writeText("concurrent writer")
                }
                return snapshot
            }
        }
        val failed = recover { RipOutputJob(it, racing, racing, null) }
        assertEquals("concurrent writer", winner.readText())
        assertTrue(failed.failure is IOException)
        assertTrue(failed.outputs.isEmpty())
        assertEquals(listOf(winner.name), album.list()!!.toList())
        assertFalse(File(job, "repair-pcm").exists())
        assertFalse(File(job, "repair-1.intent").exists())
        val fresh = temp.newFolder()
        assertNull(recover { RipOutputJob(it, fresh, fresh, null) }.failure)
        assertEquals("concurrent writer", winner.readText())
        assertEquals(42, File(job, "1.pcm").readBytes()[23520].toInt())
    }

    @Config(sdk = [21, 22, 23, 28, 29])
    @Test fun legacyRetryAfterDestinationCollisionDoesNotOverwriteOrRepublishFirstTrack() {
        val album = temp.newFolder()
        val original = File(album, "02-repaired.wav").apply { writeText("not ours") }
        val first = recover { RipOutputJob(it, album, album, null) }
        assertNotNull(first.failure)
        assertEquals(setOf(1), first.outputs.keys)
        val other = temp.newFolder()
        val resumed = recover { RipOutputJob(it, other, other, null) }
        assertNull(resumed.failure)
        assertEquals(first.outputs[1], resumed.outputs[1])
        assertEquals(listOf("02-repaired.wav"), other.list()!!.toList())
        assertEquals("not ours", original.readText())
        assertEquals(42, File(job, "1.pcm").readBytes()[23520].toInt())
    }

    @Test fun durableIntentIsPresentBeforeProviderCommitAndCannotBeReusedAcrossJobs() {
        val gate = RipCommitGate()
        val media = Media().apply {
            afterCommit = {
                assertTrue(File(job, "repair-1.intent").isFile)
                gate.cancel()
            }
        }
        val first = recover(gate) { RipOutputJob(it, temp.newFolder(), null, media) }
        assertTrue(first.cancelled)
        val receipt = File(job, "repair-1.done")
        assertTrue(receipt.isFile)
        val otherId = capture()
        receipt.copyTo(File(root, "verification-jobs/$otherId/repair-1.done"))
        assertNotNull(recover(jobId = otherId) { throw AssertionError("wrong capture") }.failure)
        assertNotNull(recover(format = RepairFormat.FLAC) { throw AssertionError("wrong format") }.failure)
        assertNotNull(recover(candidate = Ctdb.Entry(reference.tocId, reference.crc32, 4)) {
            throw AssertionError("wrong record")
        }.failure)
        receipt.writeBytes(receipt.readBytes().apply { this[2]++ })
        assertNotNull(recover { throw AssertionError("corrupt receipt") }.failure)
        assertEquals(1, media.inserted.size)
    }

    @Test fun ambiguousLegacyRenameRequiresTheExactClosedFileAndNeverModifiesIt() {
        val album = temp.newFolder()
        val first = recover { RipOutputJob(it, album, album, null) }
        assertNull(first.failure)
        // Snapshot at process death after the last rename but before its receipt transition.
        val done = File(job, "repair-2.done")
        val intent = File(job, "repair-2.intent")
        assertTrue(done.renameTo(intent))
        val target = first.outputs.getValue(2).legacyFile!!
        val original = target.readBytes()
        val changed = original.copyOf().apply { this[lastIndex]++ }
        target.writeBytes(changed)
        val refused = recover { throw AssertionError("ambiguous public file") }
        assertNotNull(refused.failure)
        assertEquals(setOf(1), refused.outputs.keys)
        assertArrayEquals(changed, target.readBytes())
        target.writeBytes(original)
        val reconciled = recover { throw AssertionError("already renamed") }
        assertNull(reconciled.failure)
        assertEquals(first.outputs, reconciled.outputs)
        assertTrue(done.isFile)
        assertFalse(intent.exists())
    }

    @Test fun retryReclaimsOnlyOwnedInterruptedPcmAndLeavesOriginalsAndStrangersAlone() {
        val orphan = File(job, "repair-pcm").apply { mkdir() }
        File(orphan, ".owner").writeText(id)
        File(orphan, "1.pcm").writeText("interrupted")
        val unrelated = File(root, java.util.UUID.randomUUID().toString()).apply { mkdir() }
        val stranger = File(unrelated, "1.pcm").apply { writeText("not ours") }
        val album = temp.newFolder()
        assertNull(recover { RipOutputJob(it, album, album, null) }.failure)
        assertFalse(orphan.exists())
        assertEquals("not ours", stranger.readText())
        assertEquals(42, File(job, "1.pcm").readBytes()[23520].toInt())
    }

    @Test fun sweepSkipsLiveStagesAndOnlyReclaimsOwnedPcmFromInactiveCaptures() {
        val other = capture()
        val abandoned = File(root, "verification-jobs/$other/repair-pcm").apply { mkdir() }
        File(abandoned, ".owner").writeText(other)
        File(abandoned, "1.pcm").writeText("interrupted")
        val unowned = File(root, "verification-jobs/${capture()}/repair-pcm").apply { mkdir() }
        File(unowned, ".owner").writeText(other)
        val stranger = File(unowned, "1.pcm").apply { writeText("keep") }
        val album = temp.newFolder()
        val result = recover {
            RepairPublicationJournal.sweep(root)
            assertFalse(abandoned.exists())
            assertEquals("keep", stranger.readText())
            assertTrue(File(job, "repair-pcm/2.pcm").isFile)
            assertThrows(IOException::class.java) { recover { throw AssertionError("second active publisher") } }
            RipOutputJob(it, album, album, null)
        }
        assertNull(result.failure)
        RepairPublicationJournal.sweep(root)
        assertEquals(result.outputs, recover { throw AssertionError("receipts swept") }.outputs)
        assertEquals("keep", stranger.readText())
        assertFalse(File(job, "repair-pcm").exists())
    }

    @Test fun emptyStageAfterCrashBeforeOwnerWriteDoesNotBlockRetry() {
        assertTrue(File(job, "repair-pcm").mkdir())
        val album = temp.newFolder()
        assertNull(recover { RipOutputJob(it, album, album, null) }.failure)
        assertFalse(File(job, "repair-pcm").exists())
    }

    @Test fun startupAlsoSweepsExplicitDetachedScratchWithoutScanningAnonymousDirectories() {
        val scratch = temp.newFolder()
        val owned = File(scratch, "repair-job-$id/repair-pcm").apply { mkdirs() }
        File(owned, ".owner").writeText(id)
        File(owned, "1.pcm").writeText("interrupted")
        val foreign = File(scratch, "$id/repair-pcm").apply { mkdirs() }
        File(foreign, ".owner").writeText(id)
        val original = File(foreign, "1.pcm").apply { writeText("original") }
        RepairPublicationJournal.sweep(scratch)
        assertFalse(owned.exists())
        assertEquals("original", original.readText())
    }

    @Test fun detachedCollisionNeverDropsUnverifiedReceipts() {
        val scratch = temp.newFolder()
        val collision = File(scratch, "repair-job-$id").apply { mkdir() }
        val prior = (1..2).map { File(collision, "repair-$it.done").apply { writeText("unknown") } }
        VerificationJobStore(root).acquire(id)!!.use { lease ->
            val refused = RepairCopyPublisher { throw AssertionError("ambiguous repair") }.recoverAndPublish(
                lease, layout, reference, ByteArray(CtdbRecovery.SYNDROME_BYTES), true, scratch,
                RepairFormat.WAV, RipCommitGate())
            assertNotNull(refused.failure)
        }
        assertTrue(prior.all { it.isFile && it.readText() == "unknown" })
    }

    @Test fun detachedPartialProgressRemainsRecoverableAndScratchIsEmptyAfterSuccess() {
        val scratch = temp.newFolder()
        val media = provider.value.apply { failCopy = true }
        fun attempt() = VerificationJobStore(root).acquire(id)!!.use { lease ->
            RepairCopyPublisher(::allocate).recoverAndPublish(
                lease, layout, reference, ByteArray(CtdbRecovery.SYNDROME_BYTES), true, scratch,
                RepairFormat.FLAC, RipCommitGate())
        }
        val first = attempt()
        assertTrue(first.failure is IOException)
        assertFalse(scratch.walkTopDown().any { it.extension == "pcm" })
        val resumed = attempt()
        assertNull(resumed.failure)
        assertEquals(first.outputs[1], resumed.outputs[1])
        assertEquals(2, media.published.size)
        assertTrue(scratch.list()!!.isEmpty())
    }

    @Test fun tornStageMarkerDoesNotBlockRetryOrAuthorizeDeletion() {
        val stage = File(job, "repair-pcm").apply { mkdir() }
        File(stage, ".owner").writeText(id.take(5))
        val album = temp.newFolder()
        assertNull(recover { RipOutputJob(it, album, album, null) }.failure)
        assertFalse(stage.exists())
        stage.mkdir()
        File(stage, ".owner").writeText(id.take(5))
        val unrelated = File(stage, "1.pcm").apply { writeText("not ours") }
        RepairPublicationJournal.sweep(root)
        assertEquals("not ours", unrelated.readText())
    }

    @Test fun receiptWriteFailureReportsTheIrreversibleCommitAndLeavesIntentRecoverable() {
        val media = Media().apply { afterCommit = { assertTrue(File(job, "repair-1.done").mkdir()) } }
        val first = recover { RipOutputJob(it, temp.newFolder(), null, media) }
        assertTrue(first.failure is IOException)
        assertEquals(setOf(1), first.outputs.keys)
        assertTrue(File(job, "repair-1.intent").isFile)
        assertTrue(media.deleted.isEmpty())
        val retry = recover { throw AssertionError("unresolved commit") }
        assertNotNull(retry.failure)
        assertEquals(1, media.inserted.size)
    }

    @Test fun failedIntentWriteNeverCommitsAndCanRetryWithoutTouchingForeignFiles() {
        val media = Media()
        val failed = recover {
            assertTrue(File(job, "repair-pcm/1.intent.part").mkdir())
            RipOutputJob(it, temp.newFolder(), null, media)
        }
        assertTrue(failed.failure is IOException)
        assertTrue(media.published.isEmpty())
        assertEquals(1, media.deleted.size)
        assertFalse(File(job, "repair-1.intent").exists())
        assertEquals(2, root.walkTopDown().count { it.extension == "pcm" })
        assertTrue(File(job, "repair-pcm/1.intent.part").delete()) // only the test owns this collision
        assertNull(recover { RipOutputJob(it, temp.newFolder(), null, media) }.failure)
        assertEquals(2, media.published.size)
    }

    @Test fun stagedPcmLivesUnderItsLeaseAndIsRemovedOnAllocationFailure() {
        val result = recover {
            val staged = job.walkTopDown().filter { it.extension == "pcm" && it.parentFile != job }.toList()
            assertEquals(2, staged.size)
            throw IOException("full")
        }
        assertNotNull(result.failure)
        assertEquals(2, root.walkTopDown().count { it.extension == "pcm" })
        assertEquals(42, File(job, "1.pcm").readBytes()[23520].toInt())
    }
}
