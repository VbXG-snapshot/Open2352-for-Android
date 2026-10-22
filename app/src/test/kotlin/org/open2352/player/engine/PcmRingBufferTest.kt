package org.open2352.player.engine

import org.junit.Test
import org.junit.Assert.*
import java.lang.reflect.Modifier
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class PcmRingBufferTest {
    @org.junit.Test fun seekInvalidatesPreviouslyCapturedProducerAndConsumerEpochs() {
        val ring = PcmRingBuffer(8)
        val epochMethod = ring.javaClass.methods.firstOrNull { it.name == "epoch" }
        org.junit.Assert.assertNotNull("Ring publication epoch missing", epochMethod)
        val old = epochMethod!!.invoke(ring) as Long
        val write = ring.javaClass.getMethod("writeIfCurrent", ByteArray::class.java, Long::class.javaPrimitiveType)
        org.junit.Assert.assertTrue(write.invoke(ring, byteArrayOf(1,2,3,4), old) as Boolean)
        ring.abortAndClear()
        ring.reset()
        org.junit.Assert.assertFalse(write.invoke(ring, byteArrayOf(5,6), old) as Boolean)
        org.junit.Assert.assertEquals(0, ring.available())
        val current = epochMethod.invoke(ring) as Long
        org.junit.Assert.assertTrue(write.invoke(ring, byteArrayOf(7,8), current) as Boolean)
        val read = ring.javaClass.getMethod("readIfCurrent", ByteArray::class.java, Long::class.javaPrimitiveType)
        val output = ByteArray(8)
        org.junit.Assert.assertEquals(-1, read.invoke(ring, output, old))
        org.junit.Assert.assertEquals(2, read.invoke(ring, output, current))
        org.junit.Assert.assertArrayEquals(byteArrayOf(7,8,0,0,0,0,0,0), output)
    }

    private class Worker(action: () -> Unit) : AutoCloseable {
        val entered = CountDownLatch(1)
        val failure = AtomicReference<Throwable>()
        val thread = Thread({ entered.countDown(); try { action() } catch (t: Throwable) { failure.set(t) } }, "pcm-characterization")
        init { thread.isDaemon = true; thread.start(); assertTrue("worker did not enter", entered.await(5000, TimeUnit.MILLISECONDS)) }
        fun state(expected: Thread.State) {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(5000)
            while (thread.state != expected && thread.isAlive && System.nanoTime() < deadline) Thread.yield()
            assertEquals("worker state; failure=${failure.get()}", expected, thread.state)
        }
        fun finished() { thread.join(5000); assertFalse("worker did not finish", thread.isAlive); failure.get()?.let { throw AssertionError("worker failed", it) } }
        override fun close() { thread.interrupt(); thread.join(5000); assertFalse("worker leaked", thread.isAlive) }
    }
    private fun <T : Throwable> expect(type: Class<T>, action: () -> Unit): T {
        try { action() } catch (t: Throwable) { assertTrue("expected $type but got $t", type.isInstance(t)); return type.cast(t) }
        throw AssertionError("expected ${type.name}")
    }
    @Test fun rejectsNonPositiveCapacity() {
        assertEquals("capacity <= 0", expect(IllegalArgumentException::class.java) { PcmRingBuffer(0) }.message)
        expect(IllegalArgumentException::class.java) { PcmRingBuffer(-1) }
    }
    @Test fun copiesWrappedSlicesAndReadsOnlyAvailableBytes() {
        val ring = PcmRingBuffer(5); assertEquals(5, ring.capacity()); assertEquals(0, ring.available()); assertEquals(5, ring.freeSpace())
        ring.write(byteArrayOf(99, 1, 2, 3, 4, 98), 1, 4); val first = ByteArray(3); assertEquals(3, ring.read(first, 0, 3)); assertArrayEquals(byteArrayOf(1, 2, 3), first)
        ring.write(byteArrayOf(99, 5, 6, 7, 8, 98), 1, 4); assertEquals(5, ring.available()); assertEquals(0, ring.freeSpace())
        val dst = ByteArray(8) { 90 }; assertEquals(5, ring.read(dst, 1, 7)); assertArrayEquals(byteArrayOf(90, 4, 5, 6, 7, 8, 90, 90), dst)
        assertEquals(0, ring.available()); assertEquals(5, ring.freeSpace())
    }
    @Test fun fullWriteWaitsAndCompletesEntireOversizedInput() {
        val ring = PcmRingBuffer(3)
        Worker { ring.write(byteArrayOf(1, 2, 3, 4, 5, 6, 7), 0, 7) }.use { writer ->
            writer.state(Thread.State.WAITING); val dst = ByteArray(7); assertEquals(3, ring.read(dst, 0, 7)); writer.state(Thread.State.WAITING)
            assertEquals(3, ring.read(dst, 3, 4)); writer.finished(); assertEquals(1, ring.read(dst, 6, 1)); assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6, 7), dst)
        }
    }
    @Test fun emptyReadWaitsThenReturnsPartialData() {
        val ring = PcmRingBuffer(4); val dst = ByteArray(4)
        Worker { assertEquals(2, ring.read(dst, 0, 4)) }.use { reader -> reader.state(Thread.State.WAITING); ring.write(byteArrayOf(7, 8), 0, 2); reader.finished(); assertArrayEquals(byteArrayOf(7, 8, 0, 0), dst) }
    }
    @Test fun spuriousInstanceNotificationDoesNotReleaseEmptyReader() {
        val ring = PcmRingBuffer(1)
        Worker { assertEquals(-1, ring.read(ByteArray(1), 0, 1)) }.use { reader ->
            reader.state(Thread.State.WAITING); synchronized(ring) { (ring as java.lang.Object).notifyAll(); reader.state(Thread.State.BLOCKED) }
            reader.state(Thread.State.WAITING); ring.abortAndClear(); reader.finished()
        }
    }
    @Test fun spuriousInstanceNotificationDoesNotReleaseFullWriter() {
        val ring = PcmRingBuffer(1); ring.write(byteArrayOf(1), 0, 1)
        Worker { assertEquals("ring aborted", expect(InterruptedException::class.java) { ring.write(byteArrayOf(2), 0, 1) }.message) }.use { writer ->
            writer.state(Thread.State.WAITING); synchronized(ring) { (ring as java.lang.Object).notifyAll(); writer.state(Thread.State.BLOCKED) }
            writer.state(Thread.State.WAITING); ring.abortAndClear(); writer.finished()
        }
    }
    @Test fun abortWakesAllReaders() {
        val ring = PcmRingBuffer(2)
        Worker { assertEquals(-1, ring.read(null, -99, 3)) }.use { first -> Worker { assertEquals(-1, ring.read(ByteArray(1), 0, 1)) }.use { second ->
            first.state(Thread.State.WAITING); second.state(Thread.State.WAITING); ring.abortAndClear(); first.finished(); second.finished(); assertEquals(0, ring.available()); assertEquals(2, ring.freeSpace())
        } }
    }
    @Test fun abortWakesAllWritersAndClearsQueuedData() {
        val ring = PcmRingBuffer(2); ring.write(byteArrayOf(1, 2), 0, 2)
        Worker { expect(InterruptedException::class.java) { ring.write(null, -99, 1) } }.use { first -> Worker { expect(InterruptedException::class.java) { ring.write(byteArrayOf(3), 0, 1) } }.use { second ->
            first.state(Thread.State.WAITING); second.state(Thread.State.WAITING); ring.abortAndClear(); first.finished(); second.finished(); assertEquals(0, ring.available()); assertEquals(-1, ring.read(null, 0, 1))
        } }
    }
    @Test fun resetAfterAbortRestoresUseAndStartsAtClearedPositions() {
        val ring = PcmRingBuffer(3); ring.write(byteArrayOf(1, 2), 0, 2); ring.read(ByteArray(1), 0, 1); ring.abortAndClear(); ring.reset(); ring.write(byteArrayOf(7, 8, 9), 0, 3)
        val dst = ByteArray(3); assertEquals(3, ring.read(dst, 0, 3)); assertArrayEquals(byteArrayOf(7, 8, 9), dst)
    }
    @Test fun resetWithoutAbortRetainsData() {
        val ring = PcmRingBuffer(2); ring.write(byteArrayOf(5), 0, 1); ring.reset(); assertEquals(1, ring.available()); val dst = ByteArray(1); assertEquals(1, ring.read(dst, 0, 1)); assertArrayEquals(byteArrayOf(5), dst)
    }
    @Test fun resetNotificationDoesNotMakeEmptyReaderReturn() {
        val ring = PcmRingBuffer(1); Worker { assertEquals(1, ring.read(ByteArray(1), 0, 1)) }.use { reader -> reader.state(Thread.State.WAITING); ring.reset(); reader.state(Thread.State.WAITING); ring.write(byteArrayOf(1), 0, 1); reader.finished() }
    }
    @Test fun interruptBlockedReaderClearsInterruptFlagWithoutAbortingBuffer() {
        val ring = PcmRingBuffer(1)
        Worker { expect(InterruptedException::class.java) { ring.read(null, 0, 1) }; assertFalse(Thread.currentThread().isInterrupted) }.use { reader -> reader.state(Thread.State.WAITING); reader.thread.interrupt(); reader.finished() }
        ring.write(byteArrayOf(6), 0, 1); assertEquals(1, ring.available())
    }
    @Test fun interruptBlockedWriterRetainsAlreadyWrittenPrefix() {
        val ring = PcmRingBuffer(2)
        Worker { expect(InterruptedException::class.java) { ring.write(byteArrayOf(1, 2, 3), 0, 3) }; assertFalse(Thread.currentThread().isInterrupted) }.use { writer -> writer.state(Thread.State.WAITING); writer.thread.interrupt(); writer.finished() }
        val dst = ByteArray(2); assertEquals(2, ring.read(dst, 0, 2)); assertArrayEquals(byteArrayOf(1, 2), dst)
    }
    @Test fun preInterruptedNonBlockingOperationsDoNotCheckInterrupt() {
        val ring = PcmRingBuffer(1)
        Worker { Thread.currentThread().interrupt(); ring.write(byteArrayOf(4), 0, 1); assertEquals(1, ring.read(ByteArray(1), 0, 1)); assertTrue(Thread.currentThread().isInterrupted); Thread.interrupted() }.use { it.finished() }
    }
    @Test fun zeroAndNegativeWritesAreNoOpsEvenWhenAbortedAndNull() {
        val ring = PcmRingBuffer(1); ring.write(null, -99, 0); ring.write(null, -99, -1); ring.abortAndClear(); ring.write(null, -99, 0); ring.write(null, -99, -1); assertEquals(0, ring.available())
    }
    @Test fun zeroReadOnEmptyBufferStillWaitsForData() {
        val ring = PcmRingBuffer(1); Worker { assertEquals(0, ring.read(ByteArray(0), 0, 0)) }.use { reader -> reader.state(Thread.State.WAITING); ring.write(byteArrayOf(9), 0, 1); reader.finished(); assertEquals(1, ring.available()) }
    }
    @Test fun zeroReadOnAbortedEmptyBufferReturnsMinusOneBeforeDereference() {
        val ring = PcmRingBuffer(1); ring.abortAndClear(); assertEquals(-1, ring.read(null, -99, 0)); assertEquals(-1, ring.read(null, -99, -1))
    }
    @Test fun availableDataZeroReadStillDereferencesAndValidatesDestination() {
        val ring = PcmRingBuffer(1); ring.write(byteArrayOf(9), 0, 1)
        expect(NullPointerException::class.java) { ring.read(null, 0, 0) }; expect(IndexOutOfBoundsException::class.java) { ring.read(ByteArray(0), 1, 0) }; expect(IndexOutOfBoundsException::class.java) { ring.read(ByteArray(1), 0, -1) }; assertEquals(1, ring.available())
    }
    @Test fun nullWriteDereferencesOnlyAfterAbortAndFullChecks() {
        val ring = PcmRingBuffer(1); expect(NullPointerException::class.java) { ring.write(null, 0, 1) }; assertEquals(0, ring.available()); ring.write(byteArrayOf(9), 0, 1)
        Worker { expect(NullPointerException::class.java) { ring.write(null, 0, 1) } }.use { writer -> writer.state(Thread.State.WAITING); assertEquals(1, ring.read(ByteArray(1), 0, 1)); writer.finished() }
        ring.abortAndClear(); assertEquals("ring aborted", expect(InterruptedException::class.java) { ring.write(null, -99, 1) }.message)
    }
    @Test fun nullReadDereferencesOnlyAfterEmptyWait() {
        val ring = PcmRingBuffer(1); Worker { expect(NullPointerException::class.java) { ring.read(null, 0, 1) } }.use { reader -> reader.state(Thread.State.WAITING); ring.write(byteArrayOf(9), 0, 1); reader.finished(); assertEquals(1, ring.available()) }
    }
    @Test fun failedWrappedWriteLeavesCopiedPrefixButNotSizeMutation() {
        val ring = PcmRingBuffer(4); ring.write(byteArrayOf(1, 2, 3), 0, 3); ring.read(ByteArray(2), 0, 2); expect(IndexOutOfBoundsException::class.java) { ring.write(byteArrayOf(8), 0, 2) }
        assertEquals(1, ring.available()); val dst = ByteArray(1); assertEquals(1, ring.read(dst, 0, 1)); assertArrayEquals(byteArrayOf(3), dst)
        ring.write(byteArrayOf(9), 0, 1); assertEquals(1, ring.read(dst, 0, 1)); assertArrayEquals(byteArrayOf(9), dst)
    }
    @Test fun failedWrappedReadCopiesPrefixWithoutConsumingData() {
        val ring = PcmRingBuffer(4); ring.write(byteArrayOf(1, 2, 3), 0, 3); ring.read(ByteArray(2), 0, 2); ring.write(byteArrayOf(4, 5, 6), 0, 3)
        val shortDst = ByteArray(2); expect(IndexOutOfBoundsException::class.java) { ring.read(shortDst, 0, 3) }; assertArrayEquals(byteArrayOf(3, 4), shortDst); assertEquals(4, ring.available())
        val dst = ByteArray(4); assertEquals(4, ring.read(dst, 0, 4)); assertArrayEquals(byteArrayOf(3, 4, 5, 6), dst)
    }
    @Test fun publicOperationsUseReentrantInstanceMonitor() {
        val ring = PcmRingBuffer(2); val worker: Worker
        synchronized(ring) {
            worker = Worker { ring.capacity(); ring.available(); ring.freeSpace(); ring.write(byteArrayOf(1), 0, 1); ring.read(ByteArray(1), 0, 1); ring.reset(); ring.abortAndClear() }
            worker.state(Thread.State.BLOCKED); ring.write(byteArrayOf(8), 0, 1); assertEquals(1, ring.read(ByteArray(1), 0, 1)); ring.reset(); assertEquals(2, ring.capacity())
        }
        worker.use { it.finished() }
    }
    @Test fun readAndWriteAcquireInstanceMonitor() {
        val ring = PcmRingBuffer(2); val writer: Worker
        synchronized(ring) { writer = Worker { ring.write(byteArrayOf(1), 0, 1) }; writer.state(Thread.State.BLOCKED) }; writer.use { it.finished() }
        val reader: Worker; synchronized(ring) { reader = Worker { assertEquals(1, ring.read(ByteArray(1), 0, 1)) }; reader.state(Thread.State.BLOCKED) }; reader.use { it.finished() }
    }
    @Test fun runtimeContractRemainsPublicOpenAndDeclaresInterruptions() {
        assertTrue(Modifier.isPublic(PcmRingBuffer::class.java.modifiers)); assertFalse(Modifier.isFinal(PcmRingBuffer::class.java.modifiers)); assertNotNull(PcmRingBuffer::class.java.getConstructor(Int::class.javaPrimitiveType))
        for (name in arrayOf("capacity", "available", "freeSpace", "abortAndClear", "reset")) {
            val modifiers = PcmRingBuffer::class.java.getMethod(name).modifiers; assertTrue(Modifier.isPublic(modifiers)); assertFalse(Modifier.isFinal(modifiers)); assertTrue(Modifier.isSynchronized(modifiers))
        }
        for (name in arrayOf("read", "write")) {
            val method = PcmRingBuffer::class.java.getMethod(name, ByteArray::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            assertFalse(Modifier.isFinal(method.modifiers)); assertFalse(Modifier.isSynchronized(method.modifiers)); assertArrayEquals(arrayOf(InterruptedException::class.java), method.exceptionTypes)
        }
        val subclass = object : PcmRingBuffer(1) {
            override fun capacity(): Int = super.capacity()
            override fun write(data: ByteArray?, off: Int, len: Int) { super.write(data, off, len) }
        }
        subclass.write(byteArrayOf(7), 0, 1); assertEquals(1, subclass.capacity())
    }
}
