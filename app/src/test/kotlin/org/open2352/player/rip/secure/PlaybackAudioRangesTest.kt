package org.open2352.player.rip.secure

import org.junit.Assert.*
import org.junit.Test
import org.open2352.player.scsi.Toc

class PlaybackAudioRangesTest {
    @Test fun frozenAudioRegionsRejectGapsAndDataDespiteLaterTocMutation() {
        val toc = Toc.parse(byteArrayOf(0,18,1,1,0,0,1,0,0,0,0,10,0,0,-86,0,0,0,0,90))
        toc.tracks.clear()
        toc.tracks.addAll(listOf(Toc.Track(1,10,26,true), Toc.Track(2,26,42,true),
            Toc.Track(3,42,58,false), Toc.Track(4,58,74,true), Toc.Track(5,80,90,true)))
        val type = try { Class.forName("org.open2352.player.rip.secure.PlaybackAudioRanges") } catch (_: ClassNotFoundException) { null }
        assertNotNull("Immutable audio boundary snapshot missing", type)
        val snapshot = type!!.getConstructor(Toc::class.java).newInstance(toc)
        toc.tracks.clear()
        toc.leadOutLba = 200
        val range = type.getMethod("containing", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
        assertArrayEquals(intArrayOf(10,42), range.invoke(snapshot,26,16) as IntArray)
        assertArrayEquals(intArrayOf(58,74), range.invoke(snapshot,58,16) as IntArray)
        for ((lba,count) in listOf(42 to 1, 70 to 16, 74 to 1, 80 to 11)) {
            try { range.invoke(snapshot,lba,count); fail("Unconfirmed audio was accepted") }
            catch (e: java.lang.reflect.InvocationTargetException) { assertTrue(e.cause is IllegalArgumentException) }
        }
    }
}
