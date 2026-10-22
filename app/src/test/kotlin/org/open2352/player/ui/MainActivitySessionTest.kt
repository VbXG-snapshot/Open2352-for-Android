package org.open2352.player.ui

import android.app.Activity
import android.content.*
import android.net.Uri
import android.os.Looper
import android.view.View
import java.io.*
import java.util.concurrent.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.open2352.player.R
import org.open2352.player.engine.CdPlayer
import org.robolectric.*
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [MainActivityFixture.Engine::class, MainActivityFixture.Metadata::class, MainActivityFixture.Devices::class, MainActivityFixture.Ripper::class])
@LooperMode(LooperMode.Mode.PAUSED)
class MainActivitySessionTest : MainActivityFixture() {
    @Test fun metadataFromPreviousDiscCannotOverwriteNewDisc() {
        launch(true)
        bind()
        val old = toc
        toc = disc()
        assertNotSame(old, toc)
        service.onTrackList(toc)
        deliver(1, "Current disc")
        deliver(0, "Stale disc")
        assertEquals("Current disc", text(R.id.app_title))
        assertEquals(1, list().adapter.count)
    }
    @Test fun metadataAfterNoDiscOrDestroyCannotUpdateViews() {
        launch(true)
        bind()
        service.onState(CdPlayer.STATE_NO_DISC)
        val empty = text(R.id.app_title)
        deliver(0, "Ejected disc")
        assertEquals(empty, text(R.id.app_title))
        service.onTrackList(toc)
        val before = text(R.id.app_title)
        destroy()
        deliver(1, "Destroyed disc")
        assertEquals(before, text(R.id.app_title))
    }
    @Test fun cancelledCoverPickerLeavesEditorUsableAndAlbumUnchanged() {
        launch(true)
        bind()
        deliver(0, "Original album")
        openPicker()
        activityResult(1002, Activity.RESULT_CANCELED, null)
        assertTrue(activity.findViewById<View>(R.id.edit_save).isEnabled)
        assertTrue(activity.findViewById<View>(R.id.edit_cover).isEnabled)
        assertEquals("Original album", text(R.id.app_title))
    }
    @Test fun pickerResultFromClosedEditorIsIgnoredByNewSession() {
        launch(true)
        bind()
        openPicker()
        click(R.id.edit_cancel)
        click(R.id.btn_edit_album)
        activityResult(1002, Activity.RESULT_OK, Intent().setData(Uri.parse("content://test/stale")))
        assertTrue(activity.findViewById<View>(R.id.edit_save).isEnabled)
        assertTrue(activity.findViewById<View>(R.id.edit_cover).isEnabled)
        assertNotEquals(activity.getString(R.string.toast_cover_loading), text(R.id.toast))
    }
    @Test fun pickerResultAfterDiscChangeIsIgnored() {
        launch(true)
        bind()
        openPicker()
        toc = disc()
        service.onTrackList(toc)
        activityResult(1002, Activity.RESULT_OK, Intent().setData(Uri.parse("content://test/stale-disc")))
        assertTrue(activity.findViewById<View>(R.id.edit_save).isEnabled)
        assertNotEquals(activity.getString(R.string.toast_cover_loading), text(R.id.toast))
    }
    @Test fun destroyedSuccessfulImportCannotUpdateDraftOrControlsAndClosesInput() {
        launch(true)
        bind()
        openPicker()
        val image = blockedImage("destroyed-success", 2, 3)
        val worker = startBlocked(image)
        assertFalse(activity.findViewById<View>(R.id.edit_save).isEnabled)
        try {
            destroy()
        } finally {
            image.release.countDown()
        }
        worker.join(5000)
        assertFalse(worker.isAlive)
        assertTrue(image.closed.await(5, TimeUnit.SECONDS))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertFalse(activity.findViewById<View>(R.id.edit_save).isEnabled)
        assertFalse(activity.findViewById<View>(R.id.edit_cover).isEnabled)
        assertNull(editorDraft())
        assertNull(albumSession().customCover)
        assertEquals(activity.getString(R.string.toast_cover_loading), text(R.id.toast))
    }
    @Test fun successfulImportStaysDraftUntilSaveAndFailurePreservesIt() {
        launch(true)
        bind()
        deliver(0, "Original")
        openPicker()
        val bytes = ByteArrayOutputStream()
        android.graphics.Bitmap.createBitmap(2, 3, android.graphics.Bitmap.Config.ARGB_8888)
            .compress(android.graphics.Bitmap.CompressFormat.PNG, 100, bytes)
        importBytes(bytes.toByteArray(), "success")
        assertNull(albumSession().customCover)
        assertEquals(activity.getString(R.string.toast_cover_selected), text(R.id.toast))
        click(R.id.edit_cover)
        importBytes(byteArrayOf(1, 2), "failure")
        assertEquals(activity.getString(R.string.toast_cover_failed), text(R.id.toast))
        assertTrue(activity.findViewById<View>(R.id.edit_save).isEnabled)
        click(R.id.edit_save)
        val cover = albumSession().customCover!!
        assertSame(cover, albumSession().meta!!.coverArt)
        assertEquals(0xff, cover[0].toInt() and 0xff)
        assertEquals(0xd8, cover[1].toInt() and 0xff)
        val decoded = android.graphics.BitmapFactory.decodeByteArray(cover, 0, cover.size)
        assertEquals(2, decoded.width)
        assertEquals(3, decoded.height)
    }
    private fun importBytes(bytes: ByteArray, name: String) {
        val closed = CountDownLatch(1)
        val uri = Uri.parse("content://test/$name")
        Shadows.shadowOf(activity.contentResolver).registerInputStream(uri, object : ByteArrayInputStream(bytes) {
            override fun close() {
                super.close()
                closed.countDown()
            }
        })
        activityResult(1002, Activity.RESULT_OK, Intent().setData(uri))
        assertTrue(closed.await(5, TimeUnit.SECONDS))
        // Stream closure precedes posting
        // Joining the worker prevents a race with the main queue.
        Thread.getAllStackTraces().keys.filter { it.name == "cover-import" }.forEach {
            it.join(5000)
            assertFalse(it.isAlive)
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }
    // A completed old import must neither commit a cover nor reset a new editor's loading state.
    @Test fun importFinishingAfterCloseAndReopenCannotChangeNewDraft() = staleImport(false)
    @Test fun importFinishingAfterDiscSwapCannotChangeNewDraft() = staleImport(true)
    private fun staleImport(swap: Boolean) {
        launch(true)
        bind()
        openPicker()
        val old = blockedImage("old-success", 2, 3)
        val oldWorker = startBlocked(old)
        val next = blockedImage("new-success", 4, 5)
        var nextWorker: Thread? = null
        try {
            if (swap) {
                toc = disc()
                service.onTrackList(toc)
            } else {
                click(R.id.edit_cancel)
            }
            openPicker()
            nextWorker = startBlocked(next)
            old.release.countDown()
            oldWorker.join(5000)
            assertFalse(oldWorker.isAlive)
            assertTrue(old.closed.await(5, TimeUnit.SECONDS))
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertFalse(activity.findViewById<View>(R.id.edit_save).isEnabled)
            assertFalse(activity.findViewById<View>(R.id.edit_cover).isEnabled)
            assertEquals(activity.getString(R.string.toast_cover_loading), text(R.id.toast))
            assertNull(editorDraft())
            assertNull(albumSession().customCover)
        } finally {
            old.release.countDown()
            next.release.countDown()
            oldWorker.join(5000)
            nextWorker?.join(5000)
        }
        assertTrue(next.closed.await(5, TimeUnit.SECONDS))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue(activity.findViewById<View>(R.id.edit_save).isEnabled)
        click(R.id.edit_save)
        val cover = albumSession().customCover!!
        assertEquals(0xff, cover[0].toInt() and 0xff)
        assertEquals(0xd8, cover[1].toInt() and 0xff)
        val decoded = android.graphics.BitmapFactory.decodeByteArray(cover, 0, cover.size)
        assertEquals(4, decoded.width)
        assertEquals(5, decoded.height)
    }

    private class BlockedImage(val uri: Uri, bytes: ByteArray) {
        val reading = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val stream = object : ByteArrayInputStream(bytes) {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                reading.countDown()
                if (!release.await(5, TimeUnit.SECONDS)) throw IOException("test timeout")
                return super.read(buffer, offset, length)
            }
            override fun close() {
                super.close()
                closed.countDown()
            }
        }
    }

