package org.open2352.player.meta

import android.content.ContentResolver
import android.content.ContentValues
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.IOException

object MetadataLogExporter {
    fun write(resolver: ContentResolver, uri: Uri, log: String) {
        val output = resolver.openOutputStream(uri, "wt") ?: throw IOException("无法打开日志文件")
        output.use { it.write(log.toByteArray(Charsets.UTF_8)); it.flush() }
    }
    @android.annotation.TargetApi(29)
    fun saveDownloads(resolver: ContentResolver, name: String, log: String): Uri {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("无法创建 Download 日志文件")
        try {
            write(resolver, uri, log)
            val published = resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            if (published < 1) throw IOException("无法发布日志文件")
            return uri
        } catch (e: Exception) {
            try { resolver.delete(uri, null, null) } catch (cleanup: Exception) { e.addSuppressed(cleanup) }
            throw e
        }
    }
}
