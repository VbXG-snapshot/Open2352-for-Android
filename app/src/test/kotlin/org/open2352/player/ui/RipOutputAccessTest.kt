package org.open2352.player.ui

import android.app.Activity
import android.content.*
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Environment
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.open2352.player.BuildConfig
import org.open2352.player.rip.StorageProviderFixture
import org.open2352.player.ui.album.DiscAlbumSession
import org.open2352.player.ui.ripping.RipOutputAccess
import org.robolectric.*
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], shadows = [RipOutputAccessTest.RecordingResolver::class])
class RipOutputAccessTest {
    @Test fun modernAllocationUnifiesFinalAlbumAndAvoidsAudioCoverAndRepeatedJobs() {
        val (media, documents) = org.open2352.player.rip.StorageProviderFixture.register()
        media.paths.add("Music/Open2352/Album/")
        documents.covers.add("Album_1")
        val f = Fixture(); f.context.contentResolver.takePersistableUriPermission(f.tree, 3)
        f.prefs.edit().putString("cover_tree", f.tree.toString()).commit()
        val first = f.access.allocateJob("Album")!!
        val second = f.access.allocateJob("Album")!!
        assertEquals("Album_2", first.albumIdentifier); assertEquals("Album_3", second.albumIdentifier)
        assertEquals("Music/Open2352/Album_2/", first.relativePath)
        assertEquals(first.relativePath, first.displayLocation)
        assertNotEquals(first.albumIdentifier, first.stagingDirectory.name)
        assertFalse(first.displayLocation.contains(f.context.filesDir.absolutePath))
        assertNull(first.legacyDirectory); first.close(); second.close()
    }

