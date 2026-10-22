package org.open2352.player.ui.editor

import android.os.Handler
import org.open2352.player.meta.CoverImage
import org.open2352.player.scsi.Toc
import java.io.IOException
import java.io.InputStream

/** Stream-only worker: no Activity or View ownership; acceptance belongs to the editor. */
class CoverImporter(
    private val open: () -> InputStream?,
    private val main: Handler
) {
    /**
     * Opens and owns the stream on the worker, closing it before main-handler delivery.
     * Read/decode/runtime failures deliver null with the original session and TOC identity.
     * The caller decides whether a completed result still belongs to its live editor.
     */
    fun import(
        session: Int,
        toc: Toc?,
        result: (Int, Toc?, ByteArray?) -> Unit
    ): Thread {
        val worker = Thread({
            var jpeg: ByteArray? = null
            try {
                open().use { input ->
                    jpeg = CoverImage.read(input).jpeg
                }
            } catch (e: IOException) {
                // The previous draft remains intact on failure.
            } catch (e: RuntimeException) {
                // The previous draft remains intact on failure.
            }
            val bytes = jpeg
            main.post {
                result(session, toc, bytes)
            }
        }, "cover-import")
        worker.start()
        return worker
    }
}