    private fun blockedImage(name: String, width: Int, height: Int): BlockedImage {
        val bytes = ByteArrayOutputStream()
        android.graphics.Bitmap.createBitmap(width, height, android.graphics.Bitmap.Config.ARGB_8888)
            .compress(android.graphics.Bitmap.CompressFormat.PNG, 100, bytes)
        return BlockedImage(Uri.parse("content://test/$name"), bytes.toByteArray())
    }

    private fun startBlocked(image: BlockedImage): Thread {
        val existing = Thread.getAllStackTraces().keys.toSet()
        Shadows.shadowOf(activity.contentResolver).registerInputStream(image.uri, image.stream)
        activityResult(1002, Activity.RESULT_OK, Intent().setData(image.uri))
        assertTrue(image.reading.await(5, TimeUnit.SECONDS))
        return Thread.getAllStackTraces().keys.single { it.name == "cover-import" && it !in existing }
    }

    private fun editorDraft(): ByteArray? {
        val editor = MainActivity::class.java.getDeclaredField("editor")
            .apply { isAccessible = true }.get(activity)
        return editor.javaClass.getDeclaredField("draftCover")
            .apply { isAccessible = true }.get(editor) as ByteArray?
    }
    @Test fun playingRipWaitsForWorkerBarrierAndDestroyKeepsAcceptedRip() {
        launch(true)
        bind()
        enterRip()
        state = CdPlayer.STATE_PLAYING
        val before = stops
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        Engine.handoff = { entered.countDown(); release.await(5, TimeUnit.SECONDS) }
        try {
            click(R.id.btn_play)
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertEquals(before + 1, stops)
            assertEquals(0, ripStarts)
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
            assertEquals("Elapsed time cannot replace worker termination", 0, ripStarts)
        } finally { release.countDown(); Engine.handoff = null }
        awaitHandoff()
        assertEquals(1, ripStarts)
        assertSame(drive, handedDrive)
        assertSame(toc, handedToc)
        val engine = service.getPlayer()
        destroy()
        assertEquals(0, ripCancels)
        assertSame(engine, service.getPlayer())
        assertEquals(0, releases)
    }
    @Test fun detachDuringDelayedRipPreventsHandoff() {
        launch(true)
        bind()
        enterRip()
        state = CdPlayer.STATE_PAUSED
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        Engine.handoff = { entered.countDown(); release.await(5, TimeUnit.SECONDS) }
        try {
            click(R.id.btn_play)
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            detach(device)
            assertEquals(0, ripStarts)
            assertEquals(0, releases)
        } finally { release.countDown(); Engine.handoff = null }
        awaitHandoff()
        assertEquals(0, ripStarts)
        assertEquals(1, releases)
        assertNull(service.getPlayer())
    }
    @Test fun destroyDuringDelayedRipPreventsHandoffWithoutReleasingPlayback() {
        launch(true)
        bind()
        enterRip()
        state = CdPlayer.STATE_PLAYING
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        Engine.handoff = { entered.countDown(); release.await(5, TimeUnit.SECONDS) }
        try {
            click(R.id.btn_play)
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            destroy()
        } finally { release.countDown(); Engine.handoff = null }
        awaitHandoff()
        assertEquals(0, ripStarts)
        assertEquals(0, ripCancels)
        assertEquals(0, releases)
    }
    @Test fun rawStopDuringAcquisitionPreventsWorkerAndReturnsLoanOnce() {
        launch(true); bind(); enterRip()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        Engine.handoff = { entered.countDown(); release.await(5, TimeUnit.SECONDS) }
        try {
            assertTrue(activity.findViewById<View>(R.id.btn_play).performClick())
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertTrue(activity.findViewById<View>(R.id.btn_stop).performClick())
            assertEquals(0, ripStarts)
        } finally { release.countDown(); Engine.handoff = null }
        awaitHandoff()
        assertEquals("Stop must invalidate pending acquisition", 0, ripStarts)
        assertEquals(0, ripCancels)
        val field = PlayerService::class.java.getDeclaredField("borrowedDrive").apply { isAccessible = true }
        assertNull("Pending loan returned without starting worker", field.get(service))
        service.deviceDetached()
        assertEquals(1, releases)
        assertNull(service.getPlayer())
        destroy()
        assertEquals("No second loan return or backend release", 1, releases)
    }

