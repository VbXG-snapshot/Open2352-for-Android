package org.open2352.player.rip

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.net.Uri
import android.provider.MediaStore
import java.io.File
import java.io.IOException
import java.io.InputStream
import org.open2352.player.BuildConfig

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
    private data class Entry(val path: String, val name: String) {
        val arguments get() = arrayOf(BuildConfig.APPLICATION_ID, path, name)
    }
    private val inserted = mutableMapOf<Uri, Entry>()
    private val pending = "${MediaStore.Audio.Media.IS_PENDING} = 1 AND ${MediaStore.Audio.Media.OWNER_PACKAGE_NAME} = ? " +
        "AND ${MediaStore.Audio.Media.RELATIVE_PATH} = ? AND ${MediaStore.Audio.Media.DISPLAY_NAME} = ?"

    override fun insert(name: String, mime: String, relativePath: String): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, name)
            put(MediaStore.Audio.Media.MIME_TYPE, mime)
            put(MediaStore.Audio.Media.RELATIVE_PATH, relativePath)
            put(MediaStore.Audio.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Cannot allocate audio entry")
        inserted[uri] = Entry(relativePath, name)
        return uri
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
        val entry = inserted[uri] ?: throw IOException("Unreserved audio entry")
        publish(uri, entry)
        inserted.remove(uri)
    }

    private fun publish(uri: Uri, entry: Entry) {
        val values = ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) }
        if (resolver.update(uri, values, pending, entry.arguments) != 1)
            throw IOException("Cannot publish audio entry")
    }

    override fun delete(uri: Uri) {
        val entry = inserted[uri] ?: throw IOException("Unreserved audio entry")
        deletePending(uri, entry)
        inserted.remove(uri)
    }

    private fun deletePending(uri: Uri, entry: Entry) {
        // Repeat the predicates in the mutation: a reset can happen after query().
        if (resolver.delete(uri, pending, entry.arguments) != 1)
            throw IOException("Cannot remove pending audio entry")
    }

    private data class Row(val entry: Entry, val pending: Boolean)

    /** Only an exact, package-owned item can be recovered. In particular an unavailable
     * owner column (some API 29 providers) is not permission to guess or mutate. */
    private fun ownedRow(uri: Uri): Row? {
        val id = ContentUris.parseId(uri)
        require(id > 0 && uri == ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id))
        val columns = arrayOf(MediaStore.Audio.Media.IS_PENDING, MediaStore.Audio.Media.OWNER_PACKAGE_NAME,
            MediaStore.Audio.Media.RELATIVE_PATH, MediaStore.Audio.Media.DISPLAY_NAME)
        resolver.query(uri, columns, null, null, null).use { row ->
            if (row == null) throw IOException("Cannot query audio entry")
            if (!row.moveToFirst()) return null
            if (columns.indices.any { row.isNull(it) } || row.getInt(0) !in 0..1)
                throw IOException("Cannot identify audio entry")
            val owner = row.getString(1)
            val result = Row(Entry(row.getString(2), row.getString(3)), row.getInt(0) == 1)
            if (row.moveToNext()) throw IOException("Ambiguous audio entry")
            return result.takeIf { owner == BuildConfig.APPLICATION_ID }
        }
    }

    private val repairReservations = mutableMapOf<Uri, String>()

    /** Return true if staging must be retained. Only the allocator can match an
     * inactive .album/.pending pair to the outstanding repair in this process. */
    internal fun recoverPending(uri: Uri, path: String, journaled: Boolean, reserved: Boolean): Boolean {
        val row = ownedRow(uri) ?: return reserved
        if (!row.pending) return false
        if (row.entry.path != path) return reserved
        if (reserved) {
            if (journaled) repairReservations[uri] = path
        } else deletePending(uri, row.entry)
        return reserved
    }

    internal fun reconcileRepair(uri: Uri, path: String, name: String, intent: Boolean,
                                 gate: RipCommitGate, expires: Long, verify: (InputStream) -> Unit) {
        val row = ownedRow(uri) ?: throw IOException("Missing or unowned repair")
        if (row.entry != Entry(path, name) || (row.pending && (!intent || repairReservations[uri] != path)))
            throw IOException("Repair identity changed or reservation lost")
        (resolver.openInputStream(uri) ?: throw IOException("Cannot verify repair")).use(verify)
        if (ownedRow(uri) != row) throw IOException("Repair changed during verification")
        if (row.pending) {
            gate.commit {
                if (System.currentTimeMillis() >= expires) throw IOException("Repair capture expired")
                publish(uri, row.entry)
            } ?: throw RipCancelledException()
            if (ownedRow(uri) != row.copy(pending = false)) throw IOException("Cannot confirm repair publication")
        }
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
    private var uncertain: Uri? = null
    private val journal = File(stagingDirectory, ".pending")
    fun trackFile(name: String): File = File(legacyDirectory ?: stagingDirectory, name)
    private fun journal() {
        if (publication != null) journal.outputStream().use {
            it.write(pending.joinToString("\n").toByteArray())
            if (pending.isNotEmpty()) it.fd.sync()
        }
    }
    internal fun reconcileRepair(uri: Uri, location: String, name: String, intent: Boolean,
                                 gate: RipCommitGate, expires: Long, verify: (InputStream) -> Unit) =
        (publication as? MediaStorePublication)?.reconcileRepair(uri, location, name, intent, gate, expires, verify)
            ?: throw IOException("Cannot reconcile repair publication")

    fun publish(file: File, gate: RipCommitGate): RipTrackOutput? = publish(file, gate, null)

    internal fun publish(file: File, gate: RipCommitGate, beforeCommit: ((RipTrackOutput) -> Unit)?): RipTrackOutput? {
        if (publication == null) {
            require(beforeCommit == null)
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
                val output = RipTrackOutput(uri, null, displayLocation)
                beforeCommit?.invoke(output)
                // An exception from commit can mean the reply was lost *after* the
                // row became visible. Only a verified retry may resolve the intent.
                if (beforeCommit != null) uncertain = uri
                publication.commit(uri)
                uncertain = null
                committed = true
                output
            }
            return result
        } finally {
            if (uri != null) {
                if (committed) {
                    pending.remove(uri)
                    // Publication is irrevocable; a housekeeping error cannot undo success.
                    try { journal() } catch (_: IOException) { }
                } else if (uri != uncertain) {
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
                if (uri == uncertain) continue // Keep the private album and item reservation for reconciliation.
                publication?.delete(uri); pending.remove(uri); journal()
            }
            if (publication != null && pending.isEmpty()) stagingDirectory.deleteRecursively()
        } finally { onClosed?.invoke() }
    }
}
