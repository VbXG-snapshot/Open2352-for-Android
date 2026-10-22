package org.open2352.player.rip

import android.content.ContentResolver
import android.content.ContentValues
import android.net.Uri
import android.provider.MediaStore
import java.io.File
import java.io.IOException

/** Final output is never a staging-file alias. */
data class RipTrackOutput(val uri: Uri?, val legacyFile: File?, val displayLocation: String)
data class RipSummary(val succeeded: Int, val failed: Int, val cancelled: Boolean, val cancelledTracks: Int = 0)

/** USB reads/copies stay outside this lock; the publication decision and cancel share it. */
class RipCommitGate {
    @Volatile private var cancelled = false
    @Synchronized fun cancel() { cancelled = true }
    fun isCancelled(): Boolean = cancelled
    @Synchronized fun <T> commit(action: () -> T): T? = if (cancelled) null else action()
}

interface AudioPublication {
    fun insert(name: String, mime: String, relativePath: String): Uri
    fun copy(source: File, uri: Uri, cancelled: () -> Boolean)
    fun commit(uri: Uri)
    fun delete(uri: Uri)
}

/** API29 implementation. Both stream closes must succeed before pending is cleared. */
class MediaStorePublication(private val resolver: ContentResolver) : AudioPublication {
    override fun insert(name: String, mime: String, relativePath: String): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, name)
            put(MediaStore.Audio.Media.MIME_TYPE, mime)
            put(MediaStore.Audio.Media.RELATIVE_PATH, relativePath)
            put(MediaStore.Audio.Media.IS_PENDING, 1)
        }
        return resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Cannot allocate audio entry")
    }
    override fun copy(source: File, uri: Uri, cancelled: () -> Boolean) {
        source.inputStream().use { input ->
            (resolver.openOutputStream(uri, "w") ?: throw IOException("Cannot open audio entry")).use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    if (cancelled()) throw RipCancelledException()
                    val n = input.read(buffer)
                    if (n < 0) break
                    output.write(buffer, 0, n)
                }
            }
        }
    }
    override fun commit(uri: Uri) {
        if (resolver.update(uri, ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) }, null, null) != 1)
            throw IOException("Cannot publish audio entry")
    }
    override fun delete(uri: Uri) {
        if (resolver.delete(uri, null, null) != 1) throw IOException("Cannot remove pending audio entry")
    }
}
class RipCancelledException : IOException("已取消")

/** One allocated final album name for every audio track, sidecar and UI hint in this job. */
class RipOutputJob(
    val albumIdentifier: String,
    val stagingDirectory: File,
    val legacyDirectory: File?,
    private val publication: AudioPublication?,
    private val onClosed: (() -> Unit)? = null
) {
    val relativePath = "Music/Open2352/$albumIdentifier/"
    val displayLocation: String get() = legacyDirectory?.absolutePath ?: relativePath
    private val pending = linkedSetOf<Uri>()
    private val journal = File(stagingDirectory, ".pending")
    fun trackFile(name: String): File = File(legacyDirectory ?: stagingDirectory, name)
    private fun journal() {
        if (publication != null) journal.writeText(pending.joinToString("\n"))
    }
    fun publish(file: File, gate: RipCommitGate): RipTrackOutput? {
        if (publication == null) {
            val result = gate.commit { RipTrackOutput(null, file, displayLocation) }
            if (result == null) file.delete()
            return result
        }
        var uri: Uri? = null
        var committed = false
        try {
            if (gate.isCancelled()) return null
            uri = publication.insert(file.name, if (file.extension == "flac") "audio/flac" else "audio/wav", relativePath)
            pending.add(uri); journal()
            publication.copy(file, uri, gate::isCancelled)
            val result = gate.commit {
                publication.commit(uri)
                committed = true
                RipTrackOutput(uri, null, displayLocation)
            }
            return result
        } finally {
            if (uri != null) {
                if (committed) {
                    pending.remove(uri)
                    // Publication is irrevocable; a housekeeping error cannot undo success.
                    try { journal() } catch (_: IOException) { }
                } else {
                    // Keep the owned URI journal if deletion fails, so recovery can retry.
                    try { publication.delete(uri); pending.remove(uri); journal() }
                    finally { file.delete() }
                }
            }
            file.delete()
        }
    }
    fun close() {
        try {
            for (uri in pending.toList()) {
                publication?.delete(uri); pending.remove(uri); journal()
            }
            if (publication != null && pending.isEmpty()) stagingDirectory.deleteRecursively()
        } finally { onClosed?.invoke() }
    }
}