    @Test fun readyRipStartsImmediatelyAndDetachCancelsRipAndReleasesPlayback() {
        launch(true)
        bind()
        enterRip()
        click(R.id.btn_play)
        assertEquals(1, ripStarts)
        val completion = handedListener!!
        detach(device)
        assertEquals(1, ripCancels)
        assertEquals("Do not close a worker-owned Drive", 0, releases)
        completion.onTerminated(org.open2352.player.rip.RipSummary(0, 0, true))
        assertEquals(1, releases)
        assertNull(service.getPlayer())
        destroy()
        assertEquals(1, ripCancels)
    }
    // Invoke the protected framework callback reflectively
    // Kotlin package access does not expose it.
    private fun activityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        MainActivity::class.java.getDeclaredMethod("onActivityResult", Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType, Intent::class.java).apply { isAccessible = true }
            .invoke(activity, requestCode, resultCode, data)
    }
    private fun openPicker() {
        click(R.id.btn_edit_album)
        click(R.id.edit_cover)
        val result = Shadows.shadowOf(activity).nextStartedActivityForResult
        assertNotNull(result)
        assertEquals(1002, result.requestCode)
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, result.intent.action)
        assertEquals("image/*", result.intent.type)
        assertTrue(result.intent.hasCategory(Intent.CATEGORY_OPENABLE))
    }
    private fun enterRip() {
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
        click(R.id.btn_rip)
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
    }
}
