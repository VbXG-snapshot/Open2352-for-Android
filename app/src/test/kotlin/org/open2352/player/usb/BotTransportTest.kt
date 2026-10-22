package org.open2352.player.usb

import android.content.Context
import android.hardware.usb.*
import android.os.Parcelable
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.*
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter.from
import org.open2352.player.scsi.ScsiException
import java.lang.reflect.Modifier
import java.util.ArrayDeque
import java.util.Queue

@RunWith(RobolectricTestRunner::class) @Config(sdk = [28], shadows = [BotTransportTest.Connection::class])
class BotTransportTest {
    fun <T : Throwable> fails(type: Class<T>, op: () -> Unit): T { try { op() } catch (t: Throwable) { if (!type.isInstance(t)) throw t; return type.cast(t) }; throw AssertionError("Expected $type") }
    class Step(val endpoint: Int, val offset: Int, val length: Int, val timeout: Int, val result: Int, val bytes: ByteArray?, val cbw: Boolean)
    @Implements(UsbDeviceConnection::class)
    class Connection {
        @Implementation protected fun claimInterface(i: UsbInterface, force: Boolean): Boolean { assertTrue(force); events.add("claim:${i.id}"); return claim }
        @Implementation protected fun bulkTransfer(ep: UsbEndpoint, b: ByteArray, off: Int, len: Int, timeout: Int): Int {
            assertFalse("Unexpected bulk", bulk.isEmpty()); val s = bulk.remove(); assertEquals("endpoint", s.endpoint, ep.address); assertEquals("offset", s.offset, off); assertEquals("length", s.length, len); assertEquals("timeout", s.timeout, timeout); events.add("bulk:${ep.address}:$len")
            if (s.cbw) cbws.add(b.copyOfRange(off, off + len)) else if (s.bytes != null) { if (ep.direction == 128) System.arraycopy(s.bytes, 0, b, off, minOf(s.bytes.size, maxOf(0, s.result))) else assertArrayEquals(s.bytes, b.copyOfRange(off, off + len)) }; afterBulk(); return s.result
        }
        @Implementation protected fun controlTransfer(type: Int, request: Int, value: Int, index: Int, b: ByteArray?, length: Int, timeout: Int): Int {
            assertFalse("Unexpected control", controls.isEmpty()); val s = controls.remove(); assertArrayEquals(intArrayOf(s[0], s[1], 0, s[2], s[3], if (expectedControlTimeout != 1000) expectedControlTimeout else s[6]), intArrayOf(type, request, value, index, length, timeout))
            events.add("control:$request:$index"); if (b != null && s[4] == 2) b[0] = s[5].toByte(); afterControl(); return s[4]
        }
        @Implementation protected fun setInterface(i: UsbInterface): Boolean { events.add("alternate:${i.id}:${i.alternateSetting}"); alternateFailure?.let { throw it }; return alternate }
        @Implementation protected fun releaseInterface(i: UsbInterface): Boolean { events.add("release"); releaseFailure?.let { throw it }; if (releaseThrow) throw AssertionError("release"); return false }
        @Implementation protected fun close() { events.add("close"); closeFailure?.let { throw it }; if (closeThrow) throw AssertionError("close") }
        companion object {
            @JvmField var bulk: Queue<Step> = ArrayDeque(); @JvmField var controls: Queue<IntArray> = ArrayDeque(); @JvmField var cbws = arrayListOf<ByteArray>(); @JvmField var events = arrayListOf<String>()
            @JvmField var afterControl: () -> Unit = {}
            @JvmField var afterBulk: () -> Unit = {}
            @JvmField var expectedControlTimeout = 1000
            @JvmField var releaseFailure: Throwable? = null
            @JvmField var closeFailure: Throwable? = null
            @JvmField var alternateFailure: RuntimeException? = null; @JvmField var alternate = true; @JvmField var claim = true; @JvmField var releaseThrow = false; @JvmField var closeThrow = false
        }
    }
    lateinit var mgr: UsbManager; lateinit var dev: UsbDevice; lateinit var bot: BotTransport
    @Before fun init() {
        Connection.releaseFailure = null
        Connection.closeFailure = null
        Connection.alternateFailure = null
        Connection.alternate = true
        Connection.afterControl = {}
        Connection.afterBulk = {}
        Connection.expectedControlTimeout = 1000
        Connection.bulk = ArrayDeque(); Connection.controls = ArrayDeque(); Connection.cbws = arrayListOf(); Connection.events = arrayListOf(); Connection.claim = true; Connection.releaseThrow = false; Connection.closeThrow = false
        mgr = RuntimeEnvironment.getApplication().getSystemService(Context.USB_SERVICE) as UsbManager
        val input = endpoint(512); val output = ReflectionHelpers.callConstructor(UsbEndpoint::class.java, from(Int::class.javaPrimitiveType, 2), from(Int::class.javaPrimitiveType, 2), from(Int::class.javaPrimitiveType, 512), from(Int::class.javaPrimitiveType, 0))
        val intf = ReflectionHelpers.callConstructor(UsbInterface::class.java, from(Int::class.javaPrimitiveType, 7), from(Int::class.javaPrimitiveType, 0), from(String::class.java, "BOT"), from(Int::class.javaPrimitiveType, 8), from(Int::class.javaPrimitiveType, 6), from(Int::class.javaPrimitiveType, 80))
        ReflectionHelpers.callInstanceMethod<Void>(intf, "setEndpoints", from(Array<Parcelable>::class.java, arrayOf<Parcelable>(input, output)))
        val config = ReflectionHelpers.callConstructor(UsbConfiguration::class.java, from(Int::class.javaPrimitiveType, 1), from(String::class.java, "config"), from(Int::class.javaPrimitiveType, 0), from(Int::class.javaPrimitiveType, 0))
        ReflectionHelpers.callInstanceMethod<Void>(config, "setInterfaces", from(Array<Parcelable>::class.java, arrayOf<Parcelable>(intf)))
        for (c in UsbDevice::class.java.declaredConstructors) {
            if (c.parameterCount == 0) continue
            val args = arrayOfNulls<Any>(c.parameterCount); val types = c.parameterTypes
            for (i in args.indices) { if (types[i] == String::class.java) args[i] = "BOT" else if (types[i] == Int::class.javaPrimitiveType) args[i] = 0 else if (types[i] == Array<UsbConfiguration>::class.java) args[i] = arrayOf(config) else if (types[i] == Array<UsbInterface>::class.java) args[i] = arrayOf(intf) }
            c.isAccessible = true; dev = c.newInstance(*args) as UsbDevice; break
        }
        ReflectionHelpers.callInstanceMethod<Void>(dev, "setConfigurations", from(Array<Parcelable>::class.java, arrayOf<Parcelable>(config)))
        Shadows.shadowOf(mgr).addOrUpdateUsbDevice(dev, true); bot = BotTransport(mgr, dev); Connection.events.clear()
    }
    fun endpoint(packet: Int): UsbEndpoint = ReflectionHelpers.callConstructor(UsbEndpoint::class.java, from(Int::class.javaPrimitiveType, 129), from(Int::class.javaPrimitiveType, 2), from(Int::class.javaPrimitiveType, packet), from(Int::class.javaPrimitiveType, 0))
    fun bulk(ep: Int, off: Int, len: Int, timeout: Int, result: Int, bytes: ByteArray?) { Connection.bulk.add(Step(ep, off, len, timeout, result, bytes, false)) }
    fun cbw(timeout: Int) { Connection.bulk.add(Step(2, 0, 31, timeout, 31, null, true)) }
    fun control(type: Int, request: Int, index: Int, length: Int, result: Int, status: Int) { Connection.controls.add(intArrayOf(type, request, index, length, result, status, Connection.bulk.lastOrNull()?.timeout?.coerceAtMost(1000) ?: 1000)) }
    fun clear(ep: Int, result: Int) { control(2, 1, ep, 0, result, 0) }
    fun halt(result: Int, status: Int) { control(130, 0, 129, 2, result, status) }
    fun csw(tag: Int, residue: Int, status: Int): ByteArray { val b = byteArrayOf(85, 83, 66, 83, 0, 0, 0, 0, 0, 0, 0, 0, status.toByte()); for (i in 0 until 4) { b[4 + i] = (tag ushr (8 * i)).toByte(); b[8 + i] = (residue ushr (8 * i)).toByte() }; return b }
    fun status(tag: Int, residue: Int, code: Int, timeout: Int) { bulk(129, 0, 13, timeout, 13, csw(tag, residue, code)) }
    fun execute(opcode: Int, length: Int, timeout: Int): ByteArray? = bot.execute(byteArrayOf(opcode.toByte()), null, length, timeout)
    @Test fun completedReadPastAudioDeadlineConsumesMatchingCswBeforeNextCbw() {
        val pcm = ByteArray(24 * 2352) { (it % 251).toByte() }
        var calls = 0
        Connection.afterBulk = {
            if (++calls == 2) org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(1001))
        }
        cbw(5000)
        bulk(129, 0, 16384, 5000, 16384, pcm.copyOfRange(0, 16384))
        bulk(129, 16384, 16384, 3999, 16384, pcm.copyOfRange(16384, 32768))
        bulk(129, 32768, 16384, 3999, 16384, pcm.copyOfRange(32768, 49152))
        bulk(129, 49152, 7296, 3999, 7296, pcm.copyOfRange(49152, 56448))
        status(1, 0, 0, 1000)
        assertArrayEquals(pcm, execute(0xbe, pcm.size, 5000))
        cbw(5000); status(2, 0, 0, 5000)
        execute(0, 0, 5000)
        assertEquals(listOf("bulk:2:31", "bulk:129:16384", "bulk:129:16384",
            "bulk:129:16384", "bulk:129:7296", "bulk:129:13", "bulk:2:31", "bulk:129:13"), Connection.events)
        drained()
    }

    @Test fun audioSizedTransportDeadlineAbandonsSuccessfulChunkAndBlocksNextCbw() {
        cbw(1000); bulk(129, 0, 16384, 1000, 16384, ByteArray(16384))
        var calls = 0
        Connection.afterBulk = {
            if (++calls == 2) org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(1001))
        }
        assertEquals(org.open2352.player.scsi.ScsiFault.DEADLINE,
            fails(ScsiException::class.java) { execute(0xbe, 56448, 1000) }.fault)
        assertEquals(org.open2352.player.scsi.TransportFailureStage.RECOVERY_REQUIRED,
            fails(ScsiException::class.java) { execute(0, 0, 5000) }.transportStage)
        assertEquals(1, Connection.cbws.size)
        drained()
    }

    fun drained() { assertTrue("Unused bulk", Connection.bulk.isEmpty()); assertTrue("Unused control", Connection.controls.isEmpty()) }
    private fun interfaceFor(subclass: Int, protocol: Int, id: Int = 7, alternate: Int = 0, withOutput: Boolean = true): UsbInterface {
        val i = ReflectionHelpers.callConstructor(UsbInterface::class.java, from(Int::class.javaPrimitiveType, id), from(Int::class.javaPrimitiveType, alternate), from(String::class.java, "test"), from(Int::class.javaPrimitiveType, 8), from(Int::class.javaPrimitiveType, subclass), from(Int::class.javaPrimitiveType, protocol))
        val out = ReflectionHelpers.callConstructor(UsbEndpoint::class.java, from(Int::class.javaPrimitiveType, 2), from(Int::class.javaPrimitiveType, 2), from(Int::class.javaPrimitiveType, 512), from(Int::class.javaPrimitiveType, 0))
        ReflectionHelpers.callInstanceMethod<Void>(i, "setEndpoints", from(Array<Parcelable>::class.java, if (withOutput) arrayOf<Parcelable>(endpoint(512), out) else arrayOf<Parcelable>(endpoint(512))))
        return i
    }

    private fun installInterfaces(vararg interfaces: UsbInterface) {
        ReflectionHelpers.callInstanceMethod<Void>(dev.getConfiguration(0), "setInterfaces", from(Array<Parcelable>::class.java, interfaces.map { it as Parcelable }.toTypedArray()))
        // Android caches the flattened interface array after the first getInterface call.
        ReflectionHelpers.setField(dev, "mInterfaces", null)
    }

    @Test fun playbackOneSecondBudgetShrinksAcrossEveryUsbDataSliceAndStatus() {
        cbw(1000)
        bulk(129,0,16384,900,16384,ByteArray(16384))
        bulk(129,16384,16384,800,16384,ByteArray(16384))
        bulk(129,32768,4864,700,4864,ByteArray(4864))
        status(1,0,0,600)
        Connection.afterBulk = { org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(100)) }
        assertEquals(37632, execute(0xbe,37632,1000)!!.size)
        drained()
    }

    @Test fun stage2RejectsUnsupportedInterfaceBeforeClaimOrCbw() {
        for ((subclass, protocol) in listOf(6 to 0x62, 2 to 0, 6 to 1, 5 to 0x50, 0 to 0x50, 99 to 0x50)) {
            installInterfaces(interfaceFor(subclass, protocol))
            Connection.events.clear()
            fails(ScsiException::class.java) { BotTransport(mgr, dev) }
            assertTrue(Connection.events.isEmpty())
            assertFalse(UsbCdDevice.find(mgr).contains(dev))
        }
    }

    @Test fun stage2SelectsSupportedBotAfterUasAndRequiresBothEndpoints() {
        installInterfaces(interfaceFor(6, 0x62, 4), interfaceFor(2, 0x50, 9))
        val selected = BotTransport(mgr, dev)
        assertEquals(listOf("claim:9"), Connection.events)
        assertTrue(UsbCdDevice.find(mgr).contains(dev))
        selected.close()
        installInterfaces(interfaceFor(6, 0x50, withOutput = false))
        Connection.events.clear()
        fails(ScsiException::class.java) { BotTransport(mgr, dev) }
        assertTrue(Connection.events.isEmpty())
        assertFalse(UsbCdDevice.find(mgr).contains(dev))
    }

    @Test fun stage2ActivatesNondefaultAlternateBeforeCommand() {
        installInterfaces(interfaceFor(6, 0x50, alternate = 1))
        val selected = BotTransport(mgr, dev)
        assertEquals(listOf("claim:7", "alternate:7:1"), Connection.events)
        selected.close()
    }

    @Test fun stage2AlternateFailureReleasesAndClosesOwnedConnection() {
        installInterfaces(interfaceFor(2, 0x50, alternate = 1))
        Connection.alternate = false
        fails(ScsiException::class.java) { BotTransport(mgr, dev) }
        assertEquals(listOf("claim:7", "alternate:7:1", "release", "close"), Connection.events)
    }

    @Test fun stage2AlternateFailureWithUnsafeCleanupRetainsBothFailures() {
        installInterfaces(interfaceFor(2, 0x50, alternate = 1))
        Connection.alternate = false
        Connection.releaseThrow = true
        Connection.closeThrow = true
        val failure = fails(BotTransport.UnsafeConstructionCleanup::class.java) { BotTransport(mgr, dev) }
        assertNotNull(failure.primary)
        assertEquals("release", failure.cleanupFailure.cause!!.message)
        assertEquals("close", failure.cleanupFailure.suppressed.single().message)
        assertEquals(listOf("claim:7", "alternate:7:1", "release", "close"), Connection.events)
    }

    @Test fun reviewRound1SharedAlternateCleanupFailurePreservesUnsafeMarker() {
        installInterfaces(interfaceFor(2, 0x50, alternate = 1))
        val activation = IllegalStateException("activation")
        val shared = AssertionError("shared cleanup")
        Connection.alternateFailure = activation
        Connection.releaseFailure = shared; Connection.closeFailure = shared
        val failure = fails(BotTransport.UnsafeConstructionCleanup::class.java) { BotTransport(mgr, dev) }
        assertSame(activation, failure.primary.cause)
        assertSame(shared, failure.cleanupFailure.cause)
        assertTrue(shared.suppressed.isEmpty())
        assertEquals(listOf("claim:7", "alternate:7:1", "release", "close"), Connection.events)
    }

    @Test fun reviewRound1CleanupCollectorNeverMutatesOriginalThrowableGraph() {
        installInterfaces(interfaceFor(2, 0x50, alternate = 1))
        Connection.alternate = false
        val release = IllegalStateException("release")
        val close = IllegalStateException("close")
        close.addSuppressed(release)
        Connection.releaseFailure = release; Connection.closeFailure = close
        val failure = fails(BotTransport.UnsafeConstructionCleanup::class.java) { BotTransport(mgr, dev) }
        assertSame(release, failure.cleanupFailure.cause)
        assertSame(close, failure.cleanupFailure.suppressed.single())
        assertTrue("Collector must not create release -> close -> release cycle", release.suppressed.isEmpty())
        assertSame(release, close.suppressed.single())
        assertEquals(listOf("claim:7", "alternate:7:1", "release", "close"), Connection.events)
    }

    private fun retryThenSemanticFailure(tagOffset: Int, residue: Int, code: Int) {
        val nextTag = Connection.cbws.size + 1
        cbw(100); bulk(129, 0, 13, 100, -7, null); halt(2, 0); clear(129, 0)
        status(nextTag + tagOffset, residue, code, 100)
        val terminal = fails(ScsiException::class.java) { execute(0, 0, 100) }
        assertEquals(org.open2352.player.scsi.ScsiFault.PROTOCOL, terminal.fault)
        assertNull(terminal.sense)
        val first = terminal.suppressed.filterIsInstance<ScsiException>().single()
        assertEquals(org.open2352.player.scsi.ScsiFault.TRANSPORT, first.fault)
        assertTrue(first.message!!.contains("result=-7"))
        assertTrue(first.suppressed.single().message!!.contains("UNKNOWN_NO_HALT"))
        val before = Connection.events.toList()
        val fenced = fails(ScsiException::class.java) { execute(0, 0, 100) }
        assertSame(terminal, fenced.cause)
        assertSame(first, fenced.cause!!.suppressed.single())
        assertEquals(before, Connection.events)
        assertEquals(1, Connection.cbws.size)
        assertEquals(2, Connection.events.count { it == "bulk:129:13" })
        assertEquals(1, Connection.events.count { it == "control:1:129" })
        drained()
    }

    @Test fun reviewRound1CswRetryTagFailureRetainsFirstFault() { retryThenSemanticFailure(1, 0, 0) }
    @Test fun reviewRound1CswRetryReservedStatusRetainsFirstFault() { retryThenSemanticFailure(0, 0, 255) }
    @Test fun reviewRound1CswRetryPassedResidueRetainsFirstFault() { retryThenSemanticFailure(0, -1, 0) }
    @Test fun reviewRound1CswRetryFailedResidueRetainsFirstFault() { retryThenSemanticFailure(0, 1, 1) }
    @Test fun reviewRound1CswRetryPhaseErrorRetainsFirstFault() { retryThenSemanticFailure(0, -1, 2) }

    @Test fun stage2RejectsNegativeLengthWithoutCbwIncludingOutput() {
        for (output in arrayOf<ByteArray?>(null, byteArrayOf(1))) {
            fails(ScsiException::class.java) { bot.execute(byteArrayOf(0), output, -1, 9) }
            assertTrue(Connection.events.isEmpty())
        }
    }

    @Test fun stage2CswRejectsReservedStatusBeforeSense() {
        for (code in intArrayOf(3, 4, 255)) {
            cbw(9); status(Connection.cbws.size + 1, 0, code, 9)
            val error = fails(ScsiException::class.java) { execute(0, 0, 9) }
            assertEquals(org.open2352.player.scsi.ScsiFault.PROTOCOL, error.fault)
            assertEquals(code, error.botStatus)
            assertNull(error.sense)
            recovery()
            drained()
        }
    }

    @Test fun stage2CswRejectsUnsignedResidueForPassedAndFailedBeforeSense() {
        var tag = 0
        for (code in intArrayOf(0, 1)) for (residue in intArrayOf(5, Int.MIN_VALUE, -1)) {
            cbw(9); bulk(129, 0, 4, 9, 4, byteArrayOf(1, 2, 3, 4)); status(++tag, residue, code, 9)
            val error = fails(ScsiException::class.java) { execute(18, 4, 9) }
            assertEquals(org.open2352.player.scsi.ScsiFault.PROTOCOL, error.fault)
            assertNull(error.sense)
            recovery()
            drained()
        }
    }

    @Test fun stage2CswRejectsNonzeroResidueWithoutDataAndForOutput() {
        cbw(9); status(1, 1, 0, 9)
        assertEquals(org.open2352.player.scsi.ScsiFault.PROTOCOL, fails(ScsiException::class.java) { execute(0, 0, 9) }.fault)
        recovery()
        cbw(9); bulk(2, 0, 1, 9, 1, byteArrayOf(7)); status(2, 2, 0, 9)
        assertEquals(org.open2352.player.scsi.ScsiFault.PROTOCOL, fails(ScsiException::class.java) { bot.execute(byteArrayOf(42), byteArrayOf(7), 0, 9) }.fault)
        drained()
    }

    @Test fun stage2CswPhaseIgnoresUnsignedResidueAndLegalResidueTrimsOnlyReceivedBytes() {
        cbw(9); status(1, -1, 2, 9)
        val error = fails(ScsiException::class.java) { execute(0, 0, 9) }
        assertEquals(org.open2352.player.scsi.ScsiFault.PROTOCOL, error.fault)
        assertEquals(2, error.botStatus)
        assertNull(error.sense)
        recovery()
        cbw(9); bulk(129, 0, 4, 9, 3, byteArrayOf(7, 8, 9)); status(2, 2, 0, 9)
        assertArrayEquals(byteArrayOf(7, 8), execute(18, 4, 9))
        cbw(9); bulk(129, 0, 4, 9, 1, byteArrayOf(7)); status(3, 0, 0, 9)
        assertArrayEquals(byteArrayOf(7), execute(18, 4, 9))
        drained()
    }

    private fun recovery(timeout: Int = 9) {
        control(33, 255, 7, 0, 0, 0); clear(129, 0); clear(2, 0)
        Connection.expectedControlTimeout = timeout
        bot.resetRecovery(timeout)
        Connection.expectedControlTimeout = 1000
    }

    @Test fun stage2OutputHaltEndsDataWithoutReplayingPayload() {
        cbw(100); bulk(2, 0, 3, 100, -1, null)
        control(130, 0, 2, 2, 2, 1); clear(2, 0); status(1, 3, 0, 100)
        assertNull(bot.execute(byteArrayOf(42), byteArrayOf(1, 2, 3), 0, 100))
        assertEquals(listOf("bulk:2:31", "bulk:2:3", "control:0:2", "control:1:2", "bulk:129:13"), Connection.events)
        drained()
    }

    @Test fun stage2OutputZeroProgressNeverClearsOrReplays() {
        cbw(100); bulk(2, 0, 1, 100, 0, null)
        val failure = fails(ScsiException::class.java) { bot.execute(byteArrayOf(42), byteArrayOf(7), 0, 100) }
        assertEquals(org.open2352.player.scsi.ScsiFault.TRANSPORT, failure.fault)
        assertEquals(listOf("bulk:2:31", "bulk:2:1"), Connection.events)
        drained()
    }

    @Test fun stage2OutputChunksShareShrinkingLogicalBudget() {
        Connection.afterBulk = { org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(10)) }
        cbw(100); bulk(2, 0, 16384, 90, 16384, null); bulk(2, 16384, 1, 80, 1, null); status(1, 0, 0, 70)
        assertNull(bot.execute(byteArrayOf(42), ByteArray(16385), 0, 100))
        drained()
    }

    @Test fun stage2CswUnconfirmedErrorGetsOnlyOneClearAndRetry() {
        cbw(100); bulk(129, 0, 13, 100, -1, null); halt(2, 0); clear(129, 0); status(1, 0, 0, 100)
        assertNull(execute(0, 0, 100))
        drained()
    }

    @Test fun stage2CswSecondFailureIsProtocolAndRetainsFirstFailure() {
        cbw(100); bulk(129, 0, 13, 100, -1, null); halt(2, 1); clear(129, 0)
        bulk(129, 0, 13, 100, -1, null)
        val failure = fails(ScsiException::class.java) { execute(0, 0, 100) }
        assertEquals(org.open2352.player.scsi.ScsiFault.PROTOCOL, failure.fault)
        assertNotNull(failure.cause)
        drained()
    }

    @Test fun stage2ReadCdStatusRetryCannotRenewOneSecondStageBudget() {
        cbw(5000); bulk(129, 0, 13, 1000, -1, null); halt(2, 1); clear(129, 0); status(1, 0, 0, 400)
        var calls = 0
        Connection.afterBulk = { if (++calls == 2) org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(600)) }
        Connection.expectedControlTimeout = 400
        assertNull(execute(190, 0, 5000))
        drained()
    }

    @Test fun stage2PhaseFenceBlocksNextCbwUntilExplicitRecovery() {
        cbw(100); status(1, -1, 2, 100)
        val original = fails(ScsiException::class.java) { execute(0, 0, 100) }
        val before = Connection.events.toList()
        val fenced = fails(ScsiException::class.java) { execute(0, 0, 100) }
        assertEquals(org.open2352.player.scsi.ScsiFault.PROTOCOL, fenced.fault)
        assertSame(original, fenced.cause)
        assertEquals(before, Connection.events)
        recovery(100)
        cbw(100); status(2, 0, 0, 100); assertNull(execute(0, 0, 100)); drained()
    }

    @Test fun stage2RecoveryFailureRetainsTriggerAndFence() {
        cbw(100); bulk(129, 0, 13, 100, 12, ByteArray(12))
        val original = fails(ScsiException::class.java) { execute(0, 0, 100) }
        control(33, 255, 7, 0, -1, 0); Connection.expectedControlTimeout = 100
        val recoveryFailure = fails(ScsiException::class.java) { bot.resetRecovery(100) }
        assertEquals(org.open2352.player.scsi.ScsiFault.RECOVERY, recoveryFailure.fault)
        assertTrue(recoveryFailure.suppressed.any { it === original })
        val before = Connection.events.toList()
        fails(ScsiException::class.java) { execute(0, 0, 100) }
        assertEquals(before, Connection.events); drained()
    }

    @Test fun stage2IncompleteDeadlineFencesButPreCbwCancellationDoesNot() {
        Thread.currentThread().interrupt()
        try { assertEquals(org.open2352.player.scsi.ScsiFault.CANCELLED, fails(ScsiException::class.java) { execute(0, 0, 20) }.fault) }
        finally { Thread.interrupted() }
        Connection.afterBulk = { org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(20)) }
        cbw(20)
        val deadline = fails(ScsiException::class.java) { execute(0, 0, 20) }
        assertEquals(org.open2352.player.scsi.ScsiFault.DEADLINE, deadline.fault)
        Connection.afterBulk = {}
        val before = Connection.events.toList()
        assertSame(deadline, fails(ScsiException::class.java) { execute(0, 0, 20) }.cause)
        assertEquals(before, Connection.events); drained()
    }

    @Test fun stage2DataInClearFailureRetainsOriginalHaltEvidence() {
        cbw(100); bulk(129, 0, 4, 100, -1, null); halt(2, 1); clear(129, -7)
        val failure = fails(ScsiException::class.java) { execute(18, 4, 100) }
        assertEquals(org.open2352.player.scsi.ScsiFault.RECOVERY, failure.fault)
        assertTrue(failure.suppressed.any { it is ScsiException && it.fault == org.open2352.player.scsi.ScsiFault.TRANSPORT })
        drained()
    }

    @Test fun stage2ResetCancellationReportsNextStageAndRetainsTrigger() {
        cbw(100); status(1, 0, 2, 100)
        val original = fails(ScsiException::class.java) { execute(0, 0, 100) }
        control(33, 255, 7, 0, 0, 0); Connection.expectedControlTimeout = 100
        Connection.afterControl = { Thread.currentThread().interrupt() }
        try {
            val failure = fails(ScsiException::class.java) { bot.resetRecovery(100) }
            assertEquals(org.open2352.player.scsi.ScsiFault.CANCELLED, failure.fault)
            assertTrue(failure.message!!.contains("RECOVERY_CLEAR_IN"))
            assertTrue(failure.suppressed.any { it === original })
            drained()
        } finally { Thread.interrupted(); Connection.afterControl = {} }
    }

    @Test fun stage2RealDriveUsesOneExplicitResetBeforeProtocolRetry() {
        val drive = org.open2352.player.scsi.Drive(bot, { android.os.SystemClock.elapsedRealtime() * 1_000_000L }, {})
        cbw(20000); bulk(129, 0, 2352, 20000, 2352, ByteArray(2352)); status(1, -1, 2, 1000)
        control(33, 255, 7, 0, 0, 0); clear(129, 0); clear(2, 0)
        cbw(20000); bulk(129, 0, 2352, 20000, 2352, ByteArray(2352)); status(2, 0, 0, 1000)
        assertEquals(2352, drive.readCd(0, 1).size)
        assertEquals(listOf("control:255:7", "control:1:129", "control:1:2"), Connection.events.filter { it.startsWith("control:") })
        assertEquals(2, Connection.cbws.size); drained()
    }

    @Test fun stage2RealDriveShortValidStatusRereadsWithoutReset() {
        val drive = org.open2352.player.scsi.Drive(bot, { android.os.SystemClock.elapsedRealtime() * 1_000_000L }, {})
        cbw(20000); bulk(129, 0, 2352, 20000, 1, byteArrayOf(7)); status(1, 2351, 0, 1000)
        cbw(20000); bulk(129, 0, 2352, 20000, 2352, ByteArray(2352)); status(2, 0, 0, 1000)
        assertEquals(2352, drive.readCd(0, 1).size)
        assertFalse(Connection.events.any { it.startsWith("control:") }); drained()
    }

    @Test fun stage2NestedSenseProtocolFailureFencesAndPreservesCommandCause() {
        cbw(100); status(1, 0, 1, 100)
        cbw(100); bulk(129, 0, 18, 100, 18, ByteArray(18)); status(2, 19, 0, 100)
        val failure = fails(ScsiException::class.java) { execute(0, 0, 100) }
        assertEquals(1, failure.botStatus); assertNull(failure.sense)
        assertEquals(org.open2352.player.scsi.ScsiFault.PROTOCOL, (failure.cause as ScsiException).fault)
        val before = Connection.events.toList()
        assertSame(failure.cause, fails(ScsiException::class.java) { execute(0, 0, 100) }.cause)
        assertEquals(before, Connection.events); assertEquals(2, Connection.cbws.size); drained()
    }

    @Test fun stage2InterruptAfterCbwFencesWithoutFurtherIo() {
        cbw(100); Connection.afterBulk = { Thread.currentThread().interrupt() }
        try { assertEquals(org.open2352.player.scsi.ScsiFault.CANCELLED, fails(ScsiException::class.java) { execute(0, 0, 100) }.fault) }
        finally { Thread.interrupted(); Connection.afterBulk = {} }
        val before = Connection.events.toList()
        assertEquals(org.open2352.player.scsi.ScsiFault.PROTOCOL, fails(ScsiException::class.java) { execute(0, 0, 100) }.fault)
        assertEquals(before, Connection.events); drained()
    }

    @Test fun stage2StatusRetryAtExactExpiryNeverIssuesSecondRead() {
        cbw(5000); bulk(129, 0, 13, 1000, -1, null); halt(2, 1); clear(129, 0)
        Connection.afterControl = { if (Connection.events.last() == "control:1:129") org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(1000)) }
        val failure = fails(ScsiException::class.java) { execute(190, 0, 5000) }
        assertEquals(org.open2352.player.scsi.ScsiFault.DEADLINE, failure.fault)
        assertTrue(failure.suppressed.isNotEmpty()); drained()
    }

    @Test fun stage2RecoveryEveryFailureStageRetainsTriggerAndCannotClearFence() {
        for (failedStage in 0..2) {
            cbw(100); status(Connection.cbws.size + 1, 0, 2, 100)
            val trigger = fails(ScsiException::class.java) { execute(0, 0, 100) }
            control(33, 255, 7, 0, if (failedStage == 0) -7 else 0, 0)
            if (failedStage > 0) clear(129, if (failedStage == 1) -8 else 0)
            if (failedStage > 1) clear(2, -9)
            Connection.expectedControlTimeout = 100
            val failure = fails(ScsiException::class.java) { bot.resetRecovery(100) }
            assertEquals(org.open2352.player.scsi.ScsiFault.RECOVERY, failure.fault)
            assertTrue(failure.suppressed.any { it === trigger })
            val before = Connection.events.toList()
            assertSame(trigger, fails(ScsiException::class.java) { execute(0, 0, 100) }.cause)
            assertEquals(before, Connection.events)
            recovery(100); drained()
        }
    }

    @Test fun stage2RealDriveFourReadsThreeResetsShareTwentySecondBudget() {
        val drive = org.open2352.player.scsi.Drive(bot, { android.os.SystemClock.elapsedRealtime() * 1_000_000L }, {})
        for ((attempt, timeout) in listOf(1 to 20000, 2 to 19700, 3 to 19400, 4 to 19100)) {
            cbw(timeout); bulk(129, 0, 2352, timeout, 2352, ByteArray(2352)); status(attempt, 0, 2, 1000)
            if (attempt < 4) { control(33, 255, 7, 0, 0, 0); clear(129, 0); clear(2, 0) }
        }
        Connection.afterControl = { org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(100)) }
        val failure = fails(ScsiException::class.java) { drive.readCd(0, 1) }
        assertEquals(org.open2352.player.scsi.ScsiFault.PROTOCOL, failure.fault)
        assertEquals(4, Connection.cbws.size)
        assertEquals(3, Connection.events.count { it == "control:255:7" }); drained()
    }

    @Test fun stage2RealDriveIllegalRequestUsesOneSenseAndNoResetOrReplay() {
        val drive = org.open2352.player.scsi.Drive(bot)
        cbw(20000); bulk(129, 0, 2352, 20000, 0, null); status(1, 2352, 1, 1000)
        cbw(5000); bulk(129, 0, 18, 5000, 18, byteArrayOf(0x70, 0, 5, 0, 0, 0, 0, 10, 0, 0, 0, 0, 0x20, 0, 0, 0, 0, 0)); status(2, 0, 0, 5000)
        val failure = fails(ScsiException::class.java) { drive.readCd(0, 1) }
        assertEquals(5, failure.senseKey()); assertEquals(1, failure.botStatus)
        assertEquals(2, Connection.cbws.size)
        assertFalse(Connection.events.any { it.startsWith("control:") }); drained()
    }

    @Test fun stage2ResetControlsConsumeOneShrinkingDeadline() {
        control(33, 255, 7, 0, 0, 0); clear(129, 0); clear(2, 0)
        Connection.expectedControlTimeout = 300
        Connection.afterControl = {
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(100))
            Connection.expectedControlTimeout -= 100
        }
        bot.resetRecovery(300); drained()
    }

    @Test fun stage2DataHaltProbeClearAndCswShareRemainingDeadline() {
        cbw(100); bulk(129, 0, 4, 90, -1, null); halt(2, 1); clear(129, 0); status(1, 4, 0, 60)
        Connection.expectedControlTimeout = 80
        Connection.afterBulk = { org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(10)) }
        Connection.afterControl = {
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(10))
            Connection.expectedControlTimeout -= 10
        }
        assertEquals(0, execute(18, 4, 100)!!.size); drained()
    }

    @Test fun stage2CbwShortFailureFencesWithoutHiddenReset() {
        bulk(2, 0, 31, 100, 30, null)
        val trigger = fails(ScsiException::class.java) { execute(0, 0, 100) }
        val before = Connection.events.toList()
        assertSame(trigger, fails(ScsiException::class.java) { execute(0, 0, 100) }.cause)
        assertEquals(before, Connection.events); drained()
    }

    @Test fun stage2ThrowingAlternateActivationStillCleansUpAndRetainsCause() {
        installInterfaces(interfaceFor(2, 0x50, alternate = 1))
        val original = IllegalStateException("activation")
        Connection.alternateFailure = original
        val failure = fails(ScsiException::class.java) { BotTransport(mgr, dev) }
        assertSame(original, failure.cause)
        assertEquals(listOf("claim:7", "alternate:7:1", "release", "close"), Connection.events)
    }

    @Test fun stage2AlternateUnsafeCleanupReachesRealPlayerRetirement() {
        installInterfaces(interfaceFor(2, 0x50, alternate = 1))
        Connection.alternate = false; Connection.closeThrow = true
        val player = org.open2352.player.engine.CdPlayer(object : org.open2352.player.engine.CdPlayer.Listener {
            override fun onState(state: Int) {}
            override fun onTrackList(toc: org.open2352.player.scsi.Toc?) {}
            override fun onProgress(trackIndex: Int, secInTrack: Int, trackTotalSec: Int) {}
            override fun onTrackChanged(trackIndex: Int) {}
            override fun onError(message: String?) {}
        })
        try {
            player.connect(mgr, dev)
            @Suppress("UNCHECKED_CAST")
            val workers = org.open2352.player.engine.CdPlayer::class.java.getDeclaredField("connectWorkers").apply { isAccessible = true }.get(player) as List<Thread>
            workers.single().join(5000)
            assertFalse(workers.single().isAlive)
            player.release()
            (org.open2352.player.engine.CdPlayer::class.java.getDeclaredField("releaseThread").apply { isAccessible=true }.get(player) as Thread).join(5000)
            assertFalse(player.retirementOutcome!!.backendClosed)
            assertTrue(Connection.events.contains("release")); assertTrue(Connection.events.contains("close"))
        } finally { Connection.closeThrow = false; player.release() }
    }

    @Test fun reviewRound1SharedCleanupKeepsRealPlayerFailClosed() {
        installInterfaces(interfaceFor(2, 0x50, alternate = 1))
        Connection.alternate = false
        val shared = AssertionError("shared cleanup")
        Connection.releaseFailure = shared; Connection.closeFailure = shared
        fun player() = org.open2352.player.engine.CdPlayer(object : org.open2352.player.engine.CdPlayer.Listener {
            override fun onState(state: Int) {}
            override fun onTrackList(toc: org.open2352.player.scsi.Toc?) {}
            override fun onProgress(trackIndex: Int, secInTrack: Int, trackTotalSec: Int) {}
            override fun onTrackChanged(trackIndex: Int) {}
            override fun onError(message: String?) {}
        })
        fun awaitWorkers(player: org.open2352.player.engine.CdPlayer) {
            val workers = org.open2352.player.engine.CdPlayer::class.java.getDeclaredField("connectWorkers").apply { isAccessible = true }.get(player) as List<*>
            for (worker in workers.filterIsInstance<Thread>()) { worker.join(5000); assertFalse(worker.isAlive) }
        }
        val owner = player(); val dependent = player()
        try {
            owner.connect(mgr, dev); awaitWorkers(owner); owner.release()
            (org.open2352.player.engine.CdPlayer::class.java.getDeclaredField("releaseThread").apply { isAccessible=true }.get(owner) as Thread).join(5000)
            assertFalse(owner.retirementOutcome!!.backendClosed)
            assertEquals(listOf("claim:7", "alternate:7:1", "release", "close"), Connection.events)
            Connection.releaseFailure = null; Connection.closeFailure = null; Connection.alternate = true
            Connection.events.clear()
            dependent.connectAfterRelease(owner, mgr, dev); awaitWorkers(dependent)
            assertEquals(org.open2352.player.engine.CdPlayer.STATE_ERROR, dependent.state)
            assertTrue("Unsafe identity cannot reopen USB", Connection.events.isEmpty())
        } finally { Connection.releaseFailure = null; Connection.closeFailure = null; owner.release(); dependent.release() }
    }

    @Test fun phaseFaultIsStructuredAndNeverResetsInsideExecute() {
        cbw(9); status(1, 0, 2, 9)
        // A hidden reset is forbidden even if its control transfer would succeed.
        control(33, 255, 7, 0, 0, 0); clear(129, 0); clear(2, 0)
        val error = fails(ScsiException::class.java) { execute(0, 0, 9) }
        assertFalse("Single execute must not reset", Connection.events.any { it.startsWith("control:") })
        assertEquals(2, error.botStatus); assertEquals(-1, error.scsiStatus)
        val fault = error.javaClass.fields.firstOrNull { it.name == "fault" }
        assertNotNull("Policy needs structured fault", fault)
        assertEquals("PROTOCOL", fault!!.get(error).toString())
    }

    @Test fun closedBackendReportsRemovalWithoutUsbIo() {
        bot.close(); Connection.events.clear()
        val error = fails(ScsiException::class.java) { execute(0, 0, 9) }
        val fault = error.javaClass.fields.firstOrNull { it.name == "fault" }
        assertNotNull("Closed backend must carry removal domain", fault)
        assertEquals("REMOVED", fault!!.get(error).toString())
        assertTrue(Connection.events.isEmpty())
    }

    @Test fun invalidCswAndBulkFailureHaveDifferentFaultDomains() {
        cbw(9); bulk(129, 0, 13, 9, 12, ByteArray(13))
        val protocol = fails(ScsiException::class.java) { execute(0, 0, 9) }
        assertEquals(org.open2352.player.scsi.ScsiFault.PROTOCOL, protocol.fault)
        recovery()
        bulk(2, 0, 31, 9, -1, null)
        val transfer = fails(ScsiException::class.java) { execute(0, 0, 9) }
        assertEquals(org.open2352.player.scsi.ScsiFault.TRANSPORT, transfer.fault)
        drained()
    }

    @Test fun signatureTagHaltAndRecoveryFailuresCarryDomains() {
        cbw(9); val badSignature = csw(1, 0, 0); badSignature[0] = 0
        bulk(129, 0, 13, 9, 13, badSignature)
        assertEquals(org.open2352.player.scsi.ScsiFault.PROTOCOL, fails(ScsiException::class.java) { execute(0, 0, 9) }.fault)
        recovery()
        cbw(9); status(99, 0, 0, 9)
        assertEquals(org.open2352.player.scsi.ScsiFault.PROTOCOL, fails(ScsiException::class.java) { execute(0, 0, 9) }.fault)
        recovery()
        cbw(9); bulk(129, 0, 1, 9, -1, null); halt(2, 0)
        assertEquals(org.open2352.player.scsi.ScsiFault.TRANSPORT, fails(ScsiException::class.java) { execute(18, 1, 9) }.fault)
        recovery()
        cbw(9); bulk(129, 0, 13, 9, -1, null); halt(2, 1); clear(129, -1)
        assertEquals(org.open2352.player.scsi.ScsiFault.RECOVERY, fails(ScsiException::class.java) { execute(0, 0, 9) }.fault)
        drained()
    }

    @Test fun resetReceivesAndSharesRemainingBudget() {
        val entry = bot.javaClass.methods.firstOrNull { it.name == "resetRecovery" && it.parameterCount == 1 }
        assertNotNull("Recovery requires remaining timeout", entry)
        control(33, 255, 7, 0, 0, 0); clear(129, 0); clear(2, 0)
        Connection.expectedControlTimeout = 400
        entry!!.invoke(bot, 400)
        drained()
    }

    // Catches regranting the caller's timeout at every data packet and status stage.
    @Test fun logicalBudgetShrinksAcrossCbwDataChunksAndCsw() {
        Connection.afterBulk = { org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(10)) }
        cbw(100); bulk(129, 0, 16384, 90, 16384, null); bulk(129, 16384, 1, 80, 1, null); status(1, 0, 0, 70)
        assertEquals(16385, execute(18, 16385, 100)!!.size)
        drained()
    }

    @Test fun requestSenseUsesOnlyParentRemainingBudget() {
        Connection.afterBulk = { org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(10)) }
        cbw(100); status(1, 0, 1, 90)
        cbw(80); bulk(129, 0, 18, 70, 8, byteArrayOf(0x72, 5, 0x20, 0, 0, 0, 0, 0)); status(2, 10, 0, 60)
        val error = fails(ScsiException::class.java) { execute(18, 0, 100) }
        assertEquals(5, error.senseKey()); assertEquals(1, error.botStatus)
        drained()
    }

    @Test fun dataBudgetExhaustionDoesNotStartStatusIo() {
        Connection.afterBulk = { org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(10)) }
        cbw(20); bulk(129, 0, 1, 10, 1, null)
        val error = fails(ScsiException::class.java) { execute(18, 1, 20) }
        assertEquals(org.open2352.player.scsi.ScsiFault.DEADLINE, error.fault)
        drained()
    }

    @Test fun resetSubstepsStopAtExhaustionOrCancellation() {
        for (cancel in listOf(false, true)) {
            control(33, 255, 7, 0, 0, 0)
            Connection.expectedControlTimeout = 20
            Connection.afterControl = {
                if (cancel) Thread.currentThread().interrupt()
                else org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(20))
            }
            try {
                val error = fails(ScsiException::class.java) { bot.resetRecovery(20) }
                assertEquals(if (cancel) org.open2352.player.scsi.ScsiFault.CANCELLED else org.open2352.player.scsi.ScsiFault.DEADLINE, error.fault)
                drained()
            } finally { Thread.interrupted(); Connection.afterControl = {} }
        }
    }

    @Test fun failedSenseAtDeadlineRetainsPrimaryBotFailureAndDeadlineCause() {
        Connection.afterBulk = { org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(10)) }
        cbw(20); status(1, 0, 1, 10)
        val error = fails(ScsiException::class.java) { execute(18, 0, 20) }
        assertEquals(1, error.botStatus)
        assertEquals(org.open2352.player.scsi.ScsiFault.COMMAND, error.fault)
        assertEquals(org.open2352.player.scsi.ScsiFault.DEADLINE, (error.cause as ScsiException).fault)
        drained()
    }

    @Test fun failedOutputClearIsNotSwallowedAndRetainsTransferCause() {
        cbw(9); bulk(2, 0, 1, 9, -1, null); control(130, 0, 2, 2, 2, 1); clear(2, -1)
        val error = fails(ScsiException::class.java) { bot.execute(byteArrayOf(42), byteArrayOf(1), 0, 9) }
        assertEquals(org.open2352.player.scsi.ScsiFault.RECOVERY, error.fault)
        assertTrue(error.suppressed.any { it is ScsiException && it.fault == org.open2352.player.scsi.ScsiFault.TRANSPORT })
        drained()
    }

    @Test fun exactCbw31AndCsw13NoDataNullableReturn() {
        cbw(4321); status(1, 0, 0, 4321); assertNull(execute(27, 0, 4321)); assertArrayEquals(byteArrayOf(85,83,66,67,1,0,0,0,0,0,0,0,0,0,1,27,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0), Connection.cbws[0]); drained()
    }
    @Test fun signedTagOverflowKeepsUnsignedBitPatternLittleEndian() {
        ReflectionHelpers.setField(bot, "tag", Int.MAX_VALUE); cbw(9); status(Int.MIN_VALUE, 0, 0, 9); assertNull(execute(0, 0, 9)); val b = Connection.cbws[0]
        assertArrayEquals(byteArrayOf(0,0,0,-128), b.copyOfRange(4,8)); assertArrayEquals(byteArrayOf(0,0,0,0), b.copyOfRange(8,12)); drained()
    }
    @Test fun legalResidueBoundsAndActualReadLimit() {
        var tag = 0
        for ((residue, expected) in listOf(0 to byteArrayOf(7,8,9), 2 to byteArrayOf(7,8), 4 to ByteArray(0))) {
            cbw(8); bulk(129,0,4,8,3,byteArrayOf(7,8,9)); status(++tag,residue,0,8)
            assertArrayEquals(expected, execute(18,4,8))
        }
        drained()
    }
    @Test fun alignedIntermediateChunksAndFinalRemainder() { cbw(20000); bulk(129,0,16384,20000,16384,null); bulk(129,16384,16384,20000,16384,null); bulk(129,32768,7,20000,7,null); status(1,0,0,1000); assertEquals(32775, execute(190,32775,20000)!!.size); drained() }
    @Test fun nonDivisorPacketAlignmentAndPacketLargerThanChunk() {
        var tag = 0; for (packet in intArrayOf(1000,20000)) { ReflectionHelpers.setField(bot,"epIn",endpoint(packet)); val chunk = if (packet == 1000) 16000 else 20000; cbw(9); bulk(129,0,chunk,9,chunk,null); bulk(129,chunk,3,9,3,null); status(++tag,0,0,9); assertEquals(chunk + 3,execute(18,chunk + 3,9)!!.size) }; drained()
    }
    @Test fun timeoutSuspectedAndCswClearFailureNeverRetry() {
        fails(IllegalArgumentException::class.java) { execute(0,0,0) }
        cbw(9); bulk(129,0,13,9,-1,null); halt(2,1); clear(129,-3); assertTrue(fails(ScsiException::class.java) { execute(0,0,9) }.message!!.contains("stage=CSW_CLEAR_HALT")); drained()
    }
    @Test fun shortPacketAndZlpEndDataWithoutConsumingCsw() { for (n in intArrayOf(0,3)) { cbw(5); bulk(129,0,8,5,n,byteArrayOf(1,2,3)); status(if (n == 0) 1 else 2,0,0,5); assertEquals(n,execute(18,8,5)!!.size) }; drained() }
    @Test fun readCdOnlyCswTimeoutIsCappedIncludingNegativeCaller() { var tag = 0; for (timeout in intArrayOf(20000,500)) { cbw(timeout); status(++tag,0,0,minOf(timeout,1000)); execute(190,0,timeout) }; cbw(9000); status(++tag,0,0,9000); execute(27,0,9000); drained() }
    @Test fun cbwShortTransferFailsWithoutRecovery() { bulk(2,0,31,5,30,null); assertTrue(fails(ScsiException::class.java) { execute(0,0,5) }.message!!.contains("stage=CBW result=30 expected=31")); drained() }
    @Test fun everyNonnegativeShortCswFailsImmediatelyWithoutRetry() { for (n in intArrayOf(0,1,12)) { cbw(5); bulk(129,0,13,5,n,ByteArray(13)); assertEquals("USB_PROTOCOL_ERROR stage=CSW length=$n",fails(ScsiException::class.java) { execute(0,0,5) }.message); recovery(5) }; drained() }
    @Test fun cswConfirmedHaltRetriesExactlyOnce() { cbw(5); bulk(129,0,13,5,-1,null); halt(2,1); clear(129,0); status(1,0,0,5); assertNull(execute(0,0,5)); drained() }
    @Test fun secondCswHaltFailsWithoutSecondClear() { cbw(5); bulk(129,0,13,5,-1,null); halt(2,1); clear(129,0); bulk(129,0,13,5,-1,null); assertEquals("USB_TRANSFER_FAILED stage=CSW kind=REPEATED_HALT",fails(ScsiException::class.java) { execute(0,0,5) }.message); drained() }
    @Test fun unconfirmedDataHaltFailsWithoutRetryOrClear() { for (result in intArrayOf(-1,0,1,2)) { cbw(9); bulk(129,0,1,9,-1,null); halt(result,0); assertTrue(fails(ScsiException::class.java) { execute(18,1,9) }.message!!.contains(if (result == 2) "UNKNOWN_NO_HALT" else "UNKNOWN_ENDPOINT_STATUS")); recovery() }; drained() }
    @Test fun dataInHaltEndsDataThenReadsStatus() { cbw(9); bulk(129,0,8,9,-1,null); halt(2,1); clear(129,0); status(1,8,0,9); assertArrayEquals(ByteArray(0),execute(18,8,9)); drained() }
    @Test fun dataInNoHaltAndClearFailurePropagate() {
        cbw(9); bulk(129,0,8,9,-1,null); halt(2,0); assertTrue(fails(ScsiException::class.java) { execute(18,8,9) }.message!!.contains("stage=DATA_IN"))
        recovery()
        cbw(9); bulk(129,0,8,9,-1,null); halt(2,1); clear(129,-1); assertTrue(fails(ScsiException::class.java) { execute(18,8,9) }.message!!.contains("stage=DATA_IN_CLEAR_HALT")); drained()
    }
    @Test fun cswSignatureAndTagRejectBeforeSense() {
        cbw(9); val b = csw(1,0,1); b[0] = 0; bulk(129,0,13,9,13,b); assertTrue(fails(ScsiException::class.java) { execute(0,0,9) }.message!!.contains("签名错误"))
        recovery()
        cbw(9); status(3,0,1,9); assertEquals("CSW tag 不匹配: 期望 2 实际 3",fails(ScsiException::class.java) { execute(0,0,9) }.message); drained()
    }
    @Test fun resetOrderedAndStopsAtFirstFailure() {
        for (stage in 0 until 3) { control(33,255,7,0,if (stage == 0) -1 else 0,0); if (stage > 0) clear(129,if (stage == 1) -2 else 0); if (stage > 1) clear(2,-3); assertTrue(fails(ScsiException::class.java) { bot.resetRecovery() }.message!!.contains(arrayOf("stage=RESET","stage=RECOVERY_CLEAR_IN","stage=RECOVERY_CLEAR_OUT")[stage])); drained() }
        control(33,255,7,0,0,0); clear(129,0); clear(2,0); bot.resetRecovery(); assertEquals(listOf("control:255:7","control:1:129","control:1:2"),Connection.events.takeLast(3)); drained()
    }
    @Test fun botCommandFailureIsNotReportedAsScsiStatus() {
        cbw(9); status(1, 0, 1, 9)
        cbw(9); bulk(129, 0, 18, 9, 8, byteArrayOf(0x72, 5, 0x20, 0, 0, 0, 0, 0)); status(2, 10, 0, 9)
        val error = fails(ScsiException::class.java) { execute(0, 0, 9) }
        val botStatus = error.javaClass.fields.firstOrNull { it.name == "botStatus" }
        val scsiStatus = error.javaClass.fields.firstOrNull { it.name == "scsiStatus" }
        assertNotNull("BOT status requires its own domain", botStatus)
        assertNotNull("SCSI status cannot alias CSW status", scsiStatus)
        assertEquals(1, botStatus!!.getInt(error))
        assertEquals(-1, scsiStatus!!.getInt(error))
        assertEquals(1, error.status)
        assertEquals(5, error.senseKey())
        drained()
    }

    @Test fun failedRequestSenseRetainsDiagnosticCause() {
        cbw(9); status(1, 0, 1, 9)
        bulk(2, 0, 31, 9, 30, null)
        val error = fails(ScsiException::class.java) { execute(0, 0, 9) }
        assertEquals(1, error.status)
        assertNull(error.sense)
        assertNotNull("REQUEST SENSE failure must remain diagnosable", error.cause)
        assertTrue(error.cause!!.message!!.contains("stage=CBW"))
        drained()
    }

    @Test fun phaseErrorLeavesRecoveryToCaller() { cbw(9); status(1,0,2,9); val e = fails(ScsiException::class.java) { execute(0,0,9) }; assertEquals("BOT phase error",e.message); assertEquals(2,e.botStatus); assertEquals(-1,e.scsiStatus); assertNull(e.sense); drained() }
    @Test fun requestSenseUsesReentrantExecuteAndPreservesReturnedIdentity() {
        val sense = byteArrayOf(1,2,3); var calls = 0
        val subclass = object : BotTransport(mgr,dev) {
            @Synchronized override fun execute(c: ByteArray?, out: ByteArray?, n: Int, t: Int): ByteArray? {
                calls++; if (c!![0].toInt() == 3) { assertArrayEquals(byteArrayOf(3,0,0,0,18,0),c); assertNull(out); assertEquals(18,n); assertEquals(9,t); assertTrue(Thread.holdsLock(this)); return sense }; return super.execute(c,out,n,t)
            }
        }
        cbw(9); status(1,0,1,9); val e = fails(ScsiException::class.java) { subclass.execute(byteArrayOf(0),null,0,9) }; assertSame(sense,e.sense); assertEquals(2,calls); drained()
    }
    @Test fun requestSenseRecursiveFailureReturnsNullAndGuardFinallyResets() {
        cbw(9); status(1,0,1,9); cbw(9); bulk(129,0,18,9,18,ByteArray(18)); status(2,0,1,9); assertNull(fails(ScsiException::class.java) { execute(0,0,9) }.sense)
        cbw(9); status(3,0,1,9); cbw(9); bulk(129,0,18,9,18,ByteArray(18)); status(4,0,0,9); val e = fails(ScsiException::class.java) { execute(0,0,9) }; assertEquals(1,e.status); assertEquals(18,e.sense!!.size); drained()
    }
    @Test fun senseRuntimeEscapesButFinallyClearsGuard() {
        val marker = RuntimeException("sense"); var first = true
        val b = object : BotTransport(mgr,dev) { override fun execute(c: ByteArray?, o: ByteArray?, n: Int, t: Int): ByteArray? { if (c!![0].toInt() == 3 && first) { first = false; throw marker }; return super.execute(c,o,n,t) } }
        cbw(9); status(1,0,1,9); assertSame(marker,fails(RuntimeException::class.java) { b.execute(byteArrayOf(0),null,0,9) })
        cbw(9); status(2,0,1,9); cbw(9); bulk(129,0,18,9,0,null); status(3,18,0,9); assertEquals(0,fails(ScsiException::class.java) { b.execute(byteArrayOf(0),null,0,9) }.sense!!.size); drained()
    }
    @Test fun outputPartialWritesRetainProgressWithoutReplay() {
        cbw(9); bulk(2,0,3,9,1,byteArrayOf(1,2,3)); bulk(2,1,2,9,2,byteArrayOf(2,3)); status(1,0,0,9)
        assertNull(bot.execute(byteArrayOf(42),byteArrayOf(1,2,3),0,9)); assertEquals(0,Connection.cbws[0][12].toInt()); assertEquals(3,Connection.cbws[0][8].toInt()); drained()
    }
    @Test fun outputUnconfirmedFailureNeverClearsOrReplays() {
        cbw(9); bulk(2,0,1,9,-1,null); control(130,0,2,2,2,0)
        assertEquals(org.open2352.player.scsi.ScsiFault.TRANSPORT, fails(ScsiException::class.java) { bot.execute(byteArrayOf(42),byteArrayOf(1),0,9) }.fault)
        drained()
    }
    @Test fun argumentValidationCheckedScsiAndClosedPrecedence() {
        for (c in arrayOf<ByteArray?>(null,ByteArray(0),ByteArray(17))) assertEquals("非法 CDB",fails(ScsiException::class.java) { bot.execute(c,ByteArray(1),1,9) }.message)
        assertEquals("不支持双向数据阶段",fails(ScsiException::class.java) { bot.execute(byteArrayOf(0),ByteArray(0),1,9) }.message); bot.close()
        assertEquals("BotTransport 已关闭",fails(ScsiException::class.java) { bot.execute(null,null,0,9) }.message); assertEquals("BotTransport 已关闭",fails(ScsiException::class.java) { bot.resetRecovery() }.message); drained()
    }
    @Test fun closeCleanupIdempotentEvenWhenBothCleanupCallsThrow() {
        Connection.releaseThrow = true; Connection.closeThrow = true
        val error = fails(IllegalStateException::class.java) { bot.close() }
        assertEquals("release", error.cause!!.message)
        assertEquals(listOf("close"), error.suppressed.map { it.message })
        bot.close(); assertEquals(listOf("release","close"),Connection.events); drained()
    }
    // A logical closed flag must not hide physical cleanup failure from the owner.
    @Test fun retirementCloseReleaseInterfaceFailureStillClosesConnectionAndReportsCause() = assertCloseFailure(true, false)

    @Test fun retirementCloseConnectionFailureIsNotSwallowed() = assertCloseFailure(false, true)

    @Test fun retirementCloseBothFailuresRetainBothCausesAndAttemptEachOnce() = assertCloseFailure(true, true)

    private fun assertCloseFailure(releaseFails: Boolean, closeFails: Boolean) {
        Connection.releaseThrow = releaseFails
        Connection.closeThrow = closeFails
        val error = fails(Throwable::class.java) { bot.close() }
        assertEquals("Cleanup operations must be attempted independently", listOf("release", "close"), Connection.events)
        fun containsDiagnostic(failure: Throwable, message: String): Boolean =
            failure.message == message || failure.cause?.let { containsDiagnostic(it, message) } == true ||
                failure.suppressed.any { containsDiagnostic(it, message) }
        if (releaseFails) assertTrue("Original interface release failure lost", containsDiagnostic(error, "release"))
        if (closeFails) assertTrue("Original connection close failure lost", containsDiagnostic(error, "close"))
        // Repeated close may re-report its stored outcome, but may not retry native cleanup.
        try { bot.close() } catch (_: Throwable) { }
        assertEquals(listOf("release", "close"), Connection.events)
        drained()
    }

    @Test fun retirementCloseSuccessfulCleanupRemainsExactlyOnce() {
        bot.close()
        bot.close()
        assertEquals(listOf("release", "close"), Connection.events)
        drained()
    }

    @Test fun reviewConstructorClaimFailureRetainsPrimaryAndCleanupCause() {
        Connection.claim = false; Connection.closeThrow = true
        val thrown = fails(Throwable::class.java) { BotTransport(mgr, dev) }
        assertEquals(listOf("claim:7", "close"), Connection.events)
        assertTrue("Constructor must preserve checked claim fault instead of replacing it with close failure", thrown is ScsiException)
        assertTrue(thrown.message!!.contains("claim"))
        assertTrue("Original cleanup cause must remain inspectable", thrown.suppressed.any { it.message == "close" })
    }

    @Test fun reviewConstructorUnsafeClosureMustReachPlayerRetirement() {
        Connection.claim = false; Connection.closeThrow = true
        val callbacks = arrayListOf<String>()
        val player = org.open2352.player.engine.CdPlayer(object : org.open2352.player.engine.CdPlayer.Listener {
            override fun onState(state: Int) {}
            override fun onTrackList(toc: org.open2352.player.scsi.Toc?) {}
            override fun onProgress(trackIndex: Int, secInTrack: Int, trackTotalSec: Int) {}
            override fun onTrackChanged(trackIndex: Int) {}
            override fun onError(message: String?) { callbacks.add(message ?: "") }
        })
        try {
            player.connect(mgr, dev)
            @Suppress("UNCHECKED_CAST")
            val workers = org.open2352.player.engine.CdPlayer::class.java.getDeclaredField("connectWorkers").apply { isAccessible = true }.get(player) as List<Thread>
            workers.single().join(5000)
            player.release()
            (org.open2352.player.engine.CdPlayer::class.java.getDeclaredField("releaseThread").apply { isAccessible=true }.get(player) as Thread).join(5000)
            val outcome = player.retirementOutcome!!
            assertFalse("Failed constructor cleanup must not certify backend closed", outcome.backendClosed)
            Connection.claim = true; Connection.closeThrow = false
            Connection.events.clear()
            val dependent = org.open2352.player.engine.CdPlayer(object : org.open2352.player.engine.CdPlayer.Listener {
                override fun onState(state: Int) {}
                override fun onTrackList(toc: org.open2352.player.scsi.Toc?) {}
                override fun onProgress(trackIndex: Int, secInTrack: Int, trackTotalSec: Int) {}
                override fun onTrackChanged(trackIndex: Int) {}
                override fun onError(message: String?) {}
            })
            try {
                dependent.connectAfterRelease(player, mgr, dev)
                val handoffs = org.open2352.player.engine.CdPlayer::class.java.getDeclaredField("connectWorkers").apply { isAccessible = true }.get(dependent) as List<*>
                for (t in handoffs.filterIsInstance<Thread>()) t.join(5000)
                assertTrue("Unsafe constructor identity cannot reopen USB", Connection.events.isEmpty())
                assertEquals(org.open2352.player.engine.CdPlayer.STATE_ERROR, dependent.state)
            } finally { dependent.release() }
        } finally { Connection.closeThrow = false; player.release() }
    }

    @Test fun constructorNullValidationAndClaimFailureCloses() {
        assertEquals("UsbManager/UsbDevice 为空",fails(ScsiException::class.java) { BotTransport(null,dev) }.message); assertEquals("UsbManager/UsbDevice 为空",fails(ScsiException::class.java) { BotTransport(mgr,null) }.message)
        Connection.claim = false; assertEquals("claim USB 接口失败",fails(ScsiException::class.java) { BotTransport(mgr,dev) }.message); assertEquals(listOf("claim:7","close"),Connection.events)
    }
    @Test fun runtimeContractOpenDeclaredThrowsAndInstanceSynchronized() {
        assertFalse(Modifier.isFinal(BotTransport::class.java.modifiers)); assertArrayEquals(arrayOf(ScsiException::class.java),BotTransport::class.java.getConstructor(UsbManager::class.java,UsbDevice::class.java).exceptionTypes)
        for (m in arrayOf(BotTransport::class.java.getMethod("execute",ByteArray::class.java,ByteArray::class.java,Int::class.javaPrimitiveType,Int::class.javaPrimitiveType),BotTransport::class.java.getMethod("resetRecovery"),BotTransport::class.java.getMethod("close"))) {
            assertFalse(Modifier.isFinal(m.modifiers)); assertFalse(Modifier.isStatic(m.modifiers)); assertTrue(Modifier.isSynchronized(m.modifiers)); assertArrayEquals(if (m.name == "close") emptyArray<Class<*>>() else arrayOf(ScsiException::class.java),m.exceptionTypes)
        }
    }
}
