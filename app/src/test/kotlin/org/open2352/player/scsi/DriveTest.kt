package org.open2352.player.scsi

import org.junit.Test
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Modifier
import java.util.LinkedList

/** Real Drive, scripted transport boundary only; no Drive shadow. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class DriveTest {
    class Script(vararg values: Any?) : ScsiTransport {
        val replies = LinkedList<Any?>().apply { addAll(values) }
        val commands = mutableListOf<ByteArray>()
        val events = mutableListOf<String>()
        val lengths = mutableListOf<Int>()
        val timeouts = mutableListOf<Int>()
        var resetFailure: ScsiException? = null
        override fun execute(cdb: ByteArray?, dataOut: ByteArray?, dataInLen: Int, timeoutMs: Int): ByteArray? {
            assertNull(dataOut); commands.add(cdb!!.clone()); lengths.add(dataInLen); timeouts.add(timeoutMs); events.add("execute")
            if (replies.isEmpty()) throw AssertionError("Unexpected execute")
            val next = replies.remove()
            if (next is ScsiException) throw next
            if (next is RuntimeException) throw next
            return next as ByteArray?
        }
        override fun resetRecovery() { events.add("reset"); resetFailure?.let { throw it } }
        override fun close() { events.add("close") }
        fun command(index: Int, length: Int, timeout: Int, vararg bytes: Int) {
            val expected = ByteArray(bytes.size) { bytes[it].toByte() }
            assertArrayEquals(expected, commands[index]); assertEquals(length, lengths[index].toInt()); assertEquals(timeout, timeouts[index].toInt())
        }
    }
    private fun sense(key: Int, asc: Int, ascq: Int): ScsiException {
        val b = ByteArray(14); b[0] = 0x70; b[7] = 6; b[2] = key.toByte(); b[12] = asc.toByte(); b[13] = ascq.toByte()
        return ScsiException("device", 2, b)
    }
    fun interface Action { fun run() }
    private fun <T : Throwable> fails(type: Class<T>, action: Action): T {
        try { action.run(); fail("Expected $type") }
        catch (e: Throwable) { if (!type.isInstance(e)) throw e; return type.cast(e) }
        throw AssertionError()
    }
    @Test fun reviewCancelledSpeedMustPropagateWithoutMediaInvalidation() {
        val marker = ScsiException("speed cancelled", fault = ScsiFault.CANCELLED)
        val script = Script(marker)
        val error = fails(ScsiException::class.java) { Drive(script, { 0L }, {}).setSpeedX(8) }
        assertSame(marker, error.cause); assertEquals(ScsiFault.CANCELLED, error.fault)
        assertFalse(error.invalidatesMediaSession()); assertEquals(listOf("execute"), script.events)
    }

    @Test fun reviewAbsentCommandSenseInvalidatesButCancellationDoesNot() {
        val command = ScsiException("no sense", -1, null, null, 1, -1, ScsiFault.COMMAND)
        val script = Script(command)
        val error = fails(ScsiException::class.java) { Drive(script, { 0L }, {}).setSpeedX(8) }
        assertSame(command, error.cause); assertTrue(error.invalidatesMediaSession())
        assertEquals(-1, error.asc()); assertEquals(ScsiFault.COMMAND, error.fault)
        assertFalse(ScsiException("cancel", fault = ScsiFault.CANCELLED).invalidatesMediaSession())
    }

    @Test fun reviewTruncatedDescriptorSpeedCannotBeSwallowedAsOptionalRefusal() {
        val marker = ScsiException("truncated", 2, byteArrayOf(0x72, 6, 0x29, 0, 0, 0, 0, 4))
        val script = Script(marker)
        val error = fails(ScsiException::class.java) { Drive(script, { 0L }, {}).setSpeedX(8) }
        assertSame(marker, error.cause); assertSame(marker.sense, error.sense)
        assertEquals(ScsiFault.COMMAND, error.fault); assertEquals(listOf("execute"), script.events)
    }

    @Test fun reviewTocReadinessFailureRetainsTriggerUaAndAuthoritativeLaterFault() {
        val trigger = sense(6, 0x29, 0)
        val later = ScsiException("ready transport", 7, null, null, -1, -1, ScsiFault.TRANSPORT)
        val script = Script(trigger, later)
        val drive = Drive(script, { 0L }, {})
        val error = fails(ScsiException::class.java) { drive.beforeSnapshotInstalled { drive.readToc() } }
        assertSame(later, error.cause); assertEquals(ScsiFault.TRANSPORT, error.fault); assertEquals(7, error.status)
        assertEquals(listOf(0x43, 0), script.commands.map { it[0].toInt() and 255 })
        assertArrayEquals(arrayOf<Throwable>(trigger), error.suppressed)
    }

    @Test fun reviewEjectUnlockFailureRetainsFirstFaultAndLaterDomain() { assertEjectFailureHistory(false) }
    @Test fun reviewEjectSecondFailureRetainsFirstFaultAndLaterDomain() { assertEjectFailureHistory(true) }
    private fun assertEjectFailureHistory(second: Boolean) {
        val trigger = sense(5, 0x20, 0)
        val later = ScsiException("later transport", 9, null, null, -1, -1, ScsiFault.TRANSPORT)
        val script = if (second) Script(trigger, null, later) else Script(trigger, later)
        val error = fails(ScsiException::class.java) { Drive(script, { 0L }, {}).eject() }
        assertSame(later, error.cause); assertEquals(ScsiFault.TRANSPORT, error.fault); assertEquals(9, error.status)
        assertEquals(if (second) listOf(0x1b, 0x1e, 0x1b) else listOf(0x1b, 0x1e), script.commands.map { it[0].toInt() and 255 })
        assertArrayEquals(arrayOf<Throwable>(trigger), error.suppressed)
    }

    @Test fun reviewGenericPreInterruptedCannotIssueInitialCommand() {
        val script = Script(ByteArray(36))
        Thread.currentThread().interrupt()
        try {
            val error = fails(ScsiException::class.java) { Drive(script, { 0L }, {}).inquiry() }
            assertEquals(ScsiFault.CANCELLED, error.fault); assertTrue(script.commands.isEmpty())
            assertTrue(Thread.currentThread().isInterrupted)
        } finally { Thread.interrupted() }
    }

    @Test fun reviewGenericUaInterruptionStopsBeforeRetryRetainingTrigger() { assertGenericInterrupt(false) }
    @Test fun reviewTocUaInterruptionStopsBeforeNestedTurRetainingTrigger() { assertGenericInterrupt(true) }
    private fun assertGenericInterrupt(toc: Boolean) {
        val trigger = sense(6, 0x29, 0)
        val commands = mutableListOf<Int>()
        val transport = object : ScsiTransport {
            override fun execute(cdb: ByteArray?, dataOut: ByteArray?, dataInLen: Int, timeoutMs: Int): ByteArray? {
                commands.add(cdb!![0].toInt() and 255)
                if (commands.size == 1) { Thread.currentThread().interrupt(); throw trigger }
                return if (dataInLen == 0x324) byteArrayOf(0,18,1,1,0,0,1,0,0,0,0,100,0,0,-86,0,0,0,0,-81) else ByteArray(dataInLen)
            }
            override fun resetRecovery() { fail("No reset") }
            override fun close() {}
        }
        val drive = Drive(transport, { 0L }, {})
        try {
            val error = fails(ScsiException::class.java) { drive.beforeSnapshotInstalled { if (toc) drive.readToc() else drive.inquiry() } }
            assertEquals(ScsiFault.CANCELLED, error.fault); assertSame(trigger, error.cause)
            assertEquals(listOf(if (toc) 0x43 else 0x12), commands); assertTrue(Thread.currentThread().isInterrupted)
        } finally { Thread.interrupted() }
    }

    @Test fun reviewReadNotReadyPauseInterruptionIsCancelledWithOriginalCause() {
        val trigger = sense(2, 4, 0); val script = Script(trigger, ByteArray(2352))
        try {
            val error = fails(ScsiException::class.java) { Drive(script, { 0L }, { throw InterruptedException("injected") }).readCd(0, 1) }
            assertSame(trigger, error.cause); assertEquals(listOf("execute"), script.events)
            assertTrue(Thread.currentThread().isInterrupted); assertEquals(ScsiFault.CANCELLED, error.fault)
        } finally { Thread.interrupted() }
    }

    @Test fun reviewNestedTocReadinessConsumesRemainingBudget() {
        var now = 0L; val trigger = sense(6, 0x29, 0); val commands = mutableListOf<Int>(); val timeouts = mutableListOf<Int>()
        val transport = object : ScsiTransport {
            override fun execute(cdb: ByteArray?, dataOut: ByteArray?, dataInLen: Int, timeoutMs: Int): ByteArray? {
                commands.add(cdb!![0].toInt() and 255); timeouts.add(timeoutMs)
                now += 1_000_000_000L
                if (commands.size == 1) throw trigger
                return if (dataInLen == 0) null else byteArrayOf(0,18,1,1,0,0,1,0,0,0,0,100,0,0,-86,0,0,0,0,-81)
            }
            override fun resetRecovery() { fail("No reset") }; override fun close() {}
        }
        val drive = Drive(transport, { now }, {}); drive.beforeSnapshotInstalled { drive.readToc() }
        assertEquals(listOf(0x43, 0, 0x43), commands); assertEquals(listOf(10000,9000,8000), timeouts)
    }

    @Test fun reviewEjectThreeCommandsConsumeOneRemainingBudget() {
        var now = 0L; val trigger = sense(5, 0x20, 0); val commands = mutableListOf<Int>(); val timeouts = mutableListOf<Int>()
        val transport = object : ScsiTransport {
            override fun execute(cdb: ByteArray?, dataOut: ByteArray?, dataInLen: Int, timeoutMs: Int): ByteArray? {
                commands.add(cdb!![0].toInt() and 255); timeouts.add(timeoutMs); now += 1_000_000_000L
                if (commands.size == 1) throw trigger
                return null
            }
            override fun resetRecovery() { fail("No reset") }; override fun close() {}
        }
        Drive(transport, { now }, {}).eject()
        assertEquals(listOf(0x1b,0x1e,0x1b), commands); assertEquals(listOf(5000,4000,3000), timeouts)
    }

    @Test fun stage1InitializationRejectsOtherAndUnknownUaWithoutAcknowledgement() {
        for (marker in listOf(sense(6, 0x2a, 0), ScsiException("unknown-ua", 2,
            byteArrayOf(0x70, 0, 6, 0, 0, 0, 0, 0)))) {
            val script = Script(marker, ByteArray(36))
            val drive = Drive(script)
            val error = fails(ScsiException::class.java) { drive.beforeSnapshotInstalled { drive.inquiry() } }
            assertSame(marker, error.cause)
            assertEquals(listOf("execute"), script.events)
        }
    }

    @Test fun stage1InitializationDecodedResetCanAcknowledgeWithinRemainingBudget() {
        var now = 0L
        val marker = sense(6, 0x29, 0)
        val timeouts = mutableListOf<Int>()
        val transport = object : ScsiTransport {
            override fun execute(cdb: ByteArray?, dataOut: ByteArray?, dataInLen: Int, timeoutMs: Int): ByteArray? {
                timeouts.add(timeoutMs)
                if (timeouts.size == 1) { now += 1_000_000_000L; throw marker }
                return ByteArray(36)
            }
            override fun resetRecovery() { fail("No reset for UA acknowledgement") }
            override fun close() {}
        }
        val drive = Drive(transport, { now }, {})
        drive.beforeSnapshotInstalled { drive.inquiry() }
        assertEquals(listOf(5000, 4000), timeouts)
    }

    @Test fun stage1InquiryCannotRenewExhaustedLogicalBudgetAfterUnitAttention() {
        assertGenericUaCannotRenewBudget(false)
    }

    @Test fun stage1TocCannotRenewExhaustedLogicalBudgetAfterUnitAttention() {
        assertGenericUaCannotRenewBudget(true)
    }

    private fun assertGenericUaCannotRenewBudget(tocCommand: Boolean) {
        var now = 0L
        val marker = sense(6, 0x29, 0)
        val timeouts = mutableListOf<Int>()
        val transport = object : ScsiTransport {
            override fun execute(cdb: ByteArray?, dataOut: ByteArray?, dataInLen: Int, timeoutMs: Int): ByteArray? {
                assertEquals(if (tocCommand) 0x43 else 0x12, cdb!![0].toInt() and 255)
                timeouts.add(timeoutMs)
                now += timeoutMs * 1_000_000L
                throw marker
            }
            override fun resetRecovery() { fail("UA is not BOT desynchronization") }
            override fun close() {}
        }
        val drive = Drive(transport, { now }, { fail("No sleep required for generic command budget") })
        val error = fails(ScsiException::class.java) { drive.beforeSnapshotInstalled { if (tocCommand) drive.readToc() else drive.inquiry() } }
        assertEquals("No command may renew the exhausted logical budget", listOf(if (tocCommand) 10000 else 5000), timeouts)
        assertSame("Retain the original UA even when deadline ends revalidation", marker, error.cause)
        assertEquals(ScsiFault.COMMAND, marker.fault)
        assertEquals(0x29, marker.asc())
    }

    @Test fun stage1EjectFallbackCannotRenewLogicalOperationBudget() {
        var now = 0L
        val marker = sense(5, 0x20, 0)
        val timeouts = mutableListOf<Int>()
        val transport = object : ScsiTransport {
            override fun execute(cdb: ByteArray?, dataOut: ByteArray?, dataInLen: Int, timeoutMs: Int): ByteArray? {
                timeouts.add(timeoutMs); now += timeoutMs * 1_000_000L; throw marker
            }
            override fun resetRecovery() { fail("No reset") }
            override fun close() {}
        }
        val error = fails(ScsiException::class.java) { Drive(transport, { now }, {}).eject() }
        assertEquals(listOf(5000), timeouts)
        assertSame(marker, error.cause)
    }

    @Test fun completedShortReadRetriesWithoutReset() {
        val script = Script(ByteArray(1), ByteArray(2352))
        assertEquals(2352, Drive(script).readCd(0, 1).size)
        assertEquals(listOf("execute", "execute"), script.events)
    }

    @Test fun unapprovedSenseDoesNotResetOrRetry() {
        for (key in listOf(0, 1, 4, 7, 8, 9, 10, 11, 14)) {
            val marker = sense(key, 0, 0)
            val script = Script(marker, ByteArray(2352))
            val error = fails(ScsiException::class.java) { Drive(script).readCd(0, 1) }
            assertSame(marker, error.cause)
            assertEquals(listOf("execute"), script.events)
        }
    }

    @Test fun recoveryWrapperPreservesFaultAndBothCauses() {
        for (fault in listOf(ScsiFault.RECOVERY, ScsiFault.DEADLINE, ScsiFault.CANCELLED)) {
            val read = ScsiException("phase", fault = ScsiFault.PROTOCOL)
            val recovery = ScsiException("reset", fault = fault)
            val script = Script(read).apply { resetFailure = recovery }
            val error = fails(ScsiException::class.java) { Drive(script).readCd(0, 1) }
            assertEquals(fault, error.fault)
            assertSame(recovery, error.cause)
            assertArrayEquals(arrayOf<Throwable>(read), error.suppressed)
            assertEquals(listOf("execute", "reset"), script.events)
        }
    }

    @Test fun readyWaitTerminalFaultDoesNotPoll() {
        val failures = listOf(sense(5, 0x20, 0), sense(6, 0x28, 0), sense(4, 0, 0)) +
            listOf(ScsiFault.REMOVED, ScsiFault.TRANSPORT, ScsiFault.PROTOCOL, ScsiFault.COMMAND,
                ScsiFault.UNKNOWN, ScsiFault.DEADLINE, ScsiFault.CANCELLED).map { ScsiException("terminal", fault = it) }
        for (marker in failures) {
            var now = 0L
            val script = Script(marker, null)
            val error = fails(ScsiException::class.java) {
                Drive(script, { now }, { now += it * 1_000_000L }).waitReady(3)
            }
            assertSame(marker, error.cause)
            assertEquals(listOf("execute"), script.events)
        }
    }

    @Test fun readyWaitInitiallyInterruptedDoesNotIssueTur() {
        val script = Script(null)
        Thread.currentThread().interrupt()
        try {
            val error = fails(ScsiException::class.java) { Drive(script).waitReady(3) }
            assertEquals(ScsiFault.CANCELLED, error.fault)
            assertTrue(script.events.isEmpty())
        } finally { Thread.interrupted() }
    }

    @Test fun shortDataMessageCannotTurnUnknownFailureIntoRecovery() {
        val marker = ScsiException("READ CD 数据不完整: fabricated")
        val script = Script(marker, ByteArray(2352))
        val error = fails(ScsiException::class.java) { Drive(script).readCd(0, 1) }
        assertSame(marker, error.cause)
        assertEquals(listOf("execute"), script.events)
    }

    @Test fun resetExhaustionStopsAtExactDeadlineAndRetainsReadCause() {
        var now = 0L
        val marker = ScsiException("phase", 2, null, null, 2, -1)
        val events = mutableListOf<String>()
        val backend = object : ScsiTransport {
            override fun execute(cdb: ByteArray?, out: ByteArray?, length: Int, timeout: Int): ByteArray? {
                events.add("read"); throw marker
            }
            override fun resetRecovery() { events.add("reset"); now = 20_000_000_000L }
            override fun close() {}
        }
        val error = fails(ScsiException::class.java) { Drive(backend, { now }, {}).readCd(0, 1) }
        assertEquals(ScsiFault.DEADLINE, error.fault)
        assertSame(marker, error.cause)
        assertEquals(listOf("read", "reset"), events)
    }

    // Catches using the pre-reset timeout for the next READ CD.
    @Test fun resetElapsedTimeReducesNextReadBudget() {
        var now = 0L
        val timeouts = mutableListOf<Int>()
        var calls = 0
        val backend = object : ScsiTransport {
            override fun execute(cdb: ByteArray?, out: ByteArray?, length: Int, timeout: Int): ByteArray? {
                timeouts.add(timeout)
                if (calls++ == 0) throw ScsiException("phase", 2, null, null, 2, -1)
                return ByteArray(2352)
            }
            override fun resetRecovery() { now += 4_000_000_000L }
            override fun close() {}
        }
        val clock: () -> Long = { now }
        val pause: (Long) -> Unit = { now += it * 1_000_000L }
        val constructor = Drive::class.java.constructors.firstOrNull { it.parameterCount == 3 }
        val drive = if (constructor == null) Drive(backend) else constructor.newInstance(backend, clock, pause) as Drive
        assertEquals(2352, drive.readCd(0, 1).size)
        assertEquals(listOf(20000, 16000), timeouts)
    }

    // Catches continuing USB I/O after cancellation arrives during reset.
    @Test fun cancellationDuringResetStopsBeforeRetry() {
        val events = mutableListOf<String>()
        val failure = ScsiException("phase", 2, null, null, 2, -1)
        val backend = object : ScsiTransport {
            override fun execute(cdb: ByteArray?, out: ByteArray?, length: Int, timeout: Int): ByteArray? {
                events.add("read")
                if (events.size == 1) throw failure
                return ByteArray(2352)
            }
            override fun resetRecovery() { events.add("reset"); Thread.currentThread().interrupt() }
            override fun close() {}
        }
        try {
            val error = fails(ScsiException::class.java) { Drive(backend).readCd(0, 1) }
            assertSame(failure, error.cause)
            assertTrue(Thread.currentThread().isInterrupted)
            assertEquals(listOf("read", "reset"), events)
        } finally { Thread.interrupted() }
    }

    @Test fun readyWaitStopsAtExactMonotonicBoundaryWithoutExtraCommand() {
        var now = 0L
        val marker = sense(2, 4, 1)
        val timeouts = mutableListOf<Int>()
        val backend = object : ScsiTransport {
            override fun execute(cdb: ByteArray?, out: ByteArray?, length: Int, timeout: Int): ByteArray? {
                timeouts.add(timeout); now += 900_000_000L; throw marker
            }
            override fun resetRecovery() { fail("Ready wait must not reset") }
            override fun close() {}
        }
        val error = fails(ScsiException::class.java) { Drive(backend, { now }, { now += it * 1_000_000L }).waitReady(1) }
        assertSame(marker, error.cause)
        assertEquals(listOf(1000), timeouts)
        assertEquals(1_000_000_000L, now)
    }

    @Test fun readinessDoesNotStartNewBotTransactionWithOneMillisecondLeft() {
        var now = 0L
        val budgets = mutableListOf<Int>()
        val notReady = ScsiException("becoming ready", 1, byteArrayOf(0x72, 2, 4, 1, 0, 0, 0, 0))
        val backend = object : ScsiTransport {
            override fun execute(cdb: ByteArray?, dataOut: ByteArray?, dataInLen: Int, timeoutMs: Int): ByteArray? {
                budgets.add(timeoutMs)
                if (budgets.size > 1) throw ScsiException("incomplete BOT status", fault = ScsiFault.DEADLINE)
                throw notReady
            }
            override fun resetRecovery() { fail("Completed NOT READY command needs no reset") }
            override fun close() {}
        }
        val failure = fails(ScsiException::class.java) {
            Drive(backend, { now }, { now = 2_999_000_000L }).waitReady(3)
        }
        assertEquals(listOf(3000), budgets)
        assertSame(notReady, failure.cause)
    }
    @Test fun inquiryExactCdbAndAsciiTrimNotUnicodeTrim() {
        val b = ByteArray(96); b.fill(32, 8, 24); b[8] = 0; b[9] = 31; b[10] = 'V'.code.toByte(); b[11] = 127; b[16] = 'P'.code.toByte(); b[17] = 9
        val s = Script(b); assertEquals("V\u007f P", Drive(s).inquiry()); s.command(0, 96, 5000, 0x12, 0, 0, 0, 96, 0)
    }
    @Test fun inquiryNullAndShortDoNotRetry() {
        for (b in arrayOf(null, ByteArray(35))) {
            val s = Script(b); assertEquals("INQUIRY 响应过短", fails(ScsiException::class.java) { Drive(s).inquiry() }.message); assertEquals(1, s.commands.size)
        }
    }
    @Test fun simpleCommandsExactCdbAndCloseForwarding() {
        val s = Script(null, null, null, null); val d = Drive(s)
        d.spinUp(); d.preventMediaRemoval(true); d.preventMediaRemoval(false); d.eject(); d.close()
        s.command(0, 0, 5000, 0x1b, 0, 0, 0, 1, 0); s.command(1, 0, 5000, 0x1e, 0, 0, 0, 1, 0)
        s.command(2, 0, 5000, 0x1e, 0, 0, 0, 0, 0); s.command(3, 0, 5000, 0x1b, 0, 0, 0, 2, 0); assertEquals("close", s.events[4])
    }
    @Test fun ejectUnlockThenRetryAndUnlockFailureWins() {
        val bad = ScsiException("eject"); val unlock = ScsiException("unlock")
        var s = Script(bad, null, null); Drive(s).eject()
        s.command(0, 0, 5000, 27, 0, 0, 0, 2, 0); s.command(1, 0, 5000, 30, 0, 0, 0, 0, 0); s.command(2, 0, 5000, 27, 0, 0, 0, 2, 0)
        s = Script(bad, unlock); val f = s; val e = fails(ScsiException::class.java) { Drive(f).eject() }
        assertSame(unlock, e.cause); assertEquals(unlock.fault, e.fault); assertEquals(2, s.commands.size)
        assertArrayEquals(arrayOf<Throwable>(bad), e.suppressed)
    }
    @Test fun unitAttentionRetriesFourWithoutResetAndPreservesSenseCause() {
        val ua = sense(6, 0x29, 0x80); val s = Script(ua, ua, ua, ua)
        val drive = Drive(s, { 0L }, {})
        val e = fails(ScsiException::class.java) { drive.beforeSnapshotInstalled { drive.spinUp() } }
        assertEquals(4, s.commands.size); assertEquals(listOf("execute", "execute", "execute", "execute"), s.events)
        assertSame(ua, e.cause); assertSame(ua.sense, e.sense); assertEquals(2, e.status)
        assertEquals("START STOP UNIT 失败: status=2 senseKey=0x06 ASC=0x29 ASCQ=0x80（设备刚复位/上电，请重试）", e.message)
    }
    @Test fun unitAttentionCanSucceedOnFourthAttempt() {
        val s = Script(sense(6, 40, 0), sense(6, 40, 0), sense(6, 40, 0), null)
        val drive = Drive(s, { 0L }, {}); drive.beforeSnapshotInstalled { drive.spinUp() }; assertEquals(4, s.commands.size)
    }
    @Test fun onlyUnitAttentionRetriesAndSenseHintsAreExact() {
        val keys = intArrayOf(2, 2, 5, 3); val asc = intArrayOf(58, 4, 32, 17)
        val hints = arrayOf("（仓内无盘）", "（正在就绪）", "（非法请求）", "")
        for (i in 0 until 4) {
            val cause = sense(keys[i], asc[i], 1); val s = Script(cause); val e = fails(ScsiException::class.java) { Drive(s).spinUp() }
            assertEquals(1, s.commands.size); assertSame(cause, e.cause); assertTrue(e.message!!.endsWith("ASCQ=0x01" + hints[i]))
        }
        val cause = ScsiException(null); val s = Script(cause)
        assertEquals("START STOP UNIT 失败: status=-1 null", fails(ScsiException::class.java) { Drive(s).spinUp() }.message)
    }
    @Test fun readTocExactCdbNullAndParserFailureNotRetried() {
        val b = byteArrayOf(0, 18, 1, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 170.toByte(), 0, 0, 0, 1, 0)
        val s = Script(b); assertEquals(256, Drive(s).readToc().leadOutLba); s.command(0, 804, 10000, 67, 0, 0, 0, 0, 0, 0, 3, 36, 0)
        val n = Script(null); assertEquals("READ TOC 无数据", fails(ScsiException::class.java) { Drive(n).readToc() }.message)
        val shortS = Script(ByteArray(3)); fails(IllegalArgumentException::class.java) { Drive(shortS).readToc() }; assertEquals(1, shortS.commands.size)
    }
    // Catches losing LBA bits 31..24 when composing READ CD.
    @Test fun unclassifiedTransportFailureCannotTriggerBlindReset() {
        val failure = ScsiException("transport failed")
        val script = Script(failure, ByteArray(2352))
        val error = fails(ScsiException::class.java) { Drive(script).readCd(0, 1) }
        assertSame(failure, error.cause)
        assertEquals(listOf("execute"), script.events)
    }

    @Test fun readyWaitIsBoundedWithoutUsbReset() {
        val script = Script(sense(2, 4, 1), ByteArray(2352))
        assertEquals(2352, Drive(script).readCd(0, 1).size)
        assertEquals(listOf("execute", "execute"), script.events)
        assertTrue("Retry must receive remaining deadline", script.timeouts[1] < script.timeouts[0])
    }

    @Test fun rejectedSpeedCannotWrapIntoUsbCommand() {
        val script = Script(null, null, null, null)
        val drive = Drive(script)
        for (value in intArrayOf(-1, Int.MIN_VALUE, Int.MAX_VALUE, 372)) {
            fails(IllegalArgumentException::class.java) { drive.setSpeedX(value) }
        }
        assertTrue(script.events.isEmpty())
    }

    @Test fun singleReadEncodesCountAndNeverRetriesFailure() {
        val entry = Drive::class.java.methods.firstOrNull {
            it.name == "readCdOnce" && it.parameterTypes.contentEquals(arrayOf(
                Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType))
        }
        assertNotNull("Explicit single-read entry is required", entry)
        val payload = ByteArray(256 * 2352)
        val success = Script(payload)
        assertSame(payload, entry!!.invoke(Drive(success), 0x12345678, 256, 1234))
        success.command(0, 602112, 1234, 0xbe, 4, 0x12, 0x34, 0x56, 0x78, 0, 1, 0, 0x10, 0, 0)
        val failure = ScsiException("failed")
        val script = Script(failure, payload)
        try {
            entry.invoke(Drive(script), 1, 256, 1234)
            fail("Single read must propagate failure")
        } catch (error: java.lang.reflect.InvocationTargetException) {
            assertSame(failure, error.cause)
        }
        assertEquals(listOf("execute"), script.events)
    }

    @Test fun illegalRequestReadDoesNotRetryOrReset() {
        val refusal = sense(5, 0x20, 0)
        val script = Script(refusal, ByteArray(2352))
        val error = fails(ScsiException::class.java) { Drive(script).readCd(0, 1) }
        assertSame(refusal, error.cause)
        assertEquals(listOf("execute"), script.events)
        assertFalse(error.message!!.contains("硬件错误"))
    }

    @Test fun absentMediaReadDoesNotRetryOrReset() {
        val absent = sense(2, 0x3a, 0)
        val script = Script(absent, ByteArray(2352))
        val error = fails(ScsiException::class.java) { Drive(script).readCd(0, 1) }
        assertSame(absent, error.cause)
        assertEquals(listOf("execute"), script.events)
    }

    @Test fun changedMediaReadDoesNotReuseOldRequest() {
        val changed = sense(6, 0x28, 0)
        val script = Script(changed, ByteArray(2352))
        fails(ScsiException::class.java) { Drive(script).readCd(0, 1) }
        assertEquals(listOf("execute"), script.events)
    }

    @Test fun mediumErrorRecoveryRereadsWithoutUsbReset() {
        val payload = ByteArray(2352)
        val script = Script(sense(3, 0x11, 0), payload)
        assertSame(payload, Drive(script).readCd(0, 1))
        assertEquals(listOf("execute", "execute"), script.events)
    }

    @Test fun readCdEncodesAllFourLbaBytes() {
        val payload = ByteArray(2352)
        val transport = Script(payload)

        assertSame(payload, Drive(transport).readCd(0x12345678, 1))

        transport.command(0, 2352, 20000,
            0xbe, 0x04, 0x12, 0x34, 0x56, 0x78, 0, 0, 1, 0x10, 0, 0)
    }

    @Test fun readCdUsesFullLbaAndSectorBoundaries() {
        val lbas = intArrayOf(0, 0x123456, 0x12345678, Int.MAX_VALUE)
        val low = arrayOf(intArrayOf(0, 0, 0), intArrayOf(18, 52, 86), intArrayOf(52, 86, 120), intArrayOf(255, 255, 255))
        for (i in lbas.indices) for (sectors in intArrayOf(1, 255)) {
            val data = ByteArray(if (sectors == 1) 2352 else 599760); val s = Script(data)
            assertSame(data, Drive(s).readCd(lbas[i], sectors))
            val high = intArrayOf(0, 0, 0x12, 0x7f)
            s.command(0, data.size, 20000, 190, 4, high[i], low[i][0], low[i][1], low[i][2], 0, 0, sectors, 16, 0, 0)
        }
    }
    @Test fun readCdRejectsSignedAndSectorBoundsBeforeTransport() {
        val s = Script(); val d = Drive(s)
        assertEquals("lba < 0: -1", fails(IllegalArgumentException::class.java) { d.readCd(-1, 0) }.message)
        for (n in intArrayOf(Int.MIN_VALUE, -1, 0, 256, Int.MAX_VALUE))
            assertEquals("sectors 超出范围: $n", fails(IllegalArgumentException::class.java) { d.readCd(0, n) }.message)
        assertTrue(s.events.isEmpty())
    }
    @Test fun readCdNullShortAndLongRetryWithoutProtocolReset() {
        val s = Script(null, ByteArray(2351), ByteArray(2353), ByteArray(2352))
        val result = Drive(s).readCd(1, 1); assertEquals(2352, result.size)
        assertEquals(listOf("execute", "execute", "execute", "execute"), s.events)
        for (i in 0 until 4) s.command(i, 2352, 20000, 190, 4, 0, 0, 0, 1, 0, 0, 1, 16, 0, 0)
    }
    @Test fun readCdNoMediaEnrichesOriginalWithoutRetry() {
        val last = sense(2, 58, 0); val s = Script(last)
        val e = fails(ScsiException::class.java) { Drive(s).readCd(0, 1) }
        assertSame(last, e.cause); assertSame(last.sense, e.sense); assertEquals(1, s.events.size)
        assertEquals("READ CD 失败: status=2 senseKey=0x02 ASC=0x3A ASCQ=0x00（仓内无盘）", e.message)
    }
    @Test fun readCdIncompleteExhaustionUsesLastLength() {
        val s = Script(null, ByteArray(1), ByteArray(2353), null); val e = fails(ScsiException::class.java) { Drive(s).readCd(0, 1) }
        assertEquals("READ CD 失败: status=-1 READ CD 数据不完整: 0/2352", e.message)
        assertEquals("READ CD 数据不完整: 0/2352", e.cause!!.message)
    }
    @Test fun recoveryFailureKeepsCauseSuppressedAndStopsBeforeExecute() {
        val read = ScsiException("read", 2, null, null, 2, -1); val reset = ScsiException("reset"); val s = Script(read); s.resetFailure = reset
        val e = fails(ScsiException::class.java) { Drive(s).readCd(0, 1) }
        assertEquals("USB_RECOVERY_FAILED after=read", e.message); assertSame(reset, e.cause)
        assertArrayEquals(arrayOf<Throwable>(read), e.suppressed); assertEquals(listOf("execute", "reset"), s.events)
        val n = Script(null, null, null, null); n.resetFailure = reset
        val ne = fails(ScsiException::class.java) { Drive(n).readCd(0, 1) }
        assertEquals(ScsiFault.SHORT_DATA, ne.fault)
        assertFalse(n.events.contains("reset"))
    }
    @Test fun currentPositionUnsignedTrackSignedLbaAndExactCdb() {
        val b = ByteArray(11); b[5] = 255.toByte(); b[7] = 128.toByte(); b[8] = 18; b[9] = 52; b[10] = 86
        val s = Script(b); assertArrayEquals(intArrayOf(255, 0x80123456.toInt()), Drive(s).currentPosition())
        s.command(0, 16, 5000, 66, 0, 64, 1, 0, 0, 0, 0, 16, 0)
    }
    @Test fun currentPositionReturnsNullForMissingShortAndScsiFailure() {
        for (reply in arrayOf(null, ByteArray(10), sense(5, 32, 0))) {
            val s = Script(reply); assertNull(Drive(s).currentPosition()); assertEquals(1, s.commands.size)
        }
        val s = Script(sense(6, 40, 0), sense(6, 40, 0), sense(6, 40, 0), sense(6, 40, 0))
        assertNull(Drive(s).currentPosition()); assertEquals(1, s.commands.size)
    }
    @Test fun validSpeedEncodingAndSwallowsOnlyScsi() {
        val x = intArrayOf(0, 1, 8)
        val bytes = arrayOf(intArrayOf(255, 255), intArrayOf(0, 176), intArrayOf(5, 131))
        for (i in x.indices) {
            val s = Script(sense(5, 0x20, 0)); Drive(s).setSpeedX(x[i])
            s.command(0, 0, 5000, 187, 0, bytes[i][0], bytes[i][1], 0, 0, 0, 0, 0, 0, 0, 0); assertEquals(1, s.commands.size)
        }
        val runtime = RuntimeException("runtime"); val s = Script(runtime)
        assertSame(runtime, fails(RuntimeException::class.java) { Drive(s).setSpeedX(8) })
    }
    @Test fun waitReadyAttemptsOnceEvenExpiredAndNoDiscImmediately() {
        val ok = Script(null); Drive(ok).waitReady(-1); ok.command(0, 0, 5000, 0, 0, 0, 0, 0, 0)
        val disc = sense(2, 58, 0); val s = Script(disc)
        assertSame(disc, fails(ScsiException::class.java) { Drive(s).waitReady(100) }.cause); assertEquals(1, s.commands.size)
        val ua = Script(sense(6, 40, 0)); fails(ScsiException::class.java) { Drive(ua).waitReady(0) }; assertEquals(1, ua.commands.size)
    }
    @Test fun waitReadyInterruptedSleepRestoresFlagAndOriginalCause() {
        val cause = sense(2, 4, 0); val s = Script(cause)
        try {
            val e = fails(ScsiException::class.java) {
                Drive(s, { 0L }, { throw InterruptedException("cancel during ready pause") }).waitReady(100)
            }
            assertEquals(ScsiFault.CANCELLED, e.fault)
            assertSame(cause, e.cause); assertTrue(Thread.currentThread().isInterrupted); assertEquals(1, s.commands.size)
        } finally { Thread.interrupted() }
    }
    @Test fun kotlinSubclassAndReflectedThrowsRemainOpen() {
        assertFalse(Modifier.isFinal(Drive::class.java.modifiers)); assertEquals(2352, Drive.SECTOR_SIZE)
        val names = arrayOf("inquiry", "spinUp", "eject", "preventMediaRemoval", "waitReady", "setSpeedX", "readToc", "readCd")
        val args: Array<Array<Class<*>>> = arrayOf(emptyArray(), emptyArray(), emptyArray(), arrayOf(Boolean::class.javaPrimitiveType!!),
            arrayOf(Int::class.javaPrimitiveType!!), arrayOf(Int::class.javaPrimitiveType!!), emptyArray(), arrayOf(Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!))
        for (i in names.indices) {
            val m = Drive::class.java.getMethod(names[i], *args[i])
            assertFalse(Modifier.isFinal(m.modifiers)); assertArrayEquals(arrayOf(ScsiException::class.java), m.exceptionTypes)
        }
        val d = object : Drive(null) { override fun currentPosition(): IntArray? = null; override fun close() {} }
        assertNull(d.currentPosition()); d.close()
    }
}
