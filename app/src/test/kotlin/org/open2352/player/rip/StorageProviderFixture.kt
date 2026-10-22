package org.open2352.player.rip

import android.content.*
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.MediaStore
import android.provider.DocumentsContract
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadows.ShadowContentResolver

/** Stateful provider boundary; allocation/publishing decisions remain production code. */
class StorageProviderFixture : ContentProvider() {
    val paths = mutableListOf<String>()
    val covers = mutableListOf<String>()
    val entries = linkedMapOf<Uri, ContentValues>()
    val deleted = mutableListOf<Uri>()
    var rejectCommit = false
    var rejectRecovery = false
    override fun onCreate() = true
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor {
        if (rejectRecovery && selection != null) throw java.io.IOException("recovery unavailable")
        val cursor = MatrixCursor(projection)
        if (uri.authority == "com.android.externalstorage.documents") {
            for (name in covers) cursor.addRow(projection!!.map { if (it == DocumentsContract.Document.COLUMN_DISPLAY_NAME) name else name }.toTypedArray())
        } else if (entries.containsKey(uri)) {
            cursor.addRow(projection!!.map { entries[uri]!!.get(it) }.toTypedArray())
        } else if (uri == MediaStore.Audio.Media.EXTERNAL_CONTENT_URI) {
            for (path in paths) cursor.addRow(arrayOf(path))
            for ((entryUri, values) in entries) {
                if (selection != null && (values.getAsString("relative_path") != args?.get(0) || values.getAsInteger("is_pending") != 1)) continue
                cursor.addRow(projection!!.map { column ->
                    if (column == "_id") entryUri.lastPathSegment else values.get(column)
                }.toTypedArray())
            }
        }
        return cursor
    }
    override fun insert(uri: Uri, values: ContentValues?): Uri {
        val result = Uri.parse("content://media/external/audio/media/${entries.size + 1}")
        entries[result] = ContentValues(values); return result
    }
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int {
        if (rejectCommit) return 0
        val entry = entries[uri] ?: return 0; entry.putAll(values); return 1
    }
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int {
        if (entries.remove(uri) == null) return 0; deleted.add(uri); return 1
    }
    override fun getType(uri: Uri): String? = null
    companion object {
        fun register(): Pair<StorageProviderFixture, StorageProviderFixture> {
            val context = RuntimeEnvironment.getApplication()
            val media = StorageProviderFixture(); media.attachInfo(context, ProviderInfo().apply { authority = "media" })
            val documents = StorageProviderFixture(); documents.attachInfo(context, ProviderInfo().apply { authority = "com.android.externalstorage.documents" })
            ShadowContentResolver.registerProviderInternal("media", media)
            ShadowContentResolver.registerProviderInternal("com.android.externalstorage.documents", documents)
            return media to documents
        }
    }
}
