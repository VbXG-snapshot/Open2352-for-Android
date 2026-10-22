package org.open2352.player.meta

import org.junit.Test
import org.junit.Assert.*
import org.open2352.player.scsi.Toc
import java.lang.reflect.Modifier

class AlbumMetaTest {
    @Test fun noArgConstructorLeavesNullableFieldsWritable() {
        val meta = AlbumMeta()
        for (name in listOf("album", "artist", "year", "genre", "source", "comment", "composer", "disc", "coverArt")) {
            assertNull(name, AlbumMeta::class.java.getField(name).get(meta))
            assertFalse(name, Modifier.isFinal(AlbumMeta::class.java.getField(name).modifiers))
        }
        meta.album = "Album"
        meta.artist = "Artist"
        meta.year = "2026"
        meta.genre = "Jazz"
        meta.source = "MusicBrainz"
        meta.comment = "Comment"
        meta.composer = "Composer"
        meta.disc = "2/3"
        val art = byteArrayOf(1, 2)
        meta.coverArt = art
        assertEquals("Album", meta.album)
        assertEquals("Artist", meta.artist)
        assertEquals("2026", meta.year)
        assertEquals("Jazz", meta.genre)
        assertEquals("MusicBrainz", meta.source)
        assertEquals("Comment", meta.comment)
        assertEquals("Composer", meta.composer)
        assertEquals("2/3", meta.disc)
        assertSame(art, meta.coverArt)
        meta.album = null
        meta.coverArt = null
        assertNull(meta.album)
        assertNull(meta.coverArt)
    }

    @Test fun finalListsAreMutableEmptyAndOwnedByEachAlbum() {
        val first = AlbumMeta()
        val second = AlbumMeta()
        assertTrue(Modifier.isFinal(AlbumMeta::class.java.getField("trackTitles").modifiers))
        assertTrue(Modifier.isFinal(AlbumMeta::class.java.getField("trackArtists").modifiers))
        assertEquals(List::class.java, AlbumMeta::class.java.getField("trackTitles").type)
        assertEquals(List::class.java, AlbumMeta::class.java.getField("trackArtists").type)
        assertTrue(first.trackTitles.isEmpty())
        assertTrue(first.trackArtists.isEmpty())
        first.trackTitles.add("Title")
        first.trackTitles.add(null)
        first.trackArtists.add("Soloist")
        first.trackArtists.add(null)
        assertEquals(listOf("Title", null), first.trackTitles)
        assertEquals(listOf("Soloist", null), first.trackArtists)
        first.trackTitles[0] = "Edited"
        first.trackArtists.clear()
        assertEquals("Edited", first.trackTitles[0])
        assertTrue(first.trackArtists.isEmpty())
        assertTrue(second.trackTitles.isEmpty())
        assertTrue(second.trackArtists.isEmpty())
    }

    @Test fun emptyNullSetsOnlyAlbumDefaults() {
        val meta = AlbumMeta.empty(null)
        assertEquals("Unknown Album", meta.album)
        assertEquals("Unknown Artist", meta.artist)
        assertEquals("", meta.year)
        assertEquals("", meta.genre)
        assertTrue(meta.trackTitles.isEmpty())
        assertTrue(meta.trackArtists.isEmpty())
        assertNull(meta.coverArt)
        assertNull(meta.source)
        assertNull(meta.comment)
        assertNull(meta.composer)
        assertNull(meta.disc)
        assertNotSame(meta, AlbumMeta.empty(null))
    }

    @Test fun emptyUsesActualNonconsecutiveAudioTrackNumbers() {
        // Audio tracks 2 and 7, with data track 4 between them and an explicit lead-out.
        val toc = Toc.parse(byteArrayOf(
            0, 34, 2, 7,
            0, 0, 2, 0, 0, 0, 0, 150.toByte(),
            0, 4, 4, 0, 0, 0, 1, 44,
            0, 0, 7, 0, 0, 0, 2, 88,
            0, 0, 0xaa.toByte(), 0, 0, 0, 3, 132.toByte()
        ))
        val meta = AlbumMeta.empty(toc)
        assertEquals(listOf("Track 2", "Track 7"), meta.trackTitles)
        assertTrue(meta.trackArtists.isEmpty())
        meta.trackTitles[0] = "Edited"
        assertEquals(listOf("Track 2", "Track 7"), AlbumMeta.empty(toc).trackTitles)
    }
}
