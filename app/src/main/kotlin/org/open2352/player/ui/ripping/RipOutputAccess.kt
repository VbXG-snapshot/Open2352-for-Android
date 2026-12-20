package org.open2352.player.ui.ripping

import android.app.Activity
import android.content.*
import android.content.pm.PackageManager
import android.net.Uri
import android.os.*
import android.provider.DocumentsContract
import org.open2352.player.R
import org.open2352.player.scsi.Toc
import org.open2352.player.rip.*
import org.open2352.player.rip.verification.jobs.VerificationJobs
import org.open2352.player.rip.verification.publication.RepairPublicationJournal
import android.provider.MediaStore
import java.io.IOException
import java.util.UUID
import org.open2352.player.ui.album.DiscAlbumSession
import java.io.File
import java.util.regex.Pattern

/** Output authorization and directory rules, independent of the rip engine and Activity host. */
class RipOutputAccess(
    private val context: Context,
    private val prefs: SharedPreferences,
    private val albumSession: DiscAlbumSession,
    private val ripMode: () -> Boolean,
    private val launchFolder: (Intent) -> Unit,
    private val requestStorage: () -> Unit,
    private val toast: (String?) -> Unit,
    private val resumeBegin: () -> Unit,
    private val resumeStart: () -> Unit,
    private val nowMillis: () -> Long = System::currentTimeMillis
) {
    private var pendingCoverFolderToc: Toc? = null

    fun grantedCoverTree(): Uri? {
        val saved = prefs.getString("cover_tree", null) ?: return null
        val tree = Uri.parse(saved)
        for (permission in context.contentResolver.persistedUriPermissions) {
            if (tree == permission.uri && permission.isReadPermission && permission.isWritePermission) {
                return tree
            }
        }
        return null
    }

    /** Main-thread gate: capture the disc before launching; true means beginRip must wait. */
    fun requestCoverFolderIfNeeded(): Boolean {
        if (Build.VERSION.SDK_INT < 29 ||
            albumSession.meta == null ||
            albumSession.meta!!.coverArt == null ||
            albumSession.meta!!.coverArt!!.isEmpty() ||
            grantedCoverTree() != null
        ) {
            return false
        }
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
        intent.addFlags(
            Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
        )
        intent.putExtra(
            DocumentsContract.EXTRA_INITIAL_URI,
            DocumentsContract.buildDocumentUri(
                "com.android.externalstorage.documents",
                "primary:Music/Open2352"
            )
        )
        pendingCoverFolderToc = albumSession.toc
        toast(context.getString(R.string.cover_folder_permission))
        try {
            launchFolder(intent)
        } catch (e: ActivityNotFoundException) {
            pendingCoverFolderToc = null
            toast(context.getString(R.string.toast_cover_picker_missing))
        }
        return true
    }

    /** Consume the request first; persist authorization before checking the rip continuation. */
    fun onCoverFolderResult(resultCode: Int, data: Intent?) {
        val requestedToc = pendingCoverFolderToc
        pendingCoverFolderToc = null
        if (resultCode != Activity.RESULT_OK || data == null || data.data == null) {
            toast(context.getString(R.string.cover_folder_cancelled))
            return
        }
        val tree = data.data!!
        if ("com.android.externalstorage.documents" != tree.authority ||
            "primary:Music/Open2352" != DocumentsContract.getTreeDocumentId(tree)
        ) {
            toast(context.getString(R.string.cover_folder_invalid))
            return
        }
        val requiredFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        if (data.flags and requiredFlags != requiredFlags) {
            toast(context.getString(R.string.cover_folder_cancelled))
            return
        }
        try {
            context.contentResolver.takePersistableUriPermission(
                tree,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
            prefs.edit().putString("cover_tree", tree.toString()).apply()
        } catch (e: SecurityException) {
            toast(context.getString(R.string.cover_folder_cancelled))
            return
        }
        if (requestedToc === albumSession.toc &&
            albumSession.discPresent &&
            ripMode() &&
            grantedCoverTree() != null
        ) {
            resumeBegin()
        }
    }

    fun requestStorageIfNeeded(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
            context.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
                PackageManager.PERMISSION_GRANTED
        ) {
            requestStorage()
            return true
        }
        return false
    }

    /** Legacy storage grant resumes delayed start, not the SAF begin continuation. */
    fun onStorageResult(grantResults: IntArray) {
        if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            resumeStart()
        } else {
            toast(context.getString(R.string.perm_storage_rationale))
        }
    }

    private fun pendingUris(directory: File): Set<Uri> {
        val journal = File(directory, ".pending")
        if (!journal.exists()) return emptySet()
        if (journal.canonicalFile != journal || !journal.isFile || journal.length() > 65536L)
            throw IOException("Cannot identify pending output")
        return journal.readLines().filter { it.isNotBlank() }.mapTo(mutableSetOf(), Uri::parse)
    }

    /** Both the pre-insert album reservation and the optional item journal are
     * private. A URI alone (or an album currently held by another writer) is never
     * authority to delete. Never publish on allocation: only a verified retry may. */
    private fun recoverStaging(root: File, publication: MediaStorePublication) {
        val directories = root.listFiles() ?: throw IOException("Cannot enumerate output reservations")
        val reserved by lazy { RepairPublicationJournal.reservedMedia(context.noBackupFilesDir) }
        for (directory in directories) {
            if (directory in activeStaging || !directory.isDirectory || directory.canonicalFile != directory) continue
            try {
                val marker = File(directory, ".album")
                if (!marker.isFile || marker.canonicalFile != marker || marker.length() !in 1L..4096L) continue
                val album = marker.readText()
                if (album != sanitizeDirName(album) || album in activeStaging.values || album == "." || album == "..") continue
                val path = "Music/Open2352/$album/"
                val journaled = pendingUris(directory)
                val repair = RepairPublicationJournal.stagedMedia(directory, path, context.noBackupFilesDir)
                if (repair != null) {
                    // A repair intent reserves exactly one item, never the other rows in its album.
                    val uri = repair.uri
                    if (journaled.singleOrNull() != uri || activeStaging.keys.any { uri in pendingUris(it) }) continue
                    if (uri !in reserved && repair.expired(nowMillis())) {
                        discardExpired(directory, album, path, repair)
                    } else if (!repair.copying && !publication.recoverPending(uri, path, journaled = true, reserved = true) &&
                        (repair.name == null || !File(directory, repair.name).exists())) {
                        repair.release(directory)
                    }
                    continue
                }
                val candidates = mutableSetOf<Uri>()
                val collection = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
                context.contentResolver.query(collection, arrayOf(MediaStore.Audio.Media._ID),
                    "${MediaStore.Audio.Media.RELATIVE_PATH} = ? AND ${MediaStore.Audio.Media.IS_PENDING} = 1",
                    arrayOf(path), null).use { rows ->
                    if (rows == null) throw IOException("Cannot recover reserved album")
                    while (rows.moveToNext()) candidates += ContentUris.withAppendedId(collection, rows.getLong(0))
                }
                candidates.addAll(journaled)
                var retain = false
                for (uri in candidates) {
                    try {
                        if (activeStaging.keys.any { uri in pendingUris(it) } ||
                            publication.recoverPending(uri, path, uri in journaled, uri in reserved))
                            retain = true
                    } catch (_: Exception) { retain = true }
                }
                if (!retain) directory.deleteRecursively()
            } catch (_: Exception) { /* Keep the reservation for a later recovery attempt. */ }
        }
    }

    // Allocation can run on the UI thread. Reserve the old album until the worker
    // finishes hashing; never hold the allocator lock while reading a full track.
    private fun discardExpired(directory: File, album: String, path: String, repair: RepairPublicationJournal.StagedMedia) {
        val app = context.applicationContext
        activeStaging[directory] = album
        VerificationJobs.worker.execute {
            try {
                fun stillOurs() = synchronized(allocationLock) {
                    val marker = File(directory, ".album")
                    directory.canonicalFile == directory && marker.canonicalFile == marker &&
                        marker.length() in 1L..4096L && marker.readText() == album &&
                        pendingUris(directory).singleOrNull() == repair.uri &&
                        activeStaging.keys.none { it != directory && repair.uri in pendingUris(it) } &&
                        repair == RepairPublicationJournal.stagedMedia(directory, path, app.noBackupFilesDir) &&
                        repair.uri !in RepairPublicationJournal.reservedMedia(app.noBackupFilesDir) && repair.expired(nowMillis())
                }
                if (!stillOurs()) return@execute
                MediaStorePublication(app.contentResolver).discardExpiredRepair(
                    repair.uri, path, requireNotNull(repair.name), { repair.verifyPending(directory, it) }, ::stillOurs)
                if (stillOurs()) repair.release(directory)
            } catch (_: Exception) { /* Keep the reservation for the next allocation. */ }
            finally { synchronized(allocationLock) { activeStaging.remove(directory) } }
        }
    }

    /** Recover only our journaled pending entries, never a global MediaStore sweep. */
    fun allocateJob(album: String?): RipOutputJob? = synchronized(allocationLock) {
        if (Build.VERSION.SDK_INT < 29) {
            val dir = createOutputDir(album) ?: return@synchronized null
            return@synchronized RipOutputJob(dir.name, dir, dir, null)
        }
        try {
            val root = File(context.filesDir.canonicalFile, "rip-staging").apply { mkdirs() }
            if (root.canonicalFile != root) return@synchronized null
            val publication = MediaStorePublication(context.contentResolver)
            recoverStaging(root, publication)

            val used = reservedAlbums.toMutableSet().apply { addAll(activeStaging.values) }
            // Failed recovery keeps exclusive ownership, including after process restart.
            // Do not reuse its album path while a future recovery can still delete pending rows.
            for (directory in root.listFiles().orEmpty()) {
                if (directory in activeStaging) continue
                val marker = File(directory, ".album")
                if (directory.isDirectory && marker.exists()) used.add(marker.readText())
            }
            context.contentResolver.query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Audio.Media.RELATIVE_PATH), null, null, null).use { cursor ->
                if (cursor == null) throw IOException("Cannot query audio directories")
                while (cursor.moveToNext()) {
                    val path = cursor.getString(0) ?: continue
                    if (path.startsWith("Music/Open2352/")) used.add(path.removePrefix("Music/Open2352/").trimEnd('/'))
                }
            }
            val publicRoot = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), "Open2352")
            publicRoot.listFiles()?.forEach { used.add(it.name) }
            grantedCoverTree()?.let { used.addAll(CoverFolder.albumDirectories(context.contentResolver, it)) }
            val base = sanitizeDirName(album)
            var name = base; var suffix = 1
            while (used.contains(name)) name = "${base}_${suffix++}"
            val staging = File(root, UUID.randomUUID().toString())
            if (!staging.mkdir()) return@synchronized null
            try { File(staging, ".album").outputStream().use { it.write(name.toByteArray()); it.fd.sync() } }
            catch (e: IOException) { staging.deleteRecursively(); throw e }
            reservedAlbums.add(name); activeStaging[staging] = name
            RipOutputJob(name, staging, null, publication) {
                synchronized(allocationLock) { activeStaging.remove(staging) }
            }
        } catch (_: Exception) { null }
    }

    fun createOutputDir(album: String?): File? {
        val music = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC)
            ?: return null
        val base = File(File(music, "Open2352"), sanitizeDirName(album))
        var directory = base
        var suffix = 1
        while (directory.exists()) {
            directory = File(base.absolutePath + "_" + suffix)
            suffix++
        }
        return if (directory.mkdirs() || directory.isDirectory) directory else null
    }

    companion object {
        private val allocationLock = Any()
        private val reservedAlbums = mutableSetOf<String>()
        private val activeStaging = mutableMapOf<File, String>()
    }

    private fun sanitizeDirName(name: String?): String {
        val sanitizedName = if (name == null) {
            ""
        } else {
            Pattern.compile("[\\\\/<>\"|?*:]")
                .matcher(name)
                .replaceAll("_")
                .trim { character -> character <= ' ' }
        }
        return if (sanitizedName.isNotEmpty()) sanitizedName else "Unknown Album"
    }
}
