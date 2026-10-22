package org.open2352.player.rip

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import java.io.IOException

/** Writes a sidecar through the user-granted Music/Open2352 document tree. */
class CoverFolder private constructor() {
    companion object {
        @JvmStatic
        fun albumDirectories(resolver: ContentResolver, tree: Uri): Set<String> {
            val root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(root))
            val names = mutableSetOf<String>()
            resolver.query(children, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null).use { cursor ->
                if (cursor == null) throw IOException("Cannot query cover directories")
                while (cursor.moveToNext()) names.add(cursor.getString(0))
            }
            return names
        }

        @JvmStatic
        @Throws(IOException::class)
        fun write(resolver: ContentResolver?, tree: Uri?, albumDir: String?, jpeg: ByteArray?) {
            val root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            var folder = child(resolver, tree, root, albumDir)
            if (folder == null) {
                folder = DocumentsContract.createDocument(resolver!!, root, DocumentsContract.Document.MIME_TYPE_DIR, albumDir!!)
            }
            if (folder == null) throw IOException("Cannot access album directory")
            var cover = child(resolver, tree, folder, "cover.jpg")
            if (cover == null) cover = DocumentsContract.createDocument(resolver!!, folder, "image/jpeg", "cover.jpg")
            if (cover == null) throw IOException("Cannot create cover document")
            resolver!!.openOutputStream(cover, "wt").use { out ->
                if (out == null) throw IOException("Cannot open cover document")
                out.write(jpeg)
            }
        }

        @Throws(IOException::class)
        private fun child(resolver: ContentResolver?, tree: Uri?, parent: Uri?, name: String?): Uri? {
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(parent))
            resolver!!.query(children, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null).use { cursor ->
                if (cursor == null) throw IOException("Cannot query directory")
                while (cursor.moveToNext()) {
                    if (name!!.equals(cursor.getString(1))) {
                        return DocumentsContract.buildDocumentUriUsingTree(tree, cursor.getString(0))
                    }
                }
            }
            return null
        }
    }
}
