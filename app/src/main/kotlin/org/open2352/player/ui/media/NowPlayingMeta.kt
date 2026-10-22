package org.open2352.player.ui.media

import org.open2352.player.meta.AlbumMeta

/** Immutable copy handed to the service; later Activity edits cannot race the session. */
class NowPlayingMeta(
    val album: String?,
    val albumArtist: String?,
    val trackTitles: List<String?>,
    val trackArtists: List<String?>,
    val cover: ByteArray?
) {
    fun title(index: Int): String? = trackTitles.getOrNull(index)?.takeIf { it.isNotBlank() }
    fun artist(index: Int): String? = trackArtists.getOrNull(index)?.takeIf { it.isNotBlank() }
        ?: albumArtist?.takeIf { it.isNotBlank() }

    companion object {
        fun from(meta: AlbumMeta): NowPlayingMeta = NowPlayingMeta(
            meta.album, meta.artist, ArrayList(meta.trackTitles), ArrayList(meta.trackArtists), meta.coverArt?.clone())
    }
}
