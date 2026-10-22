package org.open2352.player.ui

import org.open2352.player.scsi.Toc
import org.open2352.player.ui.editor.AlbumEditor
import org.open2352.player.ui.overlay.CardHost
import org.open2352.player.ui.ripping.RipOptions

/** Configuration-only values. Never parcel cover bytes, permissions, or job continuations. */
internal data class AdaptiveUiState(
    val toc: Toc?,
    val editor: AlbumEditor.Draft?,
    val coverRequest: AlbumEditor.CoverRequest?,
    val rip: RipOptions?,
    val presentation: CardHost.PresentationState,
    val firstRow: Int,
    val rowTop: Int,
    var coverResult: Pair<Int, android.content.Intent?>? = null
)
