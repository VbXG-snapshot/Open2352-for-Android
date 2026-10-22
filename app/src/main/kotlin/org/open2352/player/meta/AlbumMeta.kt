package org.open2352.player.meta

import org.open2352.player.scsi.Toc

/** 一张碟的元数据与封面。字段均可直接读写；未设置的字段为 null。 */
open class AlbumMeta {
    @JvmField var album: String? = null
    @JvmField var artist: String? = null
    @JvmField var year: String? = null
    @JvmField var genre: String? = null
    /** 与 Toc.tracks 一一对齐（0 起），列表元素允许为 null。 */
    @JvmField val trackTitles: MutableList<String?> = ArrayList()
    /** JPEG/PNG 字节，可能为 null。 */
    @JvmField var coverArt: ByteArray? = null
    /** 元数据来源："gnudb" / "MusicBrainz"；占位或未知时为 null。 */
    @JvmField var source: String? = null
    /** v4：专辑级 ID3 扩展（编辑卡片可改），抓轨时写入 WAV LIST INFO。 */
    @JvmField var comment: String? = null
    @JvmField var composer: String? = null
    @JvmField var disc: String? = null
    /** 单曲艺术家（与 Toc.tracks 对齐）；空串/缺省回退到专辑艺术家。 */
    @JvmField val trackArtists: MutableList<String?> = ArrayList()

    companion object {
        /** 占位元数据：album="Unknown Album"，曲名填 "Track N"（N 为轨号）。 */
        @JvmStatic
        fun empty(toc: Toc?): AlbumMeta {
            val m = AlbumMeta()
            m.album = "Unknown Album"
            m.artist = "Unknown Artist"
            m.year = ""
            m.genre = ""
            val n = if (toc != null) toc.trackCount() else 0
            for (i in 0 until n) {
                m.trackTitles.add("Track " + toc!!.getTrack(i).number)
            }
            return m
        }
    }
}
