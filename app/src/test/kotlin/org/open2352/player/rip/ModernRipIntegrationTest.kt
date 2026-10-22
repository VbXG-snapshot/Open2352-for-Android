package org.open2352.player.rip

import android.content.*
import android.content.pm.ProviderInfo
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.provider.DocumentsContract
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.open2352.player.meta.AlbumMeta
import org.open2352.player.scsi.Drive
import org.open2352.player.scsi.Toc
import org.open2352.player.ui.album.DiscAlbumSession
import org.open2352.player.ui.ripping.RipOutputAccess
import org.robolectric.*
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowContentResolver
import java.io.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Real allocator, engine, writers and publication; only USB and provider streams are doubles. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 37], shadows = [ModernRipIntegrationTest.Streams::class])
@LooperMode(LooperMode.Mode.PAUSED)
class ModernRipIntegrationTest {
    @Implements(ContentResolver::class)
    class Streams : ShadowContentResolver() {
        @Implementation override fun openOutputStream(uri: Uri, mode: String): OutputStream? = open(uri)
        companion object { var open: (Uri) -> OutputStream? = { null } }
    }

    class Documents : ContentProvider() {
        data class Doc(val id: String, val parent: String, val name: String, val mime: String)
        val docs = arrayListOf<Doc>()
        val outputs = linkedMapOf<Uri, ByteArrayOutputStream>()
        override fun onCreate() = true
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?) =
            MatrixCursor(projection).apply {
                val parent = DocumentsContract.getDocumentId(uri)
                for (doc in docs.filter { it.parent == parent }) addRow(projection!!.map {
                    when (it) {
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID -> doc.id
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME -> doc.name
                        else -> doc.mime
                    }
                }.toTypedArray())
            }
        override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
            val parent = DocumentsContract.getDocumentId(extras!!.getParcelable("uri")!!)
            val doc = Doc("doc${docs.size}", parent, extras.getString("_display_name")!!, extras.getString("mime_type")!!)
            docs.add(doc)
            return Bundle().apply { putParcelable("uri", Uri.parse("content://com.android.externalstorage.documents/document/${doc.id}")) }
        }
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
    }

    private class Usb(private val events: MutableList<String>) : Drive(null) {
        var reads = 0
        override fun setSpeedX(speed: Int) {}
        override fun requestSpeed(speedX: Int): org.open2352.player.scsi.SpeedSetResult =
            org.open2352.player.scsi.SpeedSetResult.Accepted
        override fun readCd(lba: Int, sectors: Int): ByteArray {
            reads++; events.add("read"); return ByteArray(sectors * 2352)
        }
        override fun close() { fail("worker must not close borrowed Drive") }
    }

    private class Fixture {
        val context = RuntimeEnvironment.getApplication()
        val media = StorageProviderFixture.register().first
        val documents = Documents().apply {
            attachInfo(context, ProviderInfo().apply { authority = "com.android.externalstorage.documents" })
        }
        val tree = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3AMusic%2FOpen2352")
        val root = DocumentsContract.getTreeDocumentId(tree)
        val audio = linkedMapOf<Uri, ByteArrayOutputStream>()
        val closed = mutableSetOf<Uri>()
        val events = arrayListOf<String>()
        var writeAudio: (() -> Unit)? = null
        val access: RipOutputAccess
        init {
            ShadowContentResolver.registerProviderInternal("com.android.externalstorage.documents", documents)
            context.contentResolver.takePersistableUriPermission(tree, 3)
            val prefs = context.getSharedPreferences("modern-integration", Context.MODE_PRIVATE)
            prefs.edit().clear().putString("cover_tree", tree.toString()).commit()
            access = RipOutputAccess(context, prefs, DiscAlbumSession(), { true }, {}, {}, {}, {}, {})
            Streams.open = { uri ->
                object : ByteArrayOutputStream() {
                    override fun write(bytes: ByteArray, offset: Int, length: Int) {
                        super.write(bytes, offset, length)
                        if (uri.authority == "media") { events.add("copy"); writeAudio?.invoke() }
                    }
                    override fun close() { closed.add(uri); events.add("close") }
                }.also { if (uri.authority == "media") audio[uri] = it else documents.outputs[uri] = it }
            }
        }
        fun metadata(): AlbumMeta = AlbumMeta().apply {
            album = "Integration album"
            coverArt = ByteArrayOutputStream().also {
                android.graphics.Bitmap.createBitmap(2, 2, android.graphics.Bitmap.Config.ARGB_8888)
                    .compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, it)
            }.toByteArray()
        }
        fun toc(): Toc = Toc.parse(byteArrayOf(0, 18, 1, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, -86, 0, 0, 0, 0, 1)).apply {
            tracks.clear(); tracks.add(Toc.Track(1, 100, 132, true)); tracks.add(Toc.Track(2, 132, 164, true))
        }
        fun run(job: RipOutputJob, drive: Usb, meta: AlbumMeta, terminated: (RipSummary) -> Unit = {}): RipEngine {
            val listener = object : RipEngine.Listener {
                override fun onTrackStart(index: Int, total: Int) {}
                override fun onTrackProgress(index: Int, trackPercent: Int, totalPercent: Int) {}
                override fun onTrackDone(index: Int, outFile: File?, ok: Boolean, error: String?) { fail("modern output is URI") }
                override fun onTrackPublished(index: Int, output: RipTrackOutput?, ok: Boolean, error: String?) {
                    if (ok) {
                        assertNull(output!!.legacyFile)
                        assertTrue(closed.contains(output.uri))
                        assertEquals(0, media.entries[output.uri]!!.getAsInteger("is_pending"))
                    }
                }
                override fun onAllDone(okCount: Int, failCount: Int) {}
                override fun onWarning(message: String?) { fail(message) }
                override fun onTerminated(summary: RipSummary) {
                    assertFalse(job.stagingDirectory.exists())
                    assertFalse(media.entries.values.any { it.getAsInteger("is_pending") == 1 })
                    events.add("release"); terminated(summary)
                }
            }
            return RipEngine(drive, toc(), meta, job.stagingDirectory, listener).apply {
                setExtractionMode(org.open2352.player.rip.secure.ExtractionMode.FastReadOnly)
                setOutputJob(job); setCoverFolder(context.contentResolver, tree); start()
            }
        }
        fun finish(engine: RipEngine) {
            val worker = RipEngine::class.java.getDeclaredField("thread").apply { isAccessible = true }.get(engine) as Thread
            worker.join(5000); assertFalse("worker leaked", worker.isAlive)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test fun repeatedBatchesAndCoverOnlyCollisionUseOneFinalAlbumForAudioAndSaf() {
        val f = Fixture()
        f.documents.docs.add(Documents.Doc("cover-only", f.root, "Integration album", DocumentsContract.Document.MIME_TYPE_DIR))
        val names = arrayListOf<String>()
        repeat(2) {
            val job = f.access.allocateJob("Integration album")!!
            names.add(job.albumIdentifier)
            f.finish(f.run(job, Usb(f.events), f.metadata()))
            val audio = f.media.entries.filterValues { it.getAsString("relative_path") == job.relativePath }
            assertEquals(2, audio.size)
            for ((uri, _) in audio) {
                assertTrue(f.audio[uri]!!.size() > 32 * 2352)
                assertEquals("RIFF", String(f.audio[uri]!!.toByteArray(), 0, 4, Charsets.US_ASCII))
            }
            val folder = f.documents.docs.single { it.name == job.albumIdentifier && it.parent == f.root }
            val cover = f.documents.docs.single { it.parent == folder.id && it.name == "cover.jpg" }
            assertTrue(f.documents.outputs.keys.any { DocumentsContract.getDocumentId(it) == cover.id })
            assertFalse(job.displayLocation.contains(f.context.filesDir.absolutePath))
        }
        assertEquals(listOf("Integration album_1", "Integration album_2"), names)
        assertEquals(4, f.media.entries.size)
        assertEquals(2, f.events.count { it == "release" })
    }

    @Test fun cancelDuringRealMultiBufferCopyCleansBeforeLeaseCompletionAndSkipsNextTrack() {
        val f = Fixture()
        val job = f.access.allocateJob("Integration cancellation")!!
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        f.writeAudio = { entered.countDown(); assertTrue(resume.await(5, TimeUnit.SECONDS)) }
        val drive = Usb(f.events)
        var summary: RipSummary? = null
        val engine = f.run(job, drive, f.metadata()) { summary = it }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            engine.cancel()
            assertTrue(engine.isRunning())
            assertFalse(f.events.contains("release"))
        } finally { resume.countDown() }
        f.finish(engine)
        assertEquals(RipSummary(0, 0, true, 2), summary)
        assertEquals(2, drive.reads)
        assertEquals(1, f.media.deleted.size)
        assertTrue(f.media.entries.isEmpty())
        assertTrue(f.events.indexOf("close") < f.events.indexOf("release"))
        assertEquals("release", f.events.last())
    }
}