    // The provider assigns owner and display name to the inserted audio row; neither
    // is inferred from an orphaned URI when a new allocator discovers it.
    private fun StorageProviderFixture.audio(album: String, name: String, pending: Int = 1,
                                             owner: String? = BuildConfig.APPLICATION_ID) =
        insert(android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put("relative_path", "Music/Open2352/$album/"); put("_display_name", name)
            put("is_pending", pending); put("owner_package_name", owner)
        })

    @Config(sdk = [29, 30, 37])
    @Test fun recoveryDeletesOnlyJournaledPendingAndOwnStagingNotCommittedOrActive() {
        val (media, _) = org.open2352.player.rip.StorageProviderFixture.register()
        val f = Fixture()
        val root = File(f.context.filesDir, "rip-staging").apply { mkdirs() }
        val orphan = File(root, "owned-orphan").apply { mkdirs() }
        File(orphan, ".album").writeText("Orphan")
        val pending = media.audio("Orphan", "unpublished.wav")
        val committed = media.audio("Saved", "saved.wav", pending = 0)
        File(orphan, ".pending").writeText("$pending\n$committed")
        val active = f.access.allocateJob("Active recovery")!!
        File(active.stagingDirectory, "in-use").writeText("keep")
        val next = f.access.allocateJob("Next recovery")!!
        assertEquals(listOf(pending), media.deleted); assertTrue(media.entries.containsKey(committed))
        assertFalse(orphan.exists()); assertTrue(File(active.stagingDirectory, "in-use").exists())
        active.close(); next.close()
    }

    @Config(sdk = [29, 30, 37])
    @Test fun recoveryRefusesUnreservedUrisAndUnknownOrForeignOwners() {
        val (media, _) = StorageProviderFixture.register()
        val f = Fixture()
        val root = File(f.context.filesDir, "rip-staging").apply { mkdirs() }
        val unreserved = media.audio("Unreserved", "original.wav")
        val stale = File(root, "stale").apply { mkdir() }
        File(stale, ".pending").writeText(unreserved.toString())
        val orphan = File(root, "unproven").apply { mkdir() }
        File(orphan, ".album").writeText("Reserved")
        val unknown = media.audio("Reserved", "unknown.wav", owner = null)
        val foreign = media.audio("Reserved", "foreign.wav", owner = "org.example.other")
        File(orphan, ".pending").writeText("$unknown\n$foreign")
        f.access.allocateJob("After orphan")!!.close()
        assertTrue(media.deleted.isEmpty())
        assertEquals(setOf(unreserved, unknown, foreign), media.entries.keys)
        assertTrue(media.entries.values.all { it.getAsInteger("is_pending") == 1 })
    }

    @Test fun recoveryFindsInsertBeforeUriJournalWithoutDeletingCommittedAlbumAudio() {
        val (media, _) = org.open2352.player.rip.StorageProviderFixture.register()
        val f = Fixture()
        val root = File(f.context.filesDir, "rip-staging").apply { mkdirs() }
        val orphan = File(root, "insert-crash").apply { mkdirs() }
        File(orphan, ".album").writeText("Crash album")
        val pending = media.audio("Crash album", "unfinished.wav")
        val saved = media.audio("Crash album", "saved.wav", pending = 0)
        val unrelated = media.audio("Other album", "unrelated.wav")
        val next = f.access.allocateJob("After crash")!!
        assertEquals(listOf(pending), media.deleted)
        assertTrue(media.entries.containsKey(saved)); assertTrue(media.entries.containsKey(unrelated))
        assertFalse(orphan.exists())
        assertEquals("After crash", File(next.stagingDirectory, ".album").readText())
        next.close()
    }

    @Test fun failedRecoveryMarkerReservesAlbumBeforeLaterRecoveryAndActivePublication() {
        val (media, _) = org.open2352.player.rip.StorageProviderFixture.register()
        val f = Fixture()
        val orphan = File(f.context.filesDir, "rip-staging/unresolved").apply { mkdirs() }
        File(orphan, ".album").writeText("Unresolved album")
        media.rejectRecovery = true
        val active = f.access.allocateJob("Unresolved album")!!
        assertEquals("Unresolved album_1", active.albumIdentifier)
        assertTrue(orphan.exists())
        val current = media.audio(active.albumIdentifier, "live.wav")
        val owned = media.audio("Unresolved album", "abandoned.wav")
        media.rejectRecovery = false
        val later = f.access.allocateJob("Later recovery")!!
        assertEquals(listOf(owned), media.deleted)
        assertTrue(media.entries.containsKey(current)); assertTrue(active.stagingDirectory.exists())
        active.close(); later.close()
    }

    @Test fun savedTreeRequiresLiveReadWritePermissionAndRevocationRequestsAgain() {
        val f = Fixture()
        val resolver = f.context.contentResolver
        f.prefs.edit().putString("cover_tree", f.tree.toString()).apply()
        assertNull(f.access.grantedCoverTree())
        resolver.takePersistableUriPermission(f.tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        assertNull(f.access.grantedCoverTree())
        resolver.releasePersistableUriPermission(f.tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        resolver.takePersistableUriPermission(f.tree, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        assertNull(f.access.grantedCoverTree())
        resolver.takePersistableUriPermission(f.tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        assertEquals(f.tree, f.access.grantedCoverTree())
        assertFalse(f.access.requestCoverFolderIfNeeded())
        resolver.releasePersistableUriPermission(f.tree, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        assertEquals(f.tree.toString(), f.prefs.getString("cover_tree", null))
        assertTrue(resolver.persistedUriPermissions.single().isReadPermission)
        assertNull(f.access.grantedCoverTree())
        assertTrue(f.access.requestCoverFolderIfNeeded())
        assertNotNull(f.launched)
        assertEquals(0, f.begins)
    }

    @Test fun invalidAndCancelledFoldersNeverAuthorizeOrContinue() {
        val f = Fixture()
        assertTrue(f.access.requestCoverFolderIfNeeded())
        val wrong = Uri.parse("content://other/tree/primary%3AMusic%2FOpen2352")
        f.access.onCoverFolderResult(Activity.RESULT_OK, f.data(wrong))
        assertNull(f.prefs.getString("cover_tree", null))
        assertEquals(0, f.begins)
        assertTrue(f.access.requestCoverFolderIfNeeded())
        f.access.onCoverFolderResult(Activity.RESULT_CANCELED, null)
        assertEquals(0, f.begins)
        assertNull(f.access.grantedCoverTree())
    }

    @Test fun acceptedFolderPersistsBeforeContinuationAndConsumesPendingIdentity() {
        val f = Fixture()
        assertTrue(f.access.requestCoverFolderIfNeeded())
        assertEquals(Intent.ACTION_OPEN_DOCUMENT_TREE, f.launched!!.action)
        f.access.onCoverFolderResult(Activity.RESULT_OK, f.data(f.tree))
        assertEquals(1, f.begins)
        assertEquals(f.tree, f.access.grantedCoverTree())
        f.access.onCoverFolderResult(Activity.RESULT_OK, f.data(f.tree))
        assertEquals(1, f.begins)
    }

    @Test fun changedDiscStillPersistsAuthorizationButDoesNotContinue() {
        val f = Fixture()
        assertTrue(f.access.requestCoverFolderIfNeeded())
        f.session.onTrackList(MainActivityFixture.disc())
        f.access.onCoverFolderResult(Activity.RESULT_OK, f.data(f.tree))
        assertEquals(f.tree, f.access.grantedCoverTree())
        assertEquals(0, f.begins)
    }

    @Test fun storageDenialDoesNotContinueAndGrantDoes() {
        val f = Fixture()
        f.access.onStorageResult(intArrayOf())
        f.access.onStorageResult(intArrayOf(PackageManager.PERMISSION_DENIED))
        assertEquals(0, f.starts)
        f.access.onStorageResult(intArrayOf(PackageManager.PERMISSION_GRANTED))
        assertEquals(1, f.starts)
    }

    @Test fun noCoverAndMissingPickerHaveDistinctWaitingBehavior() {
        val f = Fixture()
        f.session.meta!!.coverArt = null
        assertFalse(f.access.requestCoverFolderIfNeeded())
        assertNull(f.launched)
        f.session.meta!!.coverArt = byteArrayOf()
        assertFalse(f.access.requestCoverFolderIfNeeded())
        f.session.meta!!.coverArt = byteArrayOf(1)
        f.missingPicker = true
        assertTrue(f.access.requestCoverFolderIfNeeded())
        f.access.onCoverFolderResult(Activity.RESULT_OK, f.data(f.tree))
        assertEquals(0, f.begins)
    }

    @Test
    @Config(sdk = [28])
    fun pre29CoverDoesNotRequestSafAndStorageGateRequestsOnlyWhenDenied() {
        val f = Fixture()
        assertFalse(f.access.requestCoverFolderIfNeeded())
        assertNull(f.launched)
        assertTrue(f.access.requestStorageIfNeeded())
        assertEquals(1, f.storageRequests)
        Shadows.shadowOf(f.context).grantPermissions(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
        assertFalse(f.access.requestStorageIfNeeded())
        assertEquals(1, f.storageRequests)
    }

    @Test @Config(sdk = [21, 22]) fun api21AllocatesLegacyFilesWithoutMediaStoreOrRuntimePermission() {
        val f = Fixture()
        assertFalse(f.access.requestStorageIfNeeded())
        val first = f.access.allocateJob("Legacy album")!!
        val second = f.access.allocateJob("Legacy album")!!
        assertNotEquals(first.albumIdentifier, second.albumIdentifier)
        assertEquals(first.legacyDirectory, first.stagingDirectory)
        val source = first.trackFile("song.wav").apply { writeText("legacy") }
        val output = first.publish(source, org.open2352.player.rip.RipCommitGate())!!
        first.close(); second.close()
        assertEquals(source, output.legacyFile); assertNull(output.uri)
        assertTrue(source.exists()); assertEquals(first.legacyDirectory!!.absolutePath, output.displayLocation)
        val store = org.open2352.player.rip.verification.VerificationJobStore(f.context.noBackupFilesDir)
        val track = org.open2352.player.rip.secure.VerificationTrack(1, 0, 1, true)
        val id = store.begin(listOf(track)).use {
            it.beginTrack(1); it.write(ByteArray(2352)); it.published(source.absolutePath, "local")
            it.commit("v=1;ar=false;ctdb=true;source=original;layout=1:16:0|170:16:1")
        }
        assertTrue(File(f.context.noBackupFilesDir, "verification-jobs/$id/1.pcm").isFile)
        assertEquals(mapOf(id to true), store.cleanup(Long.MAX_VALUE))
        assertEquals("legacy", source.readText())
    }

    @Test fun directoryNamesDefaultSanitizeAndSuffixWithoutOverwriting() {
        val f = Fixture()
        val root = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), "Open2352")
        root.deleteRecursively()
        try {
            assertEquals("Unknown Album", f.access.createOutputDir("  ")!!.name)
            assertEquals("Unknown Album_1", f.access.createOutputDir(null)!!.name)
            assertEquals("A_B_C_D", f.access.createOutputDir(" A/B:C?D ")!!.name)
            assertEquals("A_B_C_D_1", f.access.createOutputDir(" A/B:C?D ")!!.name)
            assertTrue(File(root, "A_B_C_D").isDirectory)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun directoryCollisionBoundaryReturnsExisting99DirectoryAndFileRejectsMkdir() {
        val f = Fixture()
        val root = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), "Open2352")
        root.deleteRecursively()
        try {
            assertTrue(File(root, "Boundary").mkdirs())
            for (i in 1..99) assertTrue(File(root, "Boundary_$i").mkdir())
            assertEquals(File(root, "Boundary_100"), f.access.createOutputDir("Boundary"))
            assertTrue(File(root, "Boundary_100").exists())
            root.deleteRecursively()
            assertTrue(root.createNewFile())
            assertNull(f.access.createOutputDir("Blocked"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun revokingReadAloneKeepsPreferenceAndWriteButRequiresNewRequest() {
        val f = Fixture()
        val resolver = f.context.contentResolver
        resolver.takePersistableUriPermission(f.tree, 3)
        f.prefs.edit().putString("cover_tree", f.tree.toString()).apply()
        assertEquals(f.tree, f.access.grantedCoverTree())
        resolver.releasePersistableUriPermission(f.tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        assertNull(f.access.grantedCoverTree())
        assertTrue(f.access.requestCoverFolderIfNeeded())
        assertEquals(f.tree.toString(), f.prefs.getString("cover_tree", null))
        assertTrue(resolver.persistedUriPermissions.single().isWritePermission)
        assertEquals(0, f.begins)
    }

    @Test fun incompleteResultsNeverPersistSaveOrContinueAndConsumePendingRequest() {
        for (flags in intArrayOf(0, 1, 2)) {
            val f = Fixture()
            assertTrue(f.access.requestCoverFolderIfNeeded())
            RecordingResolver.calls.clear()
            f.access.onCoverFolderResult(Activity.RESULT_OK, Intent().setData(f.tree).setFlags(flags))
            assertTrue("flags=$flags", RecordingResolver.calls.isEmpty())
            assertNull(f.prefs.getString("cover_tree", null))
            assertTrue(f.context.contentResolver.persistedUriPermissions.isEmpty())
            assertEquals(0, f.begins)
            assertEquals(f.context.getString(org.open2352.player.R.string.cover_folder_cancelled), f.messages.last())
            f.access.onCoverFolderResult(Activity.RESULT_OK, f.data(f.tree))
            assertEquals(f.tree, f.access.grantedCoverTree())
            assertEquals(0, f.begins)
            f.context.contentResolver.releasePersistableUriPermission(f.tree, 3)
        }
    }

    @Test fun incompleteResultsPreservePriorValidPreferenceAndGrant() {
        val f = Fixture()
        val prior = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3AMusic%2FPrior")
        f.context.contentResolver.takePersistableUriPermission(prior, 3)
        f.prefs.edit().putString("cover_tree", prior.toString()).apply()
        for (flags in intArrayOf(0, 1, 2)) {
            RecordingResolver.calls.clear()
            f.access.onCoverFolderResult(Activity.RESULT_OK, Intent().setData(f.tree).setFlags(flags))
            assertTrue(RecordingResolver.calls.isEmpty())
            assertEquals(prior, f.access.grantedCoverTree())
            assertEquals(prior.toString(), f.prefs.getString("cover_tree", null))
            assertEquals(prior, f.context.contentResolver.persistedUriPermissions.single().uri)
            assertEquals(0, f.begins)
        }
    }

    @Test fun acceptedResultPersistsOnlyReadWriteDespiteExtraResultFlags() {
        val f = Fixture()
        assertTrue(f.access.requestCoverFolderIfNeeded())
        RecordingResolver.calls.clear()
        f.access.onCoverFolderResult(Activity.RESULT_OK, f.data(f.tree).addFlags(
            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
        ))
        assertEquals(listOf(f.tree to 3), RecordingResolver.calls)
        assertEquals(1, f.begins)
        assertEquals(f.tree, f.access.grantedCoverTree())
    }

    @org.robolectric.annotation.Implements(ContentResolver::class)
    class RecordingResolver : org.robolectric.shadows.ShadowContentResolver() {
        @org.robolectric.annotation.Implementation
        public override fun takePersistableUriPermission(uri: Uri, flags: Int) {
            calls.add(uri to flags)
            super.takePersistableUriPermission(uri, flags)
        }
        companion object { val calls = arrayListOf<Pair<Uri, Int>>() }
    }

    private class Fixture {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("output-test", Context.MODE_PRIVATE)
        val session = DiscAlbumSession()
        val tree = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3AMusic%2FOpen2352")
        var begins = 0
        var starts = 0
        var storageRequests = 0
        var launched: Intent? = null
        var missingPicker = false
        val messages = arrayListOf<String?>()
        val access: RipOutputAccess

        init {
            prefs.edit().clear().commit()
            session.onTrackList(MainActivityFixture.disc())
            session.updateAlbum("Album", "", "", "", "", "", "", byteArrayOf(1))
            access = RipOutputAccess(
                context = context,
                prefs = prefs,
                albumSession = session,
                ripMode = { true },
                launchFolder = {
                    if (missingPicker) throw ActivityNotFoundException("no picker")
                    launched = it
                },
                requestStorage = { storageRequests++ },
                toast = { messages.add(it) },
                resumeBegin = {
                    assertEquals(tree.toString(), prefs.getString("cover_tree", null))
                    val grant = context.contentResolver.persistedUriPermissions.single { it.uri == tree }
                    assertTrue(grant.isReadPermission)
                    assertTrue(grant.isWritePermission)
                    begins++
                },
                resumeStart = { starts++ }
            )
        }

        fun data(uri: Uri) = Intent().setData(uri).addFlags(
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        )
    }
}
