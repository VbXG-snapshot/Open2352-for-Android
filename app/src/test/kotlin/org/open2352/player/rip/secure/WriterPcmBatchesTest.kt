package org.open2352.player.rip.secure

import org.junit.Assert.*
import org.junit.Test

/** Preserve writer call boundaries even when native emits sector-sized fragments. */
class WriterPcmBatchesTest {
    @Test fun fragmentsAreReassembledIntoSixteenSectorsAndExactFinalTail() {
        val type = try { Class.forName("org.open2352.player.rip.secure.WriterPcmBatches") }
            catch (_: ClassNotFoundException) { null }
        assertNotNull("Native PCM writer rebatching is not implemented", type)
        val output = mutableListOf<ByteArray>()
        val sink: (ByteArray) -> Unit = { output.add(it) }
        val batches = type!!.constructors.single().newInstance(10, 28, sink)
        val append = type.getMethod("append", Int::class.javaPrimitiveType, ByteArray::class.java)
        append.invoke(batches, 10, ByteArray(2352) { 1 })
        assertTrue(output.isEmpty())
        append.invoke(batches, 11, ByteArray(16 * 2352) { 2 })
        assertEquals(1, output.size)
        assertEquals(16 * 2352, output[0].size)
        assertArrayEquals(ByteArray(2352) { 1 }, output[0].copyOfRange(0, 2352))
        append.invoke(batches, 27, ByteArray(2352) { 3 })
        type.getMethod("finish").invoke(batches)
        assertEquals(listOf(37632, 4704), output.map { it.size })
        assertArrayEquals(ByteArray(2352) { 2 } + ByteArray(2352) { 3 }, output[1])
    }

    @Test fun noncontiguousInputIsRejectedBeforeAnyWriterOutput() {
        val type = try { Class.forName("org.open2352.player.rip.secure.WriterPcmBatches") }
            catch (_: ClassNotFoundException) { null }
        assertNotNull("Native PCM writer rebatching is not implemented", type)
        val output = mutableListOf<ByteArray>()
        val sink: (ByteArray) -> Unit = { output.add(it) }
        val batches = type!!.constructors.single().newInstance(10, 28, sink)
        try {
            type.getMethod("append", Int::class.javaPrimitiveType, ByteArray::class.java)
                .invoke(batches, 11, ByteArray(2352))
            fail("Skipped sector accepted")
        } catch (error: java.lang.reflect.InvocationTargetException) {
            assertTrue(error.cause is IllegalArgumentException)
        }
        assertTrue(output.isEmpty())
    }
}
