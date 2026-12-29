package io.github.trespssr.vagwine

import io.github.trespssr.vagwine.usb.CoalescerHardwareOps
import io.github.trespssr.vagwine.usb.KlineFastInitCoalescer
import io.github.trespssr.vagwine.usb.MonotonicClock
import io.github.trespssr.vagwine.usb.WriteAttemptResult
import io.github.trespssr.vagwine.usb.WriteOutcome
import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KlineFastInitCoalescerTest {
    private fun ms(value: Long): Long = value * 1_000_000L
    private fun us(value: Long): Long = value * 1_000L

    private class FakeClock(var now: Long = 100_000_000L) : MonotonicClock {
        val sleepTargets = mutableListOf<Long>()
        val sleepSpinThresholds = mutableListOf<Long>()
        val sleepResults = ArrayDeque<Int>()

        override fun nowNs(): Long = now

        override fun sleepUntilNs(targetNs: Long, spinThresholdNs: Long): Int {
            sleepTargets += targetNs
            sleepSpinThresholds += spinThresholdNs
            val forced = sleepResults.removeFirstOrNull()
            if (forced != null) {
                return forced
            }
            if (targetNs > now) {
                now = targetNs
            }
            return 0
        }

        fun advanceNs(deltaNs: Long) {
            now += deltaNs
        }
    }

    private class FakeCoalescerOps(private val clock: FakeClock) : CoalescerHardwareOps {
        var attached = true
        var activityCount = 0
        var rxPurgeInFlight = false
        val events = mutableListOf<String>()
        val breakEvents = mutableListOf<Pair<Long, Boolean>>()
        val purgeTimestamps = mutableListOf<Long>()
        val writtenFrames = mutableListOf<Pair<Long, ByteArray>>()
        val ptyFlushes = mutableListOf<Pair<Boolean, Boolean>>()
        val pendingTxChunks = ArrayDeque<ByteArray>()
        val drainCalls = mutableListOf<Pair<Long, Int>>()

        var breakOnRttNs = 0L
        var breakOffRttNs = 0L
        var purgeRttNs = 0L
        var throwOnBreakOn: Exception? = null
        var throwOnBreakOff: Exception? = null
        var throwOnCompleteRxPurge: Exception? = null
        var writeResultProvider: (ByteArray) -> WriteAttemptResult = { WriteAttemptResult(WriteOutcome.OK) }

        override fun isAttached(): Boolean = attached

        override fun onActivity() {
            activityCount++
            events += "activity"
        }

        override fun setBreak(enabled: Boolean) {
            if (enabled) {
                throwOnBreakOn?.let { throw it }
                clock.advanceNs(breakOnRttNs)
            } else {
                throwOnBreakOff?.let { throw it }
                clock.advanceNs(breakOffRttNs)
            }
            breakEvents += clock.now to enabled
            events += if (enabled) "break_on" else "break_off"
        }

        override fun beginRxPurgeGate() {
            rxPurgeInFlight = true
            events += "begin_rx_gate"
        }

        override fun completeRxPurge() {
            assertTrue("rxPurgeInFlight must be true during completeRxPurge", rxPurgeInFlight)
            throwOnCompleteRxPurge?.let {
                clock.advanceNs(purgeRttNs)
                events += "complete_rx_purge_err"
                throw it
            }
            clock.advanceNs(purgeRttNs)
            purgeTimestamps += clock.now
            events += "complete_rx_purge"
        }

        override fun endRxPurgeGate() {
            rxPurgeInFlight = false
            events += "end_rx_gate"
        }

        override fun flushPtyOnly(flushTx: Boolean, flushRx: Boolean) {
            ptyFlushes += flushTx to flushRx
            events += "flush_pty($flushTx,$flushRx)"
        }

        override fun drainPendingTx(maxBytes: Int): ByteArray {
            drainCalls += clock.now to maxBytes
            if (maxBytes <= 0 || pendingTxChunks.isEmpty()) return ByteArray(0)
            val acc = ByteArray(maxBytes)
            var total = 0
            while (total < maxBytes && pendingTxChunks.isNotEmpty()) {
                val head = pendingTxChunks.removeFirst()
                val remaining = maxBytes - total
                if (head.size <= remaining) {
                    System.arraycopy(head, 0, acc, total, head.size)
                    total += head.size
                } else {
                    System.arraycopy(head, 0, acc, total, remaining)
                    pendingTxChunks.addFirst(head.copyOfRange(remaining, head.size))
                    total += remaining
                }
            }
            return if (total == maxBytes) acc else acc.copyOf(total)
        }

        override fun writeFrame(packet: ByteArray): WriteAttemptResult {
            assertFalse("rxPurgeInFlight must be cleared before writeFrame", rxPurgeInFlight)
            writtenFrames += clock.now to packet.copyOf()
            events += "write(${packet.size})"
            return writeResultProvider(packet)
        }
    }

    @Test
    fun `fast init with purge rx enforces ordering t0 anchor echo drain and single non-debug timing log`() {
        val clock = FakeClock(ms(100))
        val ops = FakeCoalescerOps(clock).apply {
            breakOnRttNs = ms(1) // t0 = tBeforeOn (no half-RTT shift)
            breakOffRttNs = ms(3) // stall pushes tEchoDrain to tBreakOffDone + 4 ms
            purgeRttNs = us(500)
        }
        val logs = mutableListOf<String>()
        val disconnects = mutableListOf<String>()
        val coalescer = KlineFastInitCoalescer(
            ops = ops,
            clock = clock,
            usbDebug = false,
            onLog = { logs += it },
            onUnexpectedDisconnect = { disconnects += it },
        )

        assertTrue(coalescer.onBreak(enabled = true, currentBaud = 10_400))
        assertEquals(1, ops.activityCount)
        assertTrue(ops.breakEvents.isEmpty())
        assertEquals(ms(175), coalescer.nextTimerDeadlineNs())

        clock.advanceNs(ms(25))
        assertTrue(coalescer.onBreak(enabled = false, currentBaud = 10_400))
        assertTrue(ops.breakEvents.isEmpty())
        assertEquals(ms(190), coalescer.nextTimerDeadlineNs())

        clock.advanceNs(ms(1))
        val immediatePurges = mutableListOf<Pair<Boolean, Boolean>>()
        coalescer.onPurge(
            purgeWrite = false,
            purgeRead = true,
            applyImmediatePurge = { pw, pr -> immediatePurges += pw to pr },
        )
        assertTrue(immediatePurges.isEmpty())
        assertEquals(listOf(false to true), ops.ptyFlushes)

        clock.advanceNs(ms(2)) // now = 128 ms
        val frame = byteArrayOf(0x81.toByte(), 0x10, 0xF1.toByte(), 0x81.toByte(), 0x03)
        val res = coalescer.interceptWrite(frame)
        assertEquals(WriteOutcome.OK, res.outcome)
        assertTrue(disconnects.isEmpty())
        assertFalse(ops.rxPurgeInFlight)
        assertTrue(coalescer.isIdle())

        assertEquals(
            listOf(
                "activity",
                "flush_pty(false,true)",
                "begin_rx_gate",
                "break_on",
                "break_off",
                "complete_rx_purge",
                "end_rx_gate",
                "write(5)",
            ),
            ops.events,
        )

        // tBeforeOn = 128.0 ms, tAfterOn = 129.0 ms, t0 = tBeforeOn = 128.0 ms
        val expectedT0 = ms(128)
        val expectedBreakOff = expectedT0 + us(24_950) // 152.95 ms
        val expectedBreakOffDone = expectedBreakOff + ms(3) // 155.95 ms
        val expectedEchoDrain = expectedBreakOffDone + ms(4) // 159.95 ms (> 158.0 ms)
        val expectedDrain = expectedT0 + ms(45) // 173.0 ms
        val expectedTx = expectedT0 + us(49_680) // 177.68 ms
        assertEquals(listOf(expectedBreakOff, expectedEchoDrain, expectedDrain, expectedTx), clock.sleepTargets)
        assertTrue(clock.sleepSpinThresholds.all { it == us(3_500) })
        assertEquals(listOf(expectedDrain to 59), ops.drainCalls)
        assertEquals(listOf(expectedEchoDrain + us(500)), ops.purgeTimestamps)
        assertEquals(1, ops.writtenFrames.size)
        assertEquals(expectedTx, ops.writtenFrames[0].first)
        assertArrayEquals(frame, ops.writtenFrames[0].second)
        assertArrayEquals(frame, res.sentPacket)

        assertEquals(1, logs.size)
        assertTrue(logs[0].contains("breakOnRttUs=1000"))
        assertTrue(logs[0].contains("breakOffRttUs=3000"))
        assertTrue(logs[0].contains("purgeRttUs=500"))
        assertTrue(logs[0].contains("tIniLUs=27950"))
        assertTrue(logs[0].contains("tWupSubmitUs=49680"))
        assertTrue(logs[0].contains("tWupDoneUs=49680"))
        assertTrue(logs[0].contains("len=5"))
        assertTrue(logs[0].contains("drained=0"))
        assertTrue(logs[0].contains("rxPurge=true"))

        // Second Fast Init in non-debug mode suppresses timing log.
        logs.clear()
        assertTrue(coalescer.onBreak(true, 10_400))
        clock.advanceNs(ms(25))
        assertTrue(coalescer.onBreak(false, 10_400))
        assertEquals(WriteOutcome.OK, coalescer.interceptWrite(frame).outcome)
        assertTrue(logs.isEmpty())
    }

    @Test
    fun `fast init anchors t0 at tBeforeOn without half-rtt shift and caps echo drain at t0 plus 45ms`() {
        val clock = FakeClock(ms(200))
        val ops = FakeCoalescerOps(clock).apply {
            breakOnRttNs = ms(6)
            breakOffRttNs = ms(20) // tBreakOffDone = t0 + 44.95 ms -> +4 ms capped to t0 + 45 ms
        }
        val coalescer = KlineFastInitCoalescer(ops = ops, clock = clock, usbDebug = true)

        assertTrue(coalescer.onBreak(true, 10_400))
        clock.advanceNs(ms(25))
        assertTrue(coalescer.onBreak(false, 10_400))
        coalescer.onPurge(purgeWrite = false, purgeRead = true, applyImmediatePurge = { _, _ -> })
        assertEquals(WriteOutcome.OK, coalescer.interceptWrite(byteArrayOf(0x01, 0x02)).outcome)

        // tBeforeOn = 225, tAfterOn = 231, t0 = tBeforeOn = 225
        val expectedT0 = ms(225)
        assertEquals(
            listOf(expectedT0 + us(24_950), expectedT0 + ms(45), expectedT0 + ms(45), expectedT0 + us(49_680)),
            clock.sleepTargets,
        )
        assertTrue(clock.sleepSpinThresholds.all { it == us(3_500) })
    }

    @Test
    fun `fast init without purge rx skips purge gate completely`() {
        val clock = FakeClock(ms(50))
        val ops = FakeCoalescerOps(clock)
        val coalescer = KlineFastInitCoalescer(ops = ops, clock = clock)

        assertTrue(coalescer.onBreak(true, 10_400))
        clock.advanceNs(ms(25))
        assertTrue(coalescer.onBreak(false, 10_400))
        val res = coalescer.interceptWrite(byteArrayOf(0x81.toByte()))
        assertEquals(WriteOutcome.OK, res.outcome)
        assertArrayEquals(byteArrayOf(0x81.toByte()), res.sentPacket)

        assertEquals(listOf("activity", "break_on", "break_off", "write(1)"), ops.events)
        assertEquals(listOf(ms(75) + us(24_950), ms(75) + ms(45), ms(75) + us(49_680)), clock.sleepTargets)
        assertEquals(listOf(ms(75) + ms(45) to 63), ops.drainCalls)
    }

    @Test
    fun `exception safety covers break purge unsupported timeout and fatal write failures`() {
        // 1. setBreak(true) IOException clears rxPurgeInFlight and sends no frame.
        run {
            val clock = FakeClock(ms(10))
            val ops = FakeCoalescerOps(clock).apply { throwOnBreakOn = IOException("ep0 fail") }
            val disconnects = mutableListOf<String>()
            val c = KlineFastInitCoalescer(ops, clock, onUnexpectedDisconnect = { disconnects += it })
            c.onBreak(true, 10_400)
            clock.advanceNs(ms(25))
            c.onBreak(false, 10_400)
            c.onPurge(false, true, { _, _ -> })
            assertEquals(WriteOutcome.ABORTED, c.interceptWrite(byteArrayOf(1)).outcome)
            assertFalse(ops.rxPurgeInFlight)
            assertTrue(ops.breakEvents.isEmpty())
            assertTrue(ops.writtenFrames.isEmpty())
            assertTrue(disconnects.isEmpty())
        }

        // 2. Double -EINTR before BREAK=OFF releases break safely without sending frame.
        run {
            val clock = FakeClock(ms(10))
            clock.sleepResults.addAll(listOf(-4, -4))
            val ops = FakeCoalescerOps(clock)
            val c = KlineFastInitCoalescer(ops, clock)
            c.onBreak(true, 10_400)
            clock.advanceNs(ms(25))
            c.onBreak(false, 10_400)
            c.onPurge(false, true, { _, _ -> })
            assertEquals(WriteOutcome.ABORTED, c.interceptWrite(byteArrayOf(1)).outcome)
            assertFalse(ops.rxPurgeInFlight)
            assertEquals(listOf(true, false), ops.breakEvents.map { it.second })
            assertTrue(ops.writtenFrames.isEmpty())
        }

        // 3. Single -EINTR retries once and succeeds.
        run {
            val clock = FakeClock(ms(10))
            clock.sleepResults.add(-4)
            val ops = FakeCoalescerOps(clock)
            val c = KlineFastInitCoalescer(ops, clock)
            c.onBreak(true, 10_400)
            clock.advanceNs(ms(25))
            c.onBreak(false, 10_400)
            assertEquals(WriteOutcome.OK, c.interceptWrite(byteArrayOf(1)).outcome)
            assertEquals(1, ops.writtenFrames.size)
        }

        // 4. setBreak(false) IOException clears rxPurgeInFlight, avoids duplicate BREAK=OFF, skips write.
        run {
            val clock = FakeClock(ms(10))
            val ops = FakeCoalescerOps(clock).apply { throwOnBreakOff = IOException("break off fail") }
            val disconnects = mutableListOf<String>()
            val c = KlineFastInitCoalescer(ops, clock, onUnexpectedDisconnect = { disconnects += it })
            c.onBreak(true, 10_400)
            clock.advanceNs(ms(25))
            c.onBreak(false, 10_400)
            c.onPurge(false, true, { _, _ -> })
            assertEquals(WriteOutcome.ABORTED, c.interceptWrite(byteArrayOf(1)).outcome)
            assertFalse(ops.rxPurgeInFlight)
            assertEquals(listOf(true), ops.breakEvents.map { it.second })
            assertTrue(ops.writtenFrames.isEmpty())
            assertTrue(disconnects.isEmpty())
        }

        // 5. completeRxPurge IOException clears rxPurgeInFlight and sends no frame.
        run {
            val clock = FakeClock(ms(10))
            val ops = FakeCoalescerOps(clock).apply { throwOnCompleteRxPurge = IOException("purge fail") }
            val disconnects = mutableListOf<String>()
            val c = KlineFastInitCoalescer(ops, clock, onUnexpectedDisconnect = { disconnects += it })
            c.onBreak(true, 10_400)
            clock.advanceNs(ms(25))
            c.onBreak(false, 10_400)
            c.onPurge(false, true, { _, _ -> })
            assertEquals(WriteOutcome.ABORTED, c.interceptWrite(byteArrayOf(1)).outcome)
            assertFalse(ops.rxPurgeInFlight)
            assertTrue(ops.writtenFrames.isEmpty())
            assertTrue(disconnects.isEmpty())
        }

        // 6. completeRxPurge UnsupportedOperationException still clears gate and sends frame.
        run {
            val clock = FakeClock(ms(10))
            val ops = FakeCoalescerOps(clock).apply {
                throwOnCompleteRxPurge = UnsupportedOperationException("no hw purge")
            }
            val c = KlineFastInitCoalescer(ops, clock)
            c.onBreak(true, 10_400)
            clock.advanceNs(ms(25))
            c.onBreak(false, 10_400)
            c.onPurge(false, true, { _, _ -> })
            assertEquals(WriteOutcome.OK, c.interceptWrite(byteArrayOf(1, 2, 3)).outcome)
            assertFalse(ops.rxPurgeInFlight)
            assertEquals(1, ops.writtenFrames.size)
        }

        // 7. writeFrame TIMEOUT never triggers onUnexpectedDisconnect and never retries.
        run {
            val clock = FakeClock(ms(10))
            val ops = FakeCoalescerOps(clock).apply {
                writeResultProvider = { WriteAttemptResult(WriteOutcome.TIMEOUT, "timeout") }
            }
            val logs = mutableListOf<String>()
            val disconnects = mutableListOf<String>()
            val c = KlineFastInitCoalescer(
                ops,
                clock,
                onLog = { logs += it },
                onUnexpectedDisconnect = { disconnects += it },
            )
            c.onBreak(true, 10_400)
            clock.advanceNs(ms(25))
            c.onBreak(false, 10_400)
            assertEquals(WriteOutcome.TIMEOUT, c.interceptWrite(byteArrayOf(1)).outcome)
            assertEquals(1, ops.writtenFrames.size)
            assertTrue(disconnects.isEmpty())
            assertTrue(logs.any { it.contains("timeout") })
        }

        // 8. writeFrame FAILED triggers onUnexpectedDisconnect once and never retries.
        run {
            val clock = FakeClock(ms(10))
            val ops = FakeCoalescerOps(clock).apply {
                writeResultProvider = { WriteAttemptResult(WriteOutcome.FAILED, "write io error") }
            }
            val logs = mutableListOf<String>()
            val disconnects = mutableListOf<String>()
            val c = KlineFastInitCoalescer(
                ops,
                clock,
                onLog = { logs += it },
                onUnexpectedDisconnect = { disconnects += it },
            )
            c.onBreak(true, 10_400)
            clock.advanceNs(ms(25))
            c.onBreak(false, 10_400)
            assertEquals(WriteOutcome.FAILED, c.interceptWrite(byteArrayOf(1)).outcome)
            assertEquals(1, ops.writtenFrames.size)
            assertEquals(listOf("write io error"), disconnects)
            assertTrue(logs.any { it.contains("write io error") })
        }
    }

    @Test
    fun `5-baud slow init shifts break off to preserve pulse width and handles overlaps`() {
        // Basic 200 ms pulse with 3 ms promotion jitter (shift = 78 ms).
        run {
            val clock = FakeClock(ms(100))
            val ops = FakeCoalescerOps(clock)
            val c = KlineFastInitCoalescer(ops, clock)

            assertTrue(c.onBreak(true, 10_400))
            clock.advanceNs(ms(74))
            assertFalse(c.stepTimer())
            assertTrue(ops.breakEvents.isEmpty())

            clock.advanceNs(ms(4)) // 178 ms (3 ms late)
            assertTrue(c.stepTimer())
            assertEquals(listOf(ms(178) to true), ops.breakEvents)
            assertNull(c.nextTimerDeadlineNs())

            clock.advanceNs(ms(122)) // 300 ms (200 ms after logical start)
            assertTrue(c.onBreak(false, 10_400))
            assertEquals(ms(378), c.nextTimerDeadlineNs())
            assertEquals(1, ops.breakEvents.size)

            // Early spin lead fires only when allowed.
            clock.advanceNs(ms(77)) // 377 ms (1 ms before dueAtNs)
            assertFalse(c.stepTimer(allowEarlySpinForPendingOff = false))
            assertTrue(c.stepTimer(allowEarlySpinForPendingOff = true))
            assertEquals(listOf(ms(178) to true, ms(378) to false), ops.breakEvents)
            assertEquals(ms(200), ops.breakEvents[1].first - ops.breakEvents[0].first)
        }

        // Jitter > 85 ms clamps shiftNs to 85 ms.
        run {
            val clock = FakeClock(ms(100))
            val ops = FakeCoalescerOps(clock)
            val c = KlineFastInitCoalescer(ops, clock)
            c.onBreak(true, 10_400)
            clock.advanceNs(ms(105))
            assertTrue(c.stepTimer())
            clock.advanceNs(ms(95)) // 300 ms
            c.onBreak(false, 10_400)
            assertEquals(ms(385), c.nextTimerDeadlineNs())
        }

        // Overlapping writeFrame during PENDING_SHIFTED_BREAK_OFF flushes BREAK=OFF at dueAtNs first.
        run {
            val clock = FakeClock(ms(0))
            val ops = FakeCoalescerOps(clock)
            val c = KlineFastInitCoalescer(ops, clock)
            c.onBreak(true, 10_400)
            clock.advanceNs(ms(75))
            c.stepTimer()
            clock.advanceNs(ms(125)) // 200 ms
            c.onBreak(false, 10_400) // dueAtNs = 275 ms
            clock.advanceNs(ms(10)) // 210 ms
            assertEquals(WriteOutcome.OK, c.interceptWrite(byteArrayOf(0x33)).outcome)
            assertEquals(listOf("activity", "break_on", "break_off", "write(1)"), ops.events)
            assertEquals(ms(275), ops.breakEvents[1].first)
            assertEquals(ms(275), ops.writtenFrames[0].first)
        }

        // Overlapping second BREAK=ON measures new 75 ms deadline from t_on2 (after dueAtNs), not old dueAtNs.
        run {
            val clock = FakeClock(ms(0))
            val ops = FakeCoalescerOps(clock).apply { breakOffRttNs = ms(2) }
            val c = KlineFastInitCoalescer(ops, clock)
            c.onBreak(true, 10_400)
            clock.advanceNs(ms(75))
            c.stepTimer()
            clock.advanceNs(ms(125)) // 200 ms
            c.onBreak(false, 10_400) // dueAtNs = 275 ms
            clock.advanceNs(ms(15)) // 215 ms
            assertTrue(c.onBreak(true, 10_400))
            assertEquals(ms(277), ops.breakEvents[1].first) // BREAK=OFF finished at 277 ms
            assertEquals(ms(352), c.nextTimerDeadlineNs()) // 277 + 75 ms
        }

        // Overlapping OP_PURGE(RX) flushes pending BREAK=OFF first; TX-only purge runs immediately.
        run {
            val clock = FakeClock(ms(0))
            val ops = FakeCoalescerOps(clock)
            val c = KlineFastInitCoalescer(ops, clock)
            val purges = mutableListOf<String>()
            c.onBreak(true, 10_400)
            clock.advanceNs(ms(75))
            c.stepTimer()
            clock.advanceNs(ms(125))
            c.onBreak(false, 10_400) // dueAtNs = 275 ms

            clock.advanceNs(ms(5)) // 205 ms
            c.onPurge(purgeWrite = true, purgeRead = false, applyImmediatePurge = { pw, pr ->
                purges += "t=${clock.now}:$pw,$pr"
            })
            assertEquals(1, ops.breakEvents.size)
            assertEquals(listOf("t=${ms(205)}:true,false"), purges)

            clock.advanceNs(ms(5)) // 210 ms
            c.onPurge(purgeWrite = false, purgeRead = true, applyImmediatePurge = { pw, pr ->
                purges += "t=${clock.now}:$pw,$pr"
            })
            assertEquals(ms(275), ops.breakEvents[1].first)
            assertEquals(listOf("t=${ms(205)}:true,false", "t=${ms(275)}:false,true"), purges)
        }
    }

    @Test
    fun `short break preserves duration and awaiting frame timeout runs standalone break with rx purge`() {
        // Short 4 ms break uses 4 ms, not 24.95 ms, and does not drain pending TX.
        run {
            val clock = FakeClock(ms(100))
            val ops = FakeCoalescerOps(clock)
            ops.pendingTxChunks.addLast(byteArrayOf(0x59, 0xF1.toByte()))
            val c = KlineFastInitCoalescer(ops, clock)
            c.onBreak(true, 10_400)
            clock.advanceNs(ms(4))
            c.onBreak(false, 10_400)
            val res = c.interceptWrite(byteArrayOf(0xAA.toByte()))
            assertEquals(WriteOutcome.OK, res.outcome)
            assertArrayEquals(byteArrayOf(0xAA.toByte()), res.sentPacket)
            assertEquals(ms(4), ops.breakEvents[1].first - ops.breakEvents[0].first)
            assertTrue(ops.drainCalls.isEmpty())
            assertEquals(1, ops.pendingTxChunks.size)
        }

        // Sub-1ms break clamps to 1 ms.
        run {
            val clock = FakeClock(ms(100))
            val ops = FakeCoalescerOps(clock)
            val c = KlineFastInitCoalescer(ops, clock)
            c.onBreak(true, 10_400)
            clock.advanceNs(us(200))
            c.onBreak(false, 10_400)
            clock.advanceNs(ms(65))
            assertTrue(c.stepTimer())
            assertEquals(ms(1), ops.breakEvents[1].first - ops.breakEvents[0].first)
        }

        // 65 ms AWAITING_FRAME expiry emits standalone break-only + deferred RX purge.
        run {
            val clock = FakeClock(ms(100))
            val ops = FakeCoalescerOps(clock)
            val c = KlineFastInitCoalescer(ops, clock)
            c.onBreak(true, 10_400)
            clock.advanceNs(ms(25))
            c.onBreak(false, 10_400)
            c.onPurge(purgeWrite = true, purgeRead = true, applyImmediatePurge = { pw, pr ->
                assertTrue(pw && !pr)
                ops.events += "immediate_tx_purge"
            })
            clock.advanceNs(ms(64))
            assertFalse(c.stepTimer())
            clock.advanceNs(ms(1))
            assertTrue(c.stepTimer())
            assertEquals(
                listOf(
                    "activity",
                    "flush_pty(false,true)",
                    "immediate_tx_purge",
                    "begin_rx_gate",
                    "break_on",
                    "break_off",
                    "complete_rx_purge",
                    "end_rx_gate",
                ),
                ops.events,
            )
            assertTrue(ops.writtenFrames.isEmpty())
            assertFalse(ops.rxPurgeInFlight)
            assertTrue(c.isIdle())
        }
    }

    @Test
    fun `baud gating idempotent edges large frame flush and close cancel cleanly`() {
        // Out-of-range baud & leading BREAK=OFF pass through; 4800 and 10600 coalesce.
        run {
            val clock = FakeClock(ms(10))
            val ops = FakeCoalescerOps(clock)
            val c = KlineFastInitCoalescer(ops, clock)

            assertFalse(c.onBreak(false, 10_400))
            assertFalse(c.onBreak(true, 2_400))
            assertFalse(c.onBreak(true, 4_799))
            assertFalse(c.onBreak(true, 10_601))
            assertFalse(c.onBreak(true, 115_200))
            assertEquals(5, ops.breakEvents.size)

            assertTrue(c.onBreak(true, 4_800))
            val firstDeadline = c.nextTimerDeadlineNs()
            clock.advanceNs(ms(5))
            assertTrue(c.onBreak(true, 4_800)) // idempotent duplicate ON
            assertEquals(firstDeadline, c.nextTimerDeadlineNs())

            clock.advanceNs(ms(15))
            assertTrue(c.onBreak(false, 4_800))
            val awaitingDeadline = c.nextTimerDeadlineNs()
            clock.advanceNs(ms(5))
            assertTrue(c.onBreak(false, 4_800)) // idempotent duplicate OFF
            assertEquals(awaitingDeadline, c.nextTimerDeadlineNs())

            // >64 B frame flushes standalone break-only first, then writes full 65 B frame.
            val largeFrame = ByteArray(65) { it.toByte() }
            assertEquals(WriteOutcome.OK, c.interceptWrite(largeFrame).outcome)
            assertEquals(1, ops.writtenFrames.size)
            assertEquals(65, ops.writtenFrames[0].second.size)
            assertArrayEquals(largeFrame, ops.writtenFrames[0].second)

            // 10600 baud upper boundary also coalesces; duplicate OFF in PENDING_SHIFTED_BREAK_OFF is idempotent.
            assertTrue(c.onBreak(true, 10_600))
            clock.advanceNs(ms(75))
            assertTrue(c.stepTimer())
            assertTrue(c.onBreak(true, 10_600)) // duplicate ON in PASSTHROUGH_LONG_BREAK
            clock.advanceNs(ms(100))
            assertTrue(c.onBreak(false, 10_600))
            val shiftedDeadline = c.nextTimerDeadlineNs()
            clock.advanceNs(ms(5))
            assertTrue(c.onBreak(false, 10_600)) // duplicate OFF in PENDING_SHIFTED_BREAK_OFF
            assertEquals(shiftedDeadline, c.nextTimerDeadlineNs())
        }

        // close() mid-state cancels cleanly with zero USB calls.
        run {
            val clock = FakeClock(ms(10))
            val ops = FakeCoalescerOps(clock)
            val c = KlineFastInitCoalescer(ops, clock)
            c.onBreak(true, 10_400)
            clock.advanceNs(ms(25))
            c.onBreak(false, 10_400)
            c.onPurge(false, true, { _, _ -> })
            assertNotNull(c.nextTimerDeadlineNs())

            c.close()
            assertNull(c.nextTimerDeadlineNs())
            assertTrue(c.isIdle())
            clock.advanceNs(ms(100))
            assertFalse(c.stepTimer())
            assertTrue(ops.breakEvents.isEmpty())
            assertTrue(ops.purgeTimestamps.isEmpty())
            assertEquals(WriteOutcome.ABORTED, c.interceptWrite(byteArrayOf(1)).outcome)
            assertTrue(ops.writtenFrames.isEmpty())
        }
    }

    @Test
    fun `9600 and 4800 baud fast init coalesce and 9600 5-baud slow init preserves multi-pulse edges`() {
        for (baud in listOf(4_800, 9_600)) {
            val clock = FakeClock(ms(100))
            val ops = FakeCoalescerOps(clock)
            val c = KlineFastInitCoalescer(ops, clock)

            assertTrue(c.onBreak(true, baud))
            clock.advanceNs(ms(25))
            assertTrue(c.onBreak(false, baud))
            val frame = byteArrayOf(0x81.toByte(), 0x10, 0xF1.toByte(), 0x81.toByte(), 0x03)
            val res = c.interceptWrite(frame)
            assertEquals(WriteOutcome.OK, res.outcome)
            assertArrayEquals(frame, res.sentPacket)
            assertEquals(
                listOf(ms(125) + us(24_950), ms(125) + ms(45), ms(125) + us(49_680)),
                clock.sleepTargets,
            )
            assertEquals(ms(125) + us(49_680), ops.writtenFrames[0].first)
        }

        // 9600 baud 5-baud Slow Init for 0xC8 (start + 0,0,0 = 800 ms LOW; 1 = 200 ms HIGH; 0,0 = 400 ms LOW; 1,1 + stop HIGH).
        val clock = FakeClock(ms(100))
        val ops = FakeCoalescerOps(clock)
        val c = KlineFastInitCoalescer(ops, clock)

        // Pulse 1: 800 ms LOW, promotion jitter = +2 ms (shift1 = 77 ms).
        assertTrue(c.onBreak(true, 9_600))
        clock.advanceNs(ms(77))
        assertTrue(c.stepTimer())
        clock.advanceNs(ms(723)) // 900 ms
        assertTrue(c.onBreak(false, 9_600))
        assertEquals(ms(977), c.nextTimerDeadlineNs())
        clock.advanceNs(ms(77)) // 977 ms
        assertTrue(c.stepTimer())

        // HIGH gap (200 ms logical) -> Pulse 2: 400 ms LOW, promotion jitter = +1 ms (shift2 = 76 ms).
        clock.advanceNs(ms(123)) // 1100 ms
        assertTrue(c.onBreak(true, 9_600))
        clock.advanceNs(ms(76)) // 1176 ms
        assertTrue(c.stepTimer())
        clock.advanceNs(ms(324)) // 1500 ms
        assertTrue(c.onBreak(false, 9_600))
        assertEquals(ms(1576), c.nextTimerDeadlineNs())
        // Duplicate BREAK=OFF inside PENDING_SHIFTED_BREAK_OFF is absorbed.
        clock.advanceNs(ms(5)) // 1505 ms
        assertTrue(c.onBreak(false, 9_600))
        assertEquals(ms(1576), c.nextTimerDeadlineNs())
        clock.advanceNs(ms(71)) // 1576 ms
        assertTrue(c.stepTimer())
        // Trailing BREAK=OFF in Idle passes through unchanged.
        assertFalse(c.onBreak(false, 9_600))

        assertEquals(
            listOf(
                ms(177) to true,
                ms(977) to false,
                ms(1176) to true,
                ms(1576) to false,
                ms(1576) to false,
            ),
            ops.breakEvents,
        )
        assertEquals(ms(800), ops.breakEvents[1].first - ops.breakEvents[0].first)
        assertEquals(ms(199), ops.breakEvents[2].first - ops.breakEvents[1].first)
        assertEquals(ms(400), ops.breakEvents[3].first - ops.breakEvents[2].first)

        // Overlapping BREAK=ON at 9600 during PENDING_SHIFTED_BREAK_OFF flushes BREAK=OFF first and re-arms from after OFF.
        assertTrue(c.onBreak(true, 9_600))
        clock.advanceNs(ms(75)) // 1651 ms
        assertTrue(c.stepTimer())
        clock.advanceNs(ms(125)) // 1776 ms
        assertTrue(c.onBreak(false, 9_600)) // dueAtNs = 1851 ms
        clock.advanceNs(ms(10)) // 1786 ms
        assertTrue(c.onBreak(true, 9_600))
        assertEquals(ms(1851), ops.breakEvents[6].first)
        assertEquals(false, ops.breakEvents[6].second)
        assertEquals(ms(1926), c.nextTimerDeadlineNs())
    }

    @Test
    fun `pre-tx drain merges split fast init frame enforces max cap and skips short break drain`() {
        // 1. Split TX: [0x81] + buffered [0x59, 0xF1] + [0x81, 0x4C] drained at t0 + 45 ms -> single 5-byte writeFrame.
        run {
            val clock = FakeClock(ms(100))
            val ops = FakeCoalescerOps(clock)
            ops.pendingTxChunks.addLast(byteArrayOf(0x59, 0xF1.toByte()))
            ops.pendingTxChunks.addLast(byteArrayOf(0x81.toByte(), 0x4C))
            val logs = mutableListOf<String>()
            val c = KlineFastInitCoalescer(ops, clock, onLog = { logs += it })

            assertTrue(c.onBreak(true, 10_400))
            clock.advanceNs(ms(25))
            assertTrue(c.onBreak(false, 10_400))
            val res = c.interceptWrite(byteArrayOf(0x81.toByte()))
            val expected = byteArrayOf(0x81.toByte(), 0x59, 0xF1.toByte(), 0x81.toByte(), 0x4C)
            assertEquals(WriteOutcome.OK, res.outcome)
            assertEquals(listOf(ms(125) + ms(45) to 63), ops.drainCalls)
            assertEquals(1, ops.writtenFrames.size)
            assertEquals(ms(125) + us(49_680), ops.writtenFrames[0].first)
            assertArrayEquals(expected, ops.writtenFrames[0].second)
            assertArrayEquals(expected, res.sentPacket)
            assertEquals(1, logs.size)
            assertTrue(logs[0].contains("len=5"))
            assertTrue(logs[0].contains("drained=4"))
        }

        // 2. Cap at maxFastInitFrameBytes (64) leaves excess bytes unread in PTY.
        run {
            val clock = FakeClock(ms(100))
            val ops = FakeCoalescerOps(clock)
            ops.pendingTxChunks.addLast(ByteArray(10) { (100 + it).toByte() })
            val c = KlineFastInitCoalescer(ops, clock)

            assertTrue(c.onBreak(true, 10_400))
            clock.advanceNs(ms(25))
            assertTrue(c.onBreak(false, 10_400))
            val first = ByteArray(60) { it.toByte() }
            val res = c.interceptWrite(first)
            val expected = first + byteArrayOf(100, 101, 102, 103)
            assertEquals(WriteOutcome.OK, res.outcome)
            assertEquals(listOf(ms(125) + ms(45) to 4), ops.drainCalls)
            assertArrayEquals(expected, ops.writtenFrames[0].second)
            assertArrayEquals(expected, res.sentPacket)
            assertEquals(1, ops.pendingTxChunks.size)
            assertArrayEquals(byteArrayOf(104, 105, 106, 107, 108, 109), ops.pendingTxChunks.first())
        }

        // 3. Exact maxFastInitFrameBytes (64) skips drainPendingTx completely.
        run {
            val clock = FakeClock(ms(100))
            val ops = FakeCoalescerOps(clock)
            ops.pendingTxChunks.addLast(byteArrayOf(0x7F))
            val c = KlineFastInitCoalescer(ops, clock)

            assertTrue(c.onBreak(true, 10_400))
            clock.advanceNs(ms(25))
            assertTrue(c.onBreak(false, 10_400))
            val full = ByteArray(64) { it.toByte() }
            val res = c.interceptWrite(full)
            assertEquals(WriteOutcome.OK, res.outcome)
            assertTrue(ops.drainCalls.isEmpty())
            assertArrayEquals(full, ops.writtenFrames[0].second)
            assertArrayEquals(full, res.sentPacket)
            assertEquals(1, ops.pendingTxChunks.size)
        }
    }

    @Test
    fun `t0 anchors at tBeforeOn with 1_4ms breakOnRtt and passes 3_5ms spin threshold`() {
        val clock = FakeClock(ms(100))
        val ops = FakeCoalescerOps(clock).apply {
            breakOnRttNs = us(1_400)
        }
        val logs = mutableListOf<String>()
        val c = KlineFastInitCoalescer(ops, clock, onLog = { logs += it })

        assertTrue(c.onBreak(true, 10_400))
        clock.advanceNs(ms(25))
        assertTrue(c.onBreak(false, 10_400))
        val frame = byteArrayOf(0x81.toByte())
        val res = c.interceptWrite(frame)
        assertEquals(WriteOutcome.OK, res.outcome)
        assertArrayEquals(frame, res.sentPacket)

        // tBeforeOn = 125.0 ms (NOT shifted by breakOnRtt/2 = 0.7 ms).
        assertEquals(
            listOf(ms(125) + us(24_950), ms(125) + ms(45), ms(125) + us(49_680)),
            clock.sleepTargets,
        )
        assertEquals(listOf(us(3_500), us(3_500), us(3_500)), clock.sleepSpinThresholds)
        assertEquals(ms(125) + us(49_680), ops.writtenFrames[0].first)
        assertEquals(1, logs.size)
        assertTrue(logs[0].contains("breakOnRttUs=1400"))
        assertTrue(logs[0].contains("tIniLUs=24950"))
        assertTrue(logs[0].contains("tWupSubmitUs=49680"))
    }

    @Test
    fun `5-baud stop-bit shift preserves exact 200ms stop bit on marker write for 0x33 and 0xC8`() {
        // 0x33 at 10400 (1-bit stop tail = 200 ms HIGH) with +2 ms promotion jitter (shift = 77 ms).
        run {
            val clock = FakeClock(ms(100))
            val ops = FakeCoalescerOps(clock)
            val c = KlineFastInitCoalescer(ops, clock)

            assertTrue(c.onBreak(true, 10_400))
            clock.advanceNs(ms(77))
            assertTrue(c.stepTimer()) // t_on = 177 ms, shift = 77 ms
            clock.advanceNs(ms(1_723)) // 1900 ms (1800 ms logical LOW)
            assertTrue(c.onBreak(false, 10_400)) // dueAtNs = 1977 ms
            clock.advanceNs(ms(77)) // 1977 ms
            assertTrue(c.stepTimer()) // BREAK=OFF at 1977 ms

            // Host writes marker byte 0x55 at unshifted 2100 ms (200 ms after 1900 ms).
            clock.advanceNs(ms(123)) // 2100 ms
            assertEquals(WriteOutcome.OK, c.interceptWrite(byteArrayOf(0x55)).outcome)
            assertEquals(ms(2_177), ops.writtenFrames[0].first)
            assertEquals(ms(200), ops.writtenFrames[0].first - ops.breakEvents[1].first)

            // Shift is one-shot: immediate follow-up write has zero added delay.
            assertEquals(WriteOutcome.OK, c.interceptWrite(byteArrayOf(0x56)).outcome)
            assertEquals(ms(2_177), ops.writtenFrames[1].first)
        }

        // 0xC8 at 9600 (3-bit tail = 600 ms HIGH) with shift1 = 75 ms, shift2 = 76 ms.
        run {
            val clock = FakeClock(ms(100))
            val ops = FakeCoalescerOps(clock)
            val c = KlineFastInitCoalescer(ops, clock)

            // Pulse 1: 800 ms LOW (100..900 logical -> 175..975 wire).
            assertTrue(c.onBreak(true, 9_600))
            clock.advanceNs(ms(75))
            assertTrue(c.stepTimer())
            clock.advanceNs(ms(725)) // 900 ms
            assertTrue(c.onBreak(false, 9_600))
            clock.advanceNs(ms(75)) // 975 ms
            assertTrue(c.stepTimer())

            // Pulse 2: 400 ms LOW (1100..1500 logical -> 1176..1576 wire, shift2 = 76 ms).
            clock.advanceNs(ms(125)) // 1100 ms
            assertTrue(c.onBreak(true, 9_600))
            clock.advanceNs(ms(76)) // 1176 ms
            assertTrue(c.stepTimer())
            clock.advanceNs(ms(324)) // 1500 ms
            assertTrue(c.onBreak(false, 9_600))
            clock.advanceNs(ms(76)) // 1576 ms
            assertTrue(c.stepTimer())

            // Host writes marker byte 0x7F at unshifted 2100 ms (600 ms after 1500 ms).
            clock.advanceNs(ms(524)) // 2100 ms
            assertEquals(WriteOutcome.OK, c.interceptWrite(byteArrayOf(0x7F)).outcome)
            assertEquals(ms(2_176), ops.writtenFrames[0].first)
            assertEquals(ms(600), ops.writtenFrames[0].first - ops.breakEvents[3].first)
        }

        // Window expiry (>= 2000 ms) and onConfigChange clear pending shift.
        run {
            val clock = FakeClock(ms(100))
            val ops = FakeCoalescerOps(clock)
            val c = KlineFastInitCoalescer(ops, clock)

            c.onBreak(true, 10_400)
            clock.advanceNs(ms(75))
            c.stepTimer()
            clock.advanceNs(ms(125)) // 300 ms
            c.onBreak(false, 10_400) // dueAtNs = 375 ms
            clock.advanceNs(ms(75)) // 375 ms
            c.stepTimer()

            clock.advanceNs(ms(2_000)) // 2375 ms (exact window expiry)
            assertEquals(WriteOutcome.OK, c.interceptWrite(byteArrayOf(0x55)).outcome)
            assertEquals(ms(2_375), ops.writtenFrames[0].first)

            c.onBreak(true, 10_400)
            clock.advanceNs(ms(75))
            c.stepTimer()
            clock.advanceNs(ms(125))
            c.onBreak(false, 10_400)
            clock.advanceNs(ms(75))
            c.stepTimer()
            val configTime = clock.now
            c.onConfigChange(applyParams = {})
            clock.advanceNs(ms(100))
            assertEquals(WriteOutcome.OK, c.interceptWrite(byteArrayOf(0x55)).outcome)
            assertEquals(configTime + ms(100), ops.writtenFrames[1].first)
        }
    }

    @Test
    fun `onRxObserved clears post-slow-init shift only after 40ms grace so ECU W4 has zero delay`() {
        // RX within < 40 ms grace (e.g. break-off echo/glitch) preserves the shift.
        run {
            val clock = FakeClock(ms(100))
            val ops = FakeCoalescerOps(clock)
            val c = KlineFastInitCoalescer(ops, clock)

            c.onBreak(true, 10_400)
            clock.advanceNs(ms(77))
            c.stepTimer()
            clock.advanceNs(ms(1_723)) // 1900 ms
            c.onBreak(false, 10_400) // dueAtNs = 1977 ms
            clock.advanceNs(ms(77)) // 1977 ms
            c.stepTimer()

            clock.advanceNs(ms(39)) // 2016 ms (dueAtNs + 39 ms)
            c.onRxObserved()
            clock.advanceNs(ms(84)) // 2100 ms
            assertEquals(WriteOutcome.OK, c.interceptWrite(byteArrayOf(0xCC.toByte())).outcome)
            assertEquals(ms(2_177), ops.writtenFrames[0].first)
        }

        // RX at >= 40 ms grace (real ECU 0x55/KW1/KW2) clears shift -> zero added delay on W4.
        run {
            val clock = FakeClock(ms(100))
            val ops = FakeCoalescerOps(clock)
            val c = KlineFastInitCoalescer(ops, clock)

            c.onBreak(true, 10_400)
            clock.advanceNs(ms(77))
            c.stepTimer()
            clock.advanceNs(ms(1_723)) // 1900 ms
            c.onBreak(false, 10_400) // dueAtNs = 1977 ms
            clock.advanceNs(ms(77)) // 1977 ms
            c.stepTimer()

            clock.advanceNs(ms(40)) // 2017 ms (dueAtNs + 40 ms)
            c.onRxObserved()
            clock.advanceNs(ms(83)) // 2100 ms
            assertEquals(WriteOutcome.OK, c.interceptWrite(byteArrayOf(0xCC.toByte())).outcome)
            assertEquals(ms(2_100), ops.writtenFrames[0].first)
        }
    }

    @Test
    fun `G9 mid-break CLRDTR and post-break SETDTR complete exact 25_50ms fast init`() {
        val clock = FakeClock(ms(100))
        val ops = FakeCoalescerOps(clock)
        val c = KlineFastInitCoalescer(ops, clock)

        assertTrue(c.onBreak(true, 10_400))
        clock.advanceNs(ms(10)) // 110 ms mid-break
        c.onModemChange(applyModem = { ops.events += "dtr_off" })
        assertTrue(ops.breakEvents.isEmpty())
        assertEquals(ms(175), c.nextTimerDeadlineNs())

        clock.advanceNs(ms(15)) // 125 ms
        assertTrue(c.onBreak(false, 10_400))
        clock.advanceNs(ms(2)) // 127 ms inside AwaitingFrame
        c.onModemChange(applyModem = { ops.events += "dtr_on" })
        assertTrue(ops.breakEvents.isEmpty())
        assertEquals(ms(190), c.nextTimerDeadlineNs())

        clock.advanceNs(ms(1)) // 128 ms
        c.onPurge(purgeWrite = false, purgeRead = true, applyImmediatePurge = { _, _ -> })
        val frame = byteArrayOf(0x81.toByte(), 0x33, 0xF1.toByte(), 0x81.toByte(), 0x26)
        val res = c.interceptWrite(frame)
        assertEquals(WriteOutcome.OK, res.outcome)
        assertEquals(
            listOf(
                "activity",
                "dtr_off",
                "dtr_on",
                "flush_pty(false,true)",
                "begin_rx_gate",
                "break_on",
                "break_off",
                "complete_rx_purge",
                "end_rx_gate",
                "write(5)",
            ),
            ops.events,
        )
        assertEquals(ms(128) to true, ops.breakEvents[0])
        assertEquals(ms(128) + us(24_950) to false, ops.breakEvents[1])
        assertEquals(ms(128) + us(49_680), ops.writtenFrames[0].first)
        assertArrayEquals(frame, res.sentPacket)

        // onModemChange during PendingShiftedBreakOff also applies directly without flushing break.
        assertTrue(c.onBreak(true, 10_400))
        clock.advanceNs(ms(75))
        assertTrue(c.stepTimer())
        clock.advanceNs(ms(125))
        assertTrue(c.onBreak(false, 10_400))
        val breakCountBefore = ops.breakEvents.size
        c.onModemChange(applyModem = { ops.events += "rts_toggle" })
        assertEquals(breakCountBefore, ops.breakEvents.size)
        assertEquals("rts_toggle", ops.events.last())
    }

    @Test
    fun `G7 12ms short break is not stretched to 25ms and does not drain pending TX`() {
        val clock = FakeClock(ms(100))
        val ops = FakeCoalescerOps(clock)
        ops.pendingTxChunks.addLast(byteArrayOf(0x59, 0xF1.toByte()))
        val c = KlineFastInitCoalescer(ops, clock)

        assertTrue(c.onBreak(true, 10_400))
        clock.advanceNs(ms(12))
        assertTrue(c.onBreak(false, 10_400))
        val frame = byteArrayOf(0xAA.toByte(), 0x07)
        val res = c.interceptWrite(frame)
        assertEquals(WriteOutcome.OK, res.outcome)
        assertArrayEquals(frame, res.sentPacket)
        assertEquals(ms(12), ops.breakEvents[1].first - ops.breakEvents[0].first)
        assertTrue(ops.drainCalls.isEmpty())
        assertEquals(1, ops.pendingTxChunks.size)
    }

    @Test
    fun `resetForSessionBoundary clears pending shift and releases asserted break safely`() {
        // 1. PassthroughLongBreak releases hardware break.
        run {
            val clock = FakeClock(ms(100))
            val ops = FakeCoalescerOps(clock)
            val c = KlineFastInitCoalescer(ops, clock)
            c.onBreak(true, 10_400)
            clock.advanceNs(ms(75))
            assertTrue(c.stepTimer())
            assertEquals(1, ops.breakEvents.size)

            c.resetForSessionBoundary()
            assertTrue(c.isIdle())
            assertNull(c.nextTimerDeadlineNs())
            assertEquals(listOf(true, false), ops.breakEvents.map { it.second })
        }

        // 2. PendingShiftedBreakOff releases hardware break and clears shift.
        run {
            val clock = FakeClock(ms(100))
            val ops = FakeCoalescerOps(clock)
            val c = KlineFastInitCoalescer(ops, clock)
            c.onBreak(true, 10_400)
            clock.advanceNs(ms(75))
            c.stepTimer()
            clock.advanceNs(ms(125))
            c.onBreak(false, 10_400)

            c.resetForSessionBoundary()
            assertTrue(c.isIdle())
            assertNull(c.nextTimerDeadlineNs())
            assertEquals(listOf(true, false), ops.breakEvents.map { it.second })
        }

        // 3. Idle with pending post-slow-init shift clears shift without touching hardware break.
        run {
            val clock = FakeClock(ms(100))
            val ops = FakeCoalescerOps(clock)
            val c = KlineFastInitCoalescer(ops, clock)
            c.onBreak(true, 10_400)
            clock.advanceNs(ms(75))
            c.stepTimer()
            clock.advanceNs(ms(125))
            c.onBreak(false, 10_400)
            clock.advanceNs(ms(75))
            c.stepTimer()
            val breakCountBefore = ops.breakEvents.size

            c.resetForSessionBoundary()
            assertEquals(breakCountBefore, ops.breakEvents.size)
            clock.advanceNs(ms(100))
            val expectedWriteAt = clock.now
            assertEquals(WriteOutcome.OK, c.interceptWrite(byteArrayOf(0x55)).outcome)
            assertEquals(expectedWriteAt, ops.writtenFrames[0].first)
        }

        // 4. Exception on BREAK=OFF logs failure and still resets to Idle without throwing.
        run {
            val clock = FakeClock(ms(100))
            val ops = FakeCoalescerOps(clock).apply { throwOnBreakOff = IOException("ep0 err") }
            val logs = mutableListOf<String>()
            val c = KlineFastInitCoalescer(ops, clock, onLog = { logs += it })
            c.onBreak(true, 10_400)
            clock.advanceNs(ms(75))
            c.stepTimer()

            c.resetForSessionBoundary()
            assertTrue(c.isIdle())
            assertEquals(1, logs.size)
            assertTrue(logs[0].contains("ep0 err"))
        }

        // 5. DeferredBreakOn / AwaitingFrame and detached PassthroughLongBreak skip setBreak(false).
        run {
            val clock = FakeClock(ms(100))
            val ops = FakeCoalescerOps(clock)
            val c = KlineFastInitCoalescer(ops, clock)
            c.onBreak(true, 10_400)
            c.resetForSessionBoundary()
            assertTrue(c.isIdle())
            assertTrue(ops.breakEvents.isEmpty())

            c.onBreak(true, 10_400)
            clock.advanceNs(ms(25))
            c.onBreak(false, 10_400)
            c.resetForSessionBoundary()
            assertTrue(c.isIdle())
            assertTrue(ops.breakEvents.isEmpty())

            c.onBreak(true, 10_400)
            clock.advanceNs(ms(75))
            c.stepTimer()
            ops.attached = false
            c.resetForSessionBoundary()
            assertTrue(c.isIdle())
            assertEquals(listOf(true), ops.breakEvents.map { it.second })
        }
    }

    @Test
    fun `jittery 42ms and 55ms fast init breaks stay coalesced instead of falsely promoting to slow init`() {
        val cases = listOf(
            9_600 to 42L,
            4_800 to 55L,
        )
        for ((baud, breakMs) in cases) {
            val clock = FakeClock(ms(100))
            val ops = FakeCoalescerOps(clock)
            val c = KlineFastInitCoalescer(ops, clock)

            assertTrue(c.onBreak(true, baud))
            clock.advanceNs(ms(breakMs))
            assertFalse(c.stepTimer())
            assertTrue(ops.breakEvents.isEmpty())

            assertTrue(c.onBreak(false, baud))
            val frame = byteArrayOf(0x81.toByte(), 0x11, 0xF1.toByte(), 0x81.toByte(), 0x04)
            val res = c.interceptWrite(frame)
            assertEquals(WriteOutcome.OK, res.outcome)
            assertArrayEquals(frame, res.sentPacket)

            val t0 = ms(100 + breakMs)
            assertEquals(listOf(t0 to true, t0 + us(24_950) to false), ops.breakEvents)
            assertEquals(t0 + us(49_680), ops.writtenFrames[0].first)
        }
    }
}
