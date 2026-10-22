package org.open2352.player.ui.album

import org.open2352.player.meta.AlbumMeta
import org.open2352.player.scsi.Toc

/** Disc identity and committed album data. No Android lifecycle, views, or provider ownership. */
class DiscAlbumSession {
    class RetainedAlbum(val toc: Toc?, val meta: AlbumMeta?, val customCover: ByteArray?)
    fun interface Lookup {
        fun lookup(toc: Toc?, result: (AlbumMeta?) -> Unit)
        fun lookupReport(toc: Toc?, bypassCache: Boolean, result: (org.open2352.player.meta.MetadataResult) -> Unit) {
            lookup(toc) { result(org.open2352.player.meta.MetadataResult(it, org.open2352.player.meta.MetadataReport("", bypassCache))) }
        }
    }

    var toc: Toc? = null
        private set
    var meta: AlbumMeta? = null
        private set
    var customCover: ByteArray? = null
        private set
    var discPresent = false
        private set
    var metadataRequested = false
        private set
    var retainedAlbum: RetainedAlbum? = null
        private set
    var metadataLoading = false
        private set
    var pendingReport: org.open2352.player.meta.MetadataReport? = null
    var pendingLog: String? = null
    var exportOutcome: String? = null
    var lookupObserver: (() -> Unit)? = null
    private var generation = 0L
    private val edited = mutableSetOf<String>()
    private fun invalidateLookup() {
        generation++; metadataLoading = false; pendingReport = null; edited.clear()
        lookupObserver?.invoke()
    }
    private var destroyed = false
    private var metadataObserver: (() -> Unit)? = null
    fun detachObserver() { metadataObserver = null }
    fun observeMetadata(observer: () -> Unit) { metadataObserver = observer }
    var comment = ""
        private set
    var composer = ""
        private set
    var disc = ""
        private set

    fun retain(): RetainedAlbum? =
        if (toc != null && meta != null) RetainedAlbum(toc, meta, customCover) else null

    fun initialize(retained: Any?) {
        retainedAlbum = retained as? RetainedAlbum
    }

    /** Consume once, and only restore the exact service-owned TOC reference. */
    fun restoreFromService(serviceToc: Toc?): Boolean {
        val retained = retainedAlbum ?: return false
        retainedAlbum = null
        if (serviceToc == null || serviceToc !== retained.toc) return false
        toc = serviceToc
        meta = retained.meta
        customCover = retained.customCover
        discPresent = true
        metadataRequested = true
        syncExtras()
        return true
    }

    fun onTrackList(newToc: Toc?) {
        invalidateLookup()
        customCover = null
        toc = newToc
        discPresent = true
        meta = null
        metadataRequested = false
        comment = ""
        composer = ""
        disc = ""
    }

    /** The original service-refresh path changes only identity/presence, not lookup or metadata. */
    fun adoptServiceToc(serviceToc: Toc?) {
        toc = serviceToc
        discPresent = true
    }

    fun clearDisc() {
        invalidateLookup()
        toc = null
        meta = null
        discPresent = false
    }

    fun clearCustomCover() {
        customCover = null
    }

    fun onDestroyed() {
        destroyed = true
    }

    /**
     * The provider delivers on the main thread. Accept only the original TOC reference while
     * this owner is live; retain the original null-result behavior when a custom cover exists.
     */
    fun requestMetadata(requestToc: Toc?, lookup: Lookup?, accepted: () -> Unit) {
        if (requestToc == null || metadataRequested || lookup == null) return
        startLookup(requestToc, lookup, false, accepted)
    }

    fun refreshMetadata(lookup: Lookup, accepted: () -> Unit) {
        val current = toc ?: return
        if (!discPresent || metadataLoading || destroyed) return
        startLookup(current, lookup, true, accepted)
    }

