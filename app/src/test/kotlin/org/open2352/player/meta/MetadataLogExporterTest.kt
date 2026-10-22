package org.open2352.player.meta

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class MetadataLogExporterTest {
    class Downloads : ContentProvider() {
        lateinit var file: File
        var inserted: ContentValues? = null
        var published = false
        var deleted = false
        var failWrite = false
        override fun onCreate() = true
        override fun insert(uri: Uri, values: ContentValues?): Uri { inserted = ContentValues(values); return Uri.parse("content://media/external/downloads/12") }
        override fun update(uri: Uri, values: ContentValues?, s: String?, a: Array<out String>?): Int { published = values?.getAsInteger("is_pending") == 0; return 1 }
        override fun delete(uri: Uri, s: String?, a: Array<out String>?): Int { deleted = true; return 1 }
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            if (failWrite) throw java.io.IOException("disk full")
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE)
        }
        override fun query(u: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = null
        override fun getType(uri: Uri) = "text/plain"
    }
    @Test fun publishesOnlyCompletedUtf8LogInPublicDownloads() {
        val context = RuntimeEnvironment.getApplication()
        val provider = Downloads().also { it.file = File(context.cacheDir, "export-test.txt") }
        provider.attachInfo(context, android.content.pm.ProviderInfo().apply { authority = "media" })
        ShadowContentResolver.registerProviderInternal("media", provider)
        MetadataLogExporter.saveDownloads(context.contentResolver, "lookup.txt", "请求日志")
        assertEquals("Download", provider.inserted!!.getAsString("relative_path"))
        assertEquals("lookup.txt", provider.inserted!!.getAsString("_display_name"))
        assertEquals("请求日志", provider.file.readText())
        assertTrue(provider.published); assertFalse(provider.deleted)
    }
    @Test fun failedWriteDeletesUnpublishedDownloadAndPropagatesOriginalError() {
        val context = RuntimeEnvironment.getApplication()
        val provider = Downloads().also { it.failWrite = true }
        provider.attachInfo(context, android.content.pm.ProviderInfo().apply { authority = "media" })
        ShadowContentResolver.registerProviderInternal("media", provider)
        val error = assertThrows(java.io.IOException::class.java) {
            MetadataLogExporter.saveDownloads(context.contentResolver, "lookup.txt", "log")
        }
        assertEquals("disk full", error.message); assertTrue(provider.deleted); assertFalse(provider.published)
    }
}
