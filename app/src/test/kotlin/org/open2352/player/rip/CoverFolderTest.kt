package org.open2352.player.rip

import android.content.*
import android.database.*
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowContentResolver
import java.io.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [CoverFolderTest.StreamShadow::class])
class CoverFolderTest {
    @Implements(ContentResolver::class)
    class StreamShadow : ShadowContentResolver() {
        @Implementation override fun openOutputStream(target: Uri, requested: String): OutputStream? {
            permissionProvider?.requireWrite()
            mode = requested; uri = target; return stream
        }
        companion object {
            @JvmField var stream: OutputStream? = null
            @JvmField var mode: String? = null
            @JvmField var uri: Uri? = null
            var permissionProvider: Provider? = null
        }
    }
    @Before fun resetStream() { StreamShadow.stream = null; StreamShadow.mode = null; StreamShadow.uri = null; StreamShadow.permissionProvider = null }
    @Test fun existingDocumentsQueryInOrderWriteWtAndCloseOnSuccess() {
        val provider = Provider(); provider.existing = true; ShadowContentResolver.registerProviderInternal("covers", provider)
        val output = object : ByteArrayOutputStream() { override fun close() { provider.events.add("close"); super.close() } }; StreamShadow.stream = output
        CoverFolder.write(RuntimeEnvironment.getApplication().contentResolver, TREE, "Album", byteArrayOf(0, -1, 2))
        assertEquals(listOf("query:root", "query:album", "close"), provider.events); assertArrayEquals(byteArrayOf(0, -1, 2), output.toByteArray()); assertEquals("wt", StreamShadow.mode)
        assertEquals("cover", DocumentsContract.getDocumentId(StreamShadow.uri)); assertEquals(0, provider.creates); for (cursor in provider.cursors) assertTrue(cursor.isClosed)
    }
    @Test fun missingDocumentsCreateDirectoryThenJpegAndNullStreamRaisesIOException() {
        val provider = Provider(); ShadowContentResolver.registerProviderInternal("covers", provider)
        try { CoverFolder.write(RuntimeEnvironment.getApplication().contentResolver, TREE, "Album", byteArrayOf(1)); fail() } catch (e: IOException) { assertEquals("Cannot open cover document", e.message) }
        assertEquals(listOf("query:root", "create:Album:vnd.android.document/directory", "query:album", "create:cover.jpg:image/jpeg"), provider.events)
        assertEquals("wt", StreamShadow.mode); for (cursor in provider.cursors) assertTrue(cursor.isClosed)
    }
    @Test fun writeFailureStillClosesAndSuppressesCloseFailure() {
        val provider = Provider(); provider.existing = true; ShadowContentResolver.registerProviderInternal("covers", provider)
        val write = IOException("write"); val close = IOException("close"); var closes = 0
        StreamShadow.stream = object : OutputStream() { override fun write(b: Int) { throw write }; override fun close() { closes++; throw close } }
        try { CoverFolder.write(RuntimeEnvironment.getApplication().contentResolver, TREE, "Album", byteArrayOf(1)); fail() } catch (e: IOException) { assertSame(write, e); assertArrayEquals(arrayOf<Throwable>(close), e.suppressed) }
        assertEquals(1, closes)
    }
    @Test fun successfulWritePropagatesCloseFailure() {
        val provider = Provider(); provider.existing = true; ShadowContentResolver.registerProviderInternal("covers", provider); val close = IOException("close")
        StreamShadow.stream = object : ByteArrayOutputStream() { override fun close() { throw close } }
        try { CoverFolder.write(RuntimeEnvironment.getApplication().contentResolver, TREE, "Album", byteArrayOf(1)); fail() } catch (e: IOException) { assertSame(close, e); assertEquals(0, e.suppressed.size) }
    }
    class Provider : ContentProvider() {
        val events = arrayListOf<String>(); var existing = false; var nullQuery = false; var nullCreate = false; var queries = 0; var creates = 0; val cursors = arrayListOf<Cursor>()
        var permissionResolver: ContentResolver? = null
        var permissionTree: Uri? = null
        fun requireWrite() {
            if (permissionResolver != null && !permissionResolver!!.persistedUriPermissions.any {
                it.uri == permissionTree && it.isWritePermission
            }) throw SecurityException("write grant required")
        }
        override fun onCreate() = true
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor? {
            if (permissionResolver != null && !permissionResolver!!.persistedUriPermissions.any {
                it.uri == permissionTree && it.isReadPermission
            }) throw SecurityException("read grant required")
            events.add("query:" + DocumentsContract.getDocumentId(uri)); assertArrayEquals(arrayOf("document_id", "_display_name"), projection)
            assertNull(selection); assertNull(args); assertNull(sort); if (nullQuery) return null
            val cursor = MatrixCursor(projection); queries++; cursor.addRow(arrayOf("other", "unrelated"))
            if (existing) cursor.addRow(arrayOf(if (queries == 1) "album" else "cover", if (queries == 1) "Album" else "cover.jpg"))
            cursors.add(cursor); return cursor
        }
        override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
            requireWrite()
            assertEquals("android:createDocument", method); creates++; events.add("create:" + extras!!.getString("_display_name") + ":" + extras.getString("mime_type"))
            val result = Bundle(); if (!nullCreate) result.putParcelable("uri", Uri.parse("content://${permissionTree?.authority ?: "covers"}/tree/root/document/" + if (creates == 1) "album" else "cover")); return result
        }
        override fun getType(uri: Uri): String? = null
        override fun insert(u: Uri, v: ContentValues?): Uri? = throw UnsupportedOperationException()
        override fun delete(u: Uri, s: String?, a: Array<out String>?): Int = throw UnsupportedOperationException()
        override fun update(u: Uri, v: ContentValues?, s: String?, a: Array<out String>?): Int = throw UnsupportedOperationException()
    }
    @Test fun nullQueryRaisesCheckedIOExceptionAndStaticDescriptorRemains() {
        val provider = Provider(); provider.nullQuery = true; ShadowContentResolver.registerProviderInternal("covers", provider)
        try { CoverFolder.write(RuntimeEnvironment.getApplication().contentResolver, TREE, "Album", byteArrayOf(1)); fail() } catch (e: IOException) { assertEquals("Cannot query directory", e.message) }
        assertArrayEquals(arrayOf(IOException::class.java), CoverFolder::class.java.getMethod("write", ContentResolver::class.java, Uri::class.java, String::class.java, ByteArray::class.java).exceptionTypes)
    }
    @Test fun createFailureClosesQueryBeforeAttemptingDirectoryCreation() {
        val provider = Provider(); provider.nullCreate = true; ShadowContentResolver.registerProviderInternal("covers", provider)
        try { CoverFolder.write(RuntimeEnvironment.getApplication().contentResolver, TREE, "Album", byteArrayOf(1)); fail() } catch (e: IOException) { assertEquals("Cannot access album directory", e.message) }
        assertEquals(listOf("query:root", "create:Album:vnd.android.document/directory"), provider.events); assertEquals(1, provider.cursors.size); assertTrue(provider.cursors[0].isClosed)
    }
    @Test fun writeOnlyGrantCannotQueryDirectory() {
        val resolver = RuntimeEnvironment.getApplication().contentResolver
        val provider = Provider().also { it.permissionResolver = resolver; it.permissionTree = TREE }
        ShadowContentResolver.registerProviderInternal("covers", provider)
        resolver.takePersistableUriPermission(TREE, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        try {
            CoverFolder.write(resolver, TREE, "Album", byteArrayOf(1))
            fail("write-only authorization must not permit directory queries")
        } catch (e: SecurityException) {
            assertEquals("read grant required", e.message)
        }
        assertTrue(provider.events.isEmpty())
        assertNull(StreamShadow.mode)
    }

    @Test
    @Config(sdk = [29])
    fun newlySelectedReadWriteTreePersistsBeforeDirectoryQueriesAndCoverWrite() {
        val context = RuntimeEnvironment.getApplication()
        val resolver = context.contentResolver
        val tree = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3AMusic%2FOpen2352")
        val provider = Provider().also { it.permissionResolver = resolver; it.permissionTree = tree }
        provider.attachInfo(context, android.content.pm.ProviderInfo().also { it.authority = tree.authority })
        ShadowContentResolver.registerProviderInternal(tree.authority, provider)
        val output = object : ByteArrayOutputStream() {
            override fun close() { provider.events.add("close"); super.close() }
        }
        StreamShadow.permissionProvider = provider
        StreamShadow.stream = output
        val prefs = context.getSharedPreferences("cover-boundary", Context.MODE_PRIVATE)
        val session = org.open2352.player.ui.album.DiscAlbumSession()
        session.onTrackList(org.open2352.player.ui.MainActivityFixture.disc())
        session.updateAlbum("Album", "", "", "", "", "", "", byteArrayOf(0, -1, 2))
        var continuations = 0
        val access = org.open2352.player.ui.ripping.RipOutputAccess(
            context, prefs, session, { true }, {}, {}, {}, {
                assertEquals(tree.toString(), prefs.getString("cover_tree", null))
                assertTrue(resolver.persistedUriPermissions.single().isReadPermission)
                assertTrue(resolver.persistedUriPermissions.single().isWritePermission)
                CoverFolder.write(resolver, tree, "Album", session.meta!!.coverArt)
                continuations++
            }, {}
        )
        assertTrue(access.requestCoverFolderIfNeeded())
        access.onCoverFolderResult(android.app.Activity.RESULT_OK, Intent().setData(tree).setFlags(3))
        assertEquals(1, continuations)
        assertEquals(listOf("query:primary:Music/Open2352", "create:Album:vnd.android.document/directory",
            "query:album", "create:cover.jpg:image/jpeg", "close"), provider.events)
        assertArrayEquals(byteArrayOf(0, -1, 2), output.toByteArray())
        assertEquals("wt", StreamShadow.mode)
        assertEquals("cover", DocumentsContract.getDocumentId(StreamShadow.uri))
        assertTrue(provider.cursors.all { it.isClosed })
    }

    companion object { @JvmField val TREE: Uri = Uri.parse("content://covers/tree/root") }
}
