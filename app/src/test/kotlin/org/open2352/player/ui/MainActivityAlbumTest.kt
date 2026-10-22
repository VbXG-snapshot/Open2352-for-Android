package org.open2352.player.ui

import android.Manifest
import android.os.Looper
import android.widget.EditText
import android.widget.LinearLayout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.open2352.player.R
import org.open2352.player.engine.CdPlayer
import org.open2352.player.meta.AlbumMeta
import org.robolectric.*
import org.robolectric.annotation.*
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [MainActivityFixture.Engine::class, MainActivityFixture.Metadata::class,
    MainActivityFixture.Devices::class, MainActivityFixture.Ripper::class, RevealsTest.RevealFactory::class])
@LooperMode(LooperMode.Mode.PAUSED)
class MainActivityAlbumTest : MainActivityFixture() {
    // A copied/wrong Activity handoff, merging late text, or replacing an earlier rip object must fail.
    @Test fun lateMetadataPreservesEditsLocalCoverAndEarlierRipReference() {
        launch(true)
        bind()
        val cover = byteArrayOf(1, 2, 3)
        saveAlbum("Local album", "Local comment", "Local composer", "2", cover)
        val local = albumSession().meta!!
        assertEquals("Local comment", local.comment)
        assertEquals("Local composer", local.composer)
        assertEquals("2", local.disc)
        assertSame(cover, local.coverArt)
        confirmDelayedRip(1)
        val firstHandoff = handedMeta!!
        assertSame(local, firstHandoff)
        assertSame(toc, handedToc)
        assertSame(drive, handedDrive)
        handedListener!!.onAllDone(1, 0)
        handedListener!!.onTerminated(org.open2352.player.rip.RipSummary(1, 0, false))
        saveAlbum("Edited album", "Edited comment", "Edited composer", "3")
        assertSame(firstHandoff, albumSession().meta)
        assertEquals("Edited album", firstHandoff.album)
        assertEquals("Edited comment", firstHandoff.comment)
        assertEquals("Edited composer", firstHandoff.composer)
        assertEquals("3", firstHandoff.disc)
        val remote = AlbumMeta.empty(toc).also {
            it.album = "Remote album"
            it.comment = "Remote comment"
            it.composer = "Remote composer"
            it.disc = "1"
            it.coverArt = byteArrayOf(9)
        }
        callbacks[0].onResult(remote)
        assertEquals("Edited album", text(R.id.app_title))
        assertSame(cover, remote.coverArt)
        assertSame(remote, albumSession().meta)
        assertNotSame(firstHandoff, remote)
        assertSame(firstHandoff, handedMeta)
        assertEquals("Edited album", firstHandoff.album)
        assertEquals("Edited comment", firstHandoff.comment)
        assertEquals("Edited composer", firstHandoff.composer)
        assertEquals("3", firstHandoff.disc)
        confirmDelayedRip(2)
        assertSame(remote, handedMeta)
        assertSame(cover, handedMeta!!.coverArt)
        assertEquals("Edited comment", handedMeta!!.comment)
        assertEquals("Edited composer", handedMeta!!.composer)
        assertEquals("3", handedMeta!!.disc)
    }
    @Test fun refreshPreservesDraftEditsDuringLookupAndUpdatesUntouchedFields() {
        launch(true); bind()
        callbacks[0].onResult(AlbumMeta.empty(toc).also { it.album = "Before"; it.year = "1999" })
        click(R.id.btn_edit_album); settle()
        val fields = activity.findViewById<LinearLayout>(R.id.edit_fields)
        fields.findViewWithTag<EditText>("title").setText("My draft")
        val id = activity.resources.getIdentifier("edit_refresh", "id", activity.packageName)
        assertNotEquals("Album refresh control must exist", 0, id)
        val refresh = activity.findViewById<android.view.View>(id)
        refresh.performClick()
        assertFalse(refresh.isEnabled)
        refresh.performClick(); assertEquals(2, callbacks.size)
        fields.findViewWithTag<EditText>("comment").setText("During request")
        callbacks[1].onResult(AlbumMeta().also { it.album = "After"; it.year = "2026"; it.comment = "Server" })
        assertEquals("My draft", fields.findViewWithTag<EditText>("title").text.toString())
        assertEquals("During request", fields.findViewWithTag<EditText>("comment").text.toString())
        assertEquals("2026", fields.findViewWithTag<EditText>("year").text.toString())
        assertTrue(refresh.isEnabled)
    }
    @Test fun manuallyRevertedCommittedFieldRemainsProtectedOnRefresh() {
        launch(true); bind(); deliver(0, "Original")
        click(R.id.btn_edit_album); settle()
        val fields = activity.findViewById<LinearLayout>(R.id.edit_fields)
        fields.findViewWithTag<EditText>("title").setText("Changed")
        fields.findViewWithTag<EditText>("title").setText("Original")
        click(R.id.edit_save); settle()
        click(R.id.btn_edit_album); settle(); click(R.id.edit_refresh)
        callbacks[1].onResult(AlbumMeta().also { it.album = "Remote" })
        assertEquals("Original", albumSession().albumName())
    }
    @Test fun pendingRefreshSuccessPreservesRipSelectionAndRowStatus() = refreshDuringRipSelection(false)
    @Test fun pendingRefreshFailurePreservesRipSelectionAndRowStatus() = refreshDuringRipSelection(true)
    private fun refreshDuringRipSelection(failure: Boolean) {
        launch(true); bind(); deliver(0, "Initial")
        click(R.id.btn_edit_album); settle(); click(R.id.edit_refresh)
        click(R.id.edit_cancel); settle(); click(R.id.btn_rip); settle()
        val row = list().adapter.getItem(0) as TrackAdapter.Row
        row.pick = true; row.savedCodec = "FLAC"; row.frac = 0.42f
        val previousTitle = row.title
        if (failure) callbacks[1].onError("refresh failed")
        else callbacks[1].onResult(AlbumMeta().also { it.trackTitles.add("Updated title") })
        val after = list().adapter.getItem(0) as TrackAdapter.Row
        assertSame("same disc metadata must update rows in place", row, after)
        assertTrue(after.pick); assertEquals("FLAC", after.savedCodec); assertEquals(0.42f, after.frac, 0f)
        assertEquals(if (failure) previousTitle else "Updated title", after.title)
    }
    @Test fun automaticFailureShowsOneDismissibleReportAndDiscChangeDismissesIt() {
        launch(true); bind()
        callbacks[0].onError("Original error")
        val dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
        assertNotNull(dialog); assertTrue(dialog.isShowing)
        assertEquals("保存日志", dialog.getButton(android.content.DialogInterface.BUTTON_NEUTRAL).text.toString())
        service.onTrackList(null)
        assertFalse(dialog.isShowing)
    }
    @Test fun olderAndroidLogExportUsesSafAndRetainsOnlyRequestLog() {
        launch(true); bind(); callbacks[0].onError("original failure")
        val dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
        dialog.getButton(android.content.DialogInterface.BUTTON_NEUTRAL).performClick()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        val request = Shadows.shadowOf(activity).nextStartedActivityForResult
        assertEquals(android.content.Intent.ACTION_CREATE_DOCUMENT, request.intent.action)
        assertEquals("text/plain", request.intent.type)
        assertEquals(MainActivity.REQ_METADATA_LOG, request.requestCode)
        assertTrue(albumSession().pendingLog!!.contains("original failure"))
        assertNull(albumSession().pendingReport)
    }
    // Removing custom-cover reset must leak the old cover into the next lookup and fail.
    @Test fun newTrackListClearsCommentComposerDiscAndLocalCover() {
        launch(true)
        bind()
        val old = AlbumMeta.empty(toc).also {
            it.comment = "old"
            it.composer = "old"
            it.disc = "9"
        }
        callbacks[0].onResult(old)
        val oldCover = byteArrayOf(1, 2, 3)
        saveAlbum("Old album", "old", "old", "9", oldCover)
        assertSame(oldCover, albumSession().customCover)
        assertSame(oldCover, old.coverArt)
        toc = disc()
        service.onTrackList(toc)
        assertNull(albumSession().meta)
        assertNull(albumSession().customCover)
        assertEquals("", albumSession().comment)
        assertEquals("", albumSession().composer)
        assertEquals("", albumSession().disc)
        val newCover = byteArrayOf(4, 5, 6)
        val fresh = AlbumMeta.empty(toc).also {
            it.album = "New album"
            it.coverArt = newCover
        }
        callbacks[1].onResult(fresh)
        assertSame(fresh, albumSession().meta)
        assertNotSame(old, albumSession().meta)
        assertSame(newCover, fresh.coverArt)
        assertNotSame(oldCover, fresh.coverArt)
        assertEquals("New album", text(R.id.app_title))
    }
    @Test fun nullTrackListClearsRemovedDiscRejectsLateMetadataAndAcceptsNextDisc() {
        launch(true)
        bind()
        val previousCallback = callbacks[0]
        service.onTrackList(null)
        assertNull(albumSession().toc)
        assertNull(albumSession().meta)
        assertFalse(albumSession().discPresent)
        previousCallback.onResult(AlbumMeta.empty(toc).also { it.album = "Removed disc" })
        assertNull(albumSession().meta)
        assertEquals(1, callbacks.size)
        toc = disc()
        service.onTrackList(toc)
        assertTrue(albumSession().discPresent)
        assertEquals(2, callbacks.size)
        callbacks[1].onResult(AlbumMeta.empty(toc).also { it.album = "Next disc" })
        assertEquals("Next disc", text(R.id.app_title))
    }
    private fun saveAlbum(title: String, comment: String, composer: String, disc: String, cover: ByteArray? = null) {
        click(R.id.btn_edit_album)
        settle()
        val fields = activity.findViewById<LinearLayout>(R.id.edit_fields)
        fields.findViewWithTag<EditText>("title").setText(title)
        fields.findViewWithTag<EditText>("comment").setText(comment)
        fields.findViewWithTag<EditText>("composer").setText(composer)
        fields.findViewWithTag<EditText>("disc").setText(disc)
        if (cover != null) {
            val editor = MainActivity::class.java.getDeclaredField("editor").apply { isAccessible = true }.get(activity)
            editor.javaClass.getDeclaredField("draftCover").apply { isAccessible = true }.set(editor, cover)
        }
        click(R.id.edit_save)
        settle()
    }
    private fun confirmDelayedRip(expectedStarts: Int) {
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        click(R.id.btn_rip)
        settle()
        state = CdPlayer.STATE_PLAYING
        val previousStops = stops
        click(R.id.rip_confirm)
        assertEquals(expectedStarts - 1, ripStarts)
        assertEquals("Confirmation must wait for close completion", previousStops, stops)
        // Observe the real reveal completion without forcing/replaying its end callback.
        val looper = Shadows.shadowOf(Looper.getMainLooper())
        var waited = 0
        while (stops == previousStops && waited < 200) {
            looper.idleFor(1, TimeUnit.MILLISECONDS)
            waited++
        }
        assertEquals(previousStops + 1, stops)
        awaitHandoff()
        assertEquals(expectedStarts, ripStarts)
    }
    private fun settle() = Shadows.shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
}