    private fun startLookup(requestToc: Toc, lookup: Lookup, bypass: Boolean, accepted: () -> Unit) {
        if (metadataLoading || destroyed) return
        metadataRequested = true
        metadataLoading = true
        pendingReport = null
        metadataObserver = accepted
        val request = ++generation
        lookupObserver?.invoke()
        lookup.lookupReport(requestToc, bypass) { result ->
            if (destroyed || !metadataLoading || request != generation || requestToc !== toc || !discPresent) return@lookupReport
            metadataLoading = false
            result.meta?.let { incoming ->
                val current = meta
                if (current != null) {
                    fun keep(key: String, old: String?, fresh: String?): String? =
                        if (key in edited || fresh.isNullOrBlank()) old else fresh
                    incoming.album = keep("title", current.album, incoming.album)
                    incoming.artist = keep("artist", current.artist, incoming.artist)
                    incoming.year = keep("year", current.year, incoming.year)
                    incoming.genre = keep("genre", current.genre, incoming.genre)
                    incoming.comment = keep("comment", current.comment, incoming.comment)
                    incoming.composer = keep("composer", current.composer, incoming.composer)
                    incoming.disc = keep("disc", current.disc, incoming.disc)
                    for (i in current.trackTitles.indices) {
                        while (incoming.trackTitles.size <= i) incoming.trackTitles.add(null)
                        incoming.trackTitles[i] = keep("title:$i", current.trackTitles[i], incoming.trackTitles[i])
                    }
                    for (i in current.trackArtists.indices) {
                        while (incoming.trackArtists.size <= i) incoming.trackArtists.add(null)
                        incoming.trackArtists[i] = keep("artist:$i", current.trackArtists[i], incoming.trackArtists[i])
                    }
                    if (incoming.coverArt?.isNotEmpty() != true) incoming.coverArt = current.coverArt
                }
                if (customCover != null) incoming.coverArt = customCover
                meta = incoming
            }
            pendingReport = result.report.takeIf { it.failures.isNotEmpty() }
            syncExtras()
            if (result.meta != null) metadataObserver?.invoke()
            lookupObserver?.invoke()
        }
    }

    private fun syncExtras() {
        val current = meta ?: return
        comment = current.comment ?: ""
        composer = current.composer ?: ""
        disc = current.disc ?: ""
    }

    fun trackArtist(index: Int): String? {
        val current = meta ?: return null
        if (index < current.trackArtists.size) {
            val artist = current.trackArtists[index]
            if (artist != null && artist.isNotEmpty()) return artist
        }
        return current.artist
    }

    fun albumName(): String {
        if (!discPresent) return ""
        return meta?.album?.trim { character -> character <= ' ' } ?: ""
    }

    fun markManualFields(fields: Set<String>, trackIndex: Int? = null) {
        edited.addAll(fields.map { if (trackIndex == null) it else "$it:$trackIndex" })
    }

    fun updateTrack(index: Int, rowCount: Int, title: String?, artist: String?) {
        if (meta == null && toc != null) meta = AlbumMeta.empty(toc)
        val current = meta ?: return
        if (title != current.trackTitles.getOrNull(index)) edited.add("title:$index")
        if (artist.orEmpty() != current.trackArtists.getOrNull(index).orEmpty()) edited.add("artist:$index")
        if (!title.isNullOrEmpty() && index < current.trackTitles.size) current.trackTitles[index] = title
        while (current.trackArtists.size < rowCount) current.trackArtists.add("")
        current.trackArtists[index] = artist ?: ""
    }

    fun updateAlbum(
        title: String?,
        year: String?,
        genre: String?,
        artist: String?,
        comment: String?,
        composer: String?,
        disc: String?,
        cover: ByteArray?
    ) {
        if (meta == null && toc != null) meta = AlbumMeta.empty(toc)
        val current = meta ?: return
        listOf(Triple("title", current.album, title), Triple("year", current.year, year),
            Triple("genre", current.genre, genre), Triple("artist", current.artist, artist),
            Triple("comment", current.comment, comment), Triple("composer", current.composer, composer),
            Triple("disc", current.disc, disc)).forEach { (key, old, new) ->
            if (old.orEmpty() != new.orEmpty()) edited.add(key)
        }
        if (cover != null) {
            customCover = cover
            current.coverArt = cover
        }
        current.album = title ?: ""
        current.year = year
        current.genre = genre
        current.artist = artist
        current.comment = comment
        current.composer = composer
        current.disc = disc
        syncExtras()
    }

    /** Deliberately return/mutate the committed reference, not a merge or historical snapshot. */
    fun ripMeta(ripToc: Toc?): AlbumMeta {
        val current = meta ?: AlbumMeta.empty(ripToc)
        current.comment = comment
        current.composer = composer
        current.disc = disc
        return current
    }
}
