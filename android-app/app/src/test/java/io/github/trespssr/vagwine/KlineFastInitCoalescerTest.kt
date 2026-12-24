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
        val sleepResults = ArrayDeque<Int>()

        override fun nowNs(): Long = now

        override fun sleepUntilNs(targetNs: Long, spinThresholdNs: Long): Int {
            sleepTargets += targetNs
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
            breakOnRttNs = ms(1) // half RTT = 0.5 ms -> t0 = tAfterOn - 0.5 ms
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
        assertEquals(ms(140), coalescer.nextTimerDeadlineNs())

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

        // tBeforeOn = 128.0 ms, tAfterOn = 129.0 ms, t0 = 128.5 ms
        val expectedT0 = ms(128) + us(500)
        val expectedBreakOff = expectedT0 + us(24_650) // 153.15 ms
        val expectedBreakOffDone = expectedBreakOff + ms(3) // 156.15 ms
        val expectedEchoDrain = expectedBreakOffDone + ms(4) // 160.15 ms (> 158.5 ms)
        val expectedTx = expectedT0 + us(49_400) // 177.9 ms
        assertEquals(listOf(expectedBreakOff, expectedEchoDrain, expectedTx), clock.sleepTargets)
        assertEquals(listOf(expectedEchoDrain + us(500)), ops.purgeTimestamps)
        assertEquals(1, ops.writtenFrames.size)
        assertEquals(expectedTx, ops.writtenFrames[0].first)
        assertArrayEquals(frame, ops.writtenFrames[0].second)

        assertEquals(1, logs.size)
        assertTrue(logs[0].contains("breakOnRttUs=1000"))
        assertTrue(logs[0].contains("breakOffRttUs=3000"))
        assertTrue(logs[0].contains("purgeRttUs=500"))
        assertTrue(logs[0].contains("tIniLUs=27650"))
        assertTrue(logs[0].contains("tWupSubmitUs=49400"))
        assertTrue(logs[0].contains("tWupDoneUs=49400"))
        assertTrue(logs[0].contains("len=5"))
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
    fun `fast init caps breakOn half-rtt compensation at 1ms and echo drain at t0 plus 45ms`() {
        val clock = FakeClock(ms(200))
        val ops = FakeCoalescerOps(clock).apply {
            breakOnRttNs = ms(6) // half = 3 ms, capped to 1 ms
            breakOffRttNs = ms(20) // tBreakOffDone = t0 + 44.5 ms -> +4 ms capped to t0 + 45 ms
        }
        val coalescer = KlineFastInitCoalescer(ops = ops, clock = clock, usbDebug = true)

        assertTrue(coalescer.onBreak(true, 10_400))
        clock.advanceNs(ms(25))
        assertTrue(coalescer.onBreak(false, 10_400))
        coalescer.onPurge(purgeWrite = false, purgeRead = true, applyImmediatePurge = { _, _ -> })
        assertEquals(WriteOutcome.OK, coalescer.interceptWrite(byteArrayOf(0x01, 0x02)).outcome)

        // tBeforeOn = 225, tAfterOn = 231, t0 = 230
        val expectedT0 = ms(230)
        assertEquals(
            listOf(expectedT0 + us(24_650), expectedT0 + ms(45), expectedT0 + us(49_400)),
            clock.sleepTargets,
        )
    }

    @Test
    fun `fast init without purge rx skips purge gate completely`() {
        val clock = FakeClock(ms(50))
        val ops = FakeCoalescerOps(clock)
        val coalescer = KlineFastInitCoalescer(ops = ops, clock = clock)

        assertTrue(coalescer.onBreak(true, 10_400))
        clock.advanceNs(ms(25))
        assertTrue(coalescer.onBreak(false, 10_400))
        assertEquals(WriteOutcome.OK, coalescer.interceptWrite(byteArrayOf(0x81.toByte())).outcome)

        assertEquals(listOf("activity", "break_on", "break_off", "write(1)"), ops.events)
        assertEquals(listOf(ms(75) + us(24_650), ms(75) + us(49_400)), clock.sleepTargets)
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
        // Basic 200 ms pulse with 3 ms promotion jitter (shift = 43 ms).
        run {
            val clock = FakeClock(ms(100))
            val ops = FakeCoalescerOps(clock)
            val c = KlineFastInitCoalescer(ops, clock)

            assertTrue(c.onBreak(true, 10_400))
            clock.advanceNs(ms(39))
            assertFalse(c.stepTimer())
            assertTrue(ops.breakEvents.isEmpty())

            clock.advanceNs(ms(4)) // 143 ms (3 ms late)
            assertTrue(c.stepTimer())
            assertEquals(listOf(ms(143) to true), ops.breakEvents)
            assertNull(c.nextTimerDeadlineNs())

            clock.advanceNs(ms(157)) // 300 ms (200 ms after t_on)
            assertTrue(c.onBreak(false, 10_400))
            assertEquals(ms(343), c.nextTimerDeadlineNs())
            assertEquals(1, ops.breakEvents.size)

            // Early spin lead fires only when allowed.
            clock.advanceNs(ms(42)) // 342 ms (1 ms before dueAtNs)
            assertFalse(c.stepTimer(allowEarlySpinForPendingOff = false))
            assertTrue(c.stepTimer(allowEarlySpinForPendingOff = true))
            assertEquals(listOf(ms(143) to true, ms(343) to false), ops.breakEvents)
            assertEquals(ms(200), ops.breakEvents[1].first - ops.breakEvents[0].first)
        }

        // Jitter > 50 ms clamps shiftNs to 50 ms.
        run {
            val clock = FakeClock(ms(100))
            val ops = FakeCoalescerOps(clock)
            val c = KlineFastInitCoalescer(ops, clock)
            c.onBreak(true, 10_400)
            clock.advanceNs(ms(70))
            assertTrue(c.stepTimer())
            clock.advanceNs(ms(130)) // 300 ms
            c.onBreak(false, 10_400)
            assertEquals(ms(350), c.nextTimerDeadlineNs())
        }

        // Overlapping writeFrame during PENDING_SHIFTED_BREAK_OFF flushes BREAK=OFF at dueAtNs first.
        run {
            val clock = FakeClock(ms(0))
            val ops = FakeCoalescerOps(clock)
            val c = KlineFastInitCoalescer(ops, clock)
            c.onBreak(true, 10_400)
            clock.advanceNs(ms(40))
            c.stepTimer()
            clock.advanceNs(ms(160)) // 200 ms
            c.onBreak(false, 10_400) // dueAtNs = 240 ms
            clock.advanceNs(ms(10)) // 210 ms
            assertEquals(WriteOutcome.OK, c.interceptWrite(byteArrayOf(0x33)).outcome)
            assertEquals(listOf("activity", "break_on", "break_off", "write(1)"), ops.events)
            assertEquals(ms(240), ops.breakEvents[1].first)
            assertEquals(ms(240), ops.writtenFrames[0].first)
        }

        // Overlapping second BREAK=ON measures new 40 ms deadline from t_on2 (after dueAtNs), not old dueAtNs.
        run {
            val clock = FakeClock(ms(0))
            val ops = FakeCoalescerOps(clock).apply { breakOffRttNs = ms(2) }
            val c = KlineFastInitCoalescer(ops, clock)
            c.onBreak(true, 10_400)
            clock.advanceNs(ms(40))
            c.stepTimer()
            clock.advanceNs(ms(160)) // 200 ms
            c.onBreak(false, 10_400) // dueAtNs = 240 ms
            clock.advanceNs(ms(15)) // 215 ms
            assertTrue(c.onBreak(true, 10_400))
            assertEquals(ms(242), ops.breakEvents[1].first) // BREAK=OFF finished at 242 ms
            assertEquals(ms(282), c.nextTimerDeadlineNs()) // 242 + 40 ms
        }

        // Overlapping OP_PURGE(RX) flushes pending BREAK=OFF first; TX-only purge runs immediately.
        run {
            val clock = FakeClock(ms(0))
            val ops = FakeCoalescerOps(clock)
            val c = KlineFastInitCoalescer(ops, clock)
            val purges = mutableListOf<String>()
            c.onBreak(true, 10_400)
            clock.advanceNs(ms(40))
            c.stepTimer()
            clock.advanceNs(ms(160))
            c.onBreak(false, 10_400) // dueAtNs = 240 ms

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
            assertEquals(ms(240), ops.breakEvents[1].first)
            assertEquals(listOf("t=${ms(205)}:true,false", "t=${ms(240)}:false,true"), purges)
        }
    }

    @Test
    fun `short break preserves duration and awaiting frame timeout runs standalone break with rx purge`() {
        // Short 4 ms break uses 4 ms, not 24.5 ms.
        run {
            val clock = FakeClock(ms(100))
            val ops = FakeCoalescerOps(clock)
            val c = KlineFastInitCoalescer(ops, clock)
            c.onBreak(true, 10_400)
            clock.advanceNs(ms(4))
            c.onBreak(false, 10_400)
            assertEquals(WriteOutcome.OK, c.interceptWrite(byteArrayOf(0xAA.toByte())).outcome)
            assertEquals(ms(4), ops.breakEvents[1].first - ops.breakEvents[0].first)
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
        // Non-10400 baud & leading BREAK=OFF pass through; 10300 and 10500 coalesce.
        run {
            val clock = FakeClock(ms(10))
            val ops = FakeCoalescerOps(clock)
            val c = KlineFastInitCoalescer(ops, clock)

            assertFalse(c.onBreak(false, 10_400))
            assertFalse(c.onBreak(true, 9_600))
            assertFalse(c.onBreak(true, 10_299))
            assertFalse(c.onBreak(true, 10_501))
            assertEquals(4, ops.breakEvents.size)

            assertTrue(c.onBreak(true, 10_300))
            val firstDeadline = c.nextTimerDeadlineNs()
            clock.advanceNs(ms(5))
            assertTrue(c.onBreak(true, 10_300)) // idempotent duplicate ON
            assertEquals(firstDeadline, c.nextTimerDeadlineNs())

            clock.advanceNs(ms(15))
            assertTrue(c.onBreak(false, 10_300))
            val awaitingDeadline = c.nextTimerDeadlineNs()
            clock.advanceNs(ms(5))
            assertTrue(c.onBreak(false, 10_300)) // idempotent duplicate OFF
            assertEquals(awaitingDeadline, c.nextTimerDeadlineNs())

            // >64 B frame flushes standalone break-only first, then writes full 65 B frame.
            val largeFrame = ByteArray(65) { it.toByte() }
            assertEquals(WriteOutcome.OK, c.interceptWrite(largeFrame).outcome)
            assertEquals(1, ops.writtenFrames.size)
            assertEquals(65, ops.writtenFrames[0].second.size)
            assertArrayEquals(largeFrame, ops.writtenFrames[0].second)

            // 10500 baud upper boundary also coalesces; duplicate OFF in PENDING_SHIFTED_BREAK_OFF is idempotent.
            assertTrue(c.onBreak(true, 10_500))
            clock.advanceNs(ms(40))
            assertTrue(c.stepTimer())
            assertTrue(c.onBreak(true, 10_500)) // duplicate ON in PASSTHROUGH_LONG_BREAK
            clock.advanceNs(ms(100))
            assertTrue(c.onBreak(false, 10_500))
            val shiftedDeadline = c.nextTimerDeadlineNs()
            clock.advanceNs(ms(5))
            assertTrue(c.onBreak(false, 10_500)) // duplicate OFF in PENDING_SHIFTED_BREAK_OFF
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
}
