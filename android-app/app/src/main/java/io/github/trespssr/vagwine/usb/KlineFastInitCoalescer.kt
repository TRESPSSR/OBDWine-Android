package io.github.trespssr.vagwine.usb

import java.io.IOException
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

interface MonotonicClock {
    fun nowNs(): Long
    fun sleepUntilNs(targetNs: Long, spinThresholdNs: Long): Int
}

object NativeMonotonicClock : MonotonicClock {
    override fun nowNs(): Long = NativePty.monotonicNowNs()

    override fun sleepUntilNs(targetNs: Long, spinThresholdNs: Long): Int =
        NativePty.sleepUntilMonotonicNs(targetNs, spinThresholdNs)
}

enum class WriteOutcome {
    OK,
    TIMEOUT,
    FAILED,
    ABORTED,
}

data class WriteAttemptResult(
    val outcome: WriteOutcome,
    val errorMessage: String? = null,
    val sentPacket: ByteArray? = null,
)

interface CoalescerHardwareOps {
    fun isAttached(): Boolean
    fun onActivity()
    fun setBreak(enabled: Boolean)
    fun beginRxPurgeGate()
    fun completeRxPurge()
    fun endRxPurgeGate()
    fun flushPtyOnly(flushTx: Boolean, flushRx: Boolean)
    fun drainPendingTx(maxBytes: Int): ByteArray = ByteArray(0)
    fun writeFrame(packet: ByteArray): WriteAttemptResult
}

/**
 * Coalesces K-Line BREAK=ON / BREAK=OFF / PURGE_RX / WriteFile sequences on FTDI
 * adapters into a single atomic bridge-side timed sequence under [txSequenceLock].
 *
 * Lock DAG: lifecycleLock -> stateLock -> txSequenceLock -> serialControlLock -> ptyRxLock.
 * [coalescerLock] is a strict leaf lock and is never held across USB I/O, PTY I/O,
 * sleeps, logging, or disconnect callbacks.
 */
class KlineFastInitCoalescer(
    private val ops: CoalescerHardwareOps,
    private val clock: MonotonicClock = NativeMonotonicClock,
    private val txSequenceLock: Any = Any(),
    private val usbDebug: Boolean = false,
    private val fastInitBaudMin: Int = FAST_INIT_BAUD_MIN,
    private val fastInitBaudMax: Int = FAST_INIT_BAUD_MAX,
    private val deferMaxNs: Long = DEFER_MAX_NS,
    private val captureWindowNs: Long = CAPTURE_WINDOW_NS,
    private val minFastInitBreakNs: Long = MIN_FAST_INIT_BREAK_NS,
    private val maxFastInitFrameBytes: Int = MAX_FAST_INIT_FRAME_BYTES,
    private val breakOffOffsetNs: Long = BREAK_OFF_OFFSET_NS,
    private val rxPurgeOffsetNs: Long = RX_PURGE_OFFSET_NS,
    private val rxEchoDrainAfterBreakOffNs: Long = RX_ECHO_DRAIN_AFTER_BREAK_OFF_NS,
    private val rxPurgeMaxOffsetNs: Long = RX_PURGE_MAX_OFFSET_NS,
    private val txDrainOffsetNs: Long = TX_DRAIN_OFFSET_NS,
    private val txOffsetNs: Long = TX_OFFSET_NS,
    private val spinThresholdNs: Long = SPIN_THRESHOLD_NS,
    private val maxShiftNs: Long = MAX_SHIFT_NS,
    private val minShortBreakNs: Long = MIN_SHORT_BREAK_NS,
    private val isStillActive: () -> Boolean = { true },
    private val onLog: (String) -> Unit = {},
    private val onUnexpectedDisconnect: (String) -> Unit = {},
) {
    private sealed class State {
        data object Idle : State()
        data class DeferredBreakOn(val armedAtNs: Long) : State()
        data class PassthroughLongBreak(val armedAtNs: Long, val shiftNs: Long) : State()
        data class PendingShiftedBreakOff(val dueAtNs: Long, val shiftNs: Long = 0L) : State()
        data class AwaitingFrame(
            val breakOffAtNs: Long,
            val observedBreakNs: Long,
            val hadRxPurge: Boolean,
        ) : State()
    }

    private val coalescerLock = ReentrantLock()
    private val condition = coalescerLock.newCondition()
    private var state: State = State.Idle
    private var postSlowInitDueAtNs: Long = 0L
    private var postSlowInitShiftNs: Long = 0L
    private var closed: Boolean = false
    private var timerThread: Thread? = null
    private var fastInitLoggedOnce: Boolean = false

    fun startTimerThread(
        threadName: String,
        beforeLoop: () -> Unit = {},
    ): Thread {
        val t = Thread({
            beforeLoop()
            runTimerLoop()
        }, threadName).apply { isDaemon = true }
        val shouldStart = coalescerLock.withLock {
            if (closed) {
                false
            } else {
                timerThread = t
                true
            }
        }
        if (shouldStart) {
            t.start()
        }
        return t
    }

    fun close() {
        val threadToInterrupt = coalescerLock.withLock {
            closed = true
            state = State.Idle
            postSlowInitDueAtNs = 0L
            postSlowInitShiftNs = 0L
            condition.signalAll()
            timerThread
        }
        if (threadToInterrupt != null && threadToInterrupt !== Thread.currentThread()) {
            runCatching { threadToInterrupt.interrupt() }
        }
    }

    /**
     * Clears any pending 5-baud post-stop-bit shift once non-dropped RX bytes arrive past
     * [POST_SLOW_INIT_RX_CLEAR_GRACE_NS], so real ECU W4 replies incur zero added delay.
     */
    fun onRxObserved() {
        val now = clock.nowNs()
        coalescerLock.withLock {
            if (postSlowInitShiftNs > 0L &&
                now - postSlowInitDueAtNs >= POST_SLOW_INIT_RX_CLEAR_GRACE_NS
            ) {
                postSlowInitDueAtNs = 0L
                postSlowInitShiftNs = 0L
            }
        }
    }

    /**
     * Resets coalescer state at a session boundary, clearing any pending 5-baud shift and
     * releasing an asserted hardware break best-effort so K-Line cannot remain stuck LOW.
     */
    fun resetForSessionBoundary(logs: MutableList<String>? = null) {
        val localLogs = logs ?: mutableListOf()
        val ownLogs = logs == null
        try {
            synchronized(txSequenceLock) {
                val prev = coalescerLock.withLock {
                    val previous = state
                    state = State.Idle
                    postSlowInitDueAtNs = 0L
                    postSlowInitShiftNs = 0L
                    condition.signalAll()
                    previous
                }
                val hadAssertedBreak =
                    prev is State.PassthroughLongBreak || prev is State.PendingShiftedBreakOff
                if (hadAssertedBreak && ops.isAttached()) {
                    try {
                        ops.setBreak(false)
                    } catch (e: Exception) {
                        localLogs += "K-Line session boundary BREAK=OFF failed: ${e.message}"
                    }
                }
            }
        } finally {
            if (ownLogs && localLogs.isNotEmpty()) {
                localLogs.forEach(onLog)
            }
        }
    }

    fun nextTimerDeadlineNs(): Long? = coalescerLock.withLock {
        if (closed) null else timerDeadlineFor(state)
    }

    fun isIdle(): Boolean = coalescerLock.withLock {
        state is State.Idle
    }

    /**
     * Handles OP_SET_BREAK. Returns true when absorbed by the coalescer without
     * issuing a synchronous pass-through setBreak call for the new edge.
     */
    fun onBreak(
        enabled: Boolean,
        currentBaud: Int,
        logs: MutableList<String>? = null,
    ): Boolean {
        val localLogs = logs ?: mutableListOf()
        val ownLogs = logs == null
        var handled = false
        try {
            synchronized(txSequenceLock) {
                if (isClosed()) {
                    ops.setBreak(enabled)
                    return false
                }
                if (!isUsable()) {
                    throw IllegalStateException("USB serial device detached")
                }
                val cur = coalescerLock.withLock { state }
                when (cur) {
                    is State.Idle -> {
                        if (enabled && currentBaud in fastInitBaudMin..fastInitBaudMax) {
                            armDeferredBreakLocked(clock.nowNs())
                            handled = true
                        } else {
                            if (enabled) {
                                clearPostSlowInitShiftLocked()
                            }
                            ops.setBreak(enabled)
                            handled = false
                        }
                    }

                    is State.DeferredBreakOn -> {
                        if (enabled) {
                            clearPostSlowInitShiftLocked()
                            handled = true
                        } else {
                            val now = clock.nowNs()
                            val observed = (now - cur.armedAtNs).coerceAtLeast(0L)
                            coalescerLock.withLock {
                                if (!closed) {
                                    state = State.AwaitingFrame(
                                        breakOffAtNs = now,
                                        observedBreakNs = observed,
                                        hadRxPurge = false,
                                    )
                                    condition.signalAll()
                                }
                            }
                            handled = true
                        }
                    }

                    is State.PassthroughLongBreak -> {
                        if (enabled) {
                            clearPostSlowInitShiftLocked()
                            handled = true
                        } else {
                            val now = clock.nowNs()
                            val shiftNs = cur.shiftNs.coerceIn(0L, maxShiftNs)
                            val dueAtNs = now + shiftNs
                            coalescerLock.withLock {
                                if (!closed) {
                                    state = State.PendingShiftedBreakOff(
                                        dueAtNs = dueAtNs,
                                        shiftNs = shiftNs,
                                    )
                                    condition.signalAll()
                                }
                            }
                            handled = true
                        }
                    }

                    is State.PendingShiftedBreakOff -> {
                        if (!enabled) {
                            handled = true
                        } else {
                            flushPendingBreakOffOrThrowLocked(cur.dueAtNs, cur.shiftNs, localLogs)
                            clearPostSlowInitShiftLocked()
                            if (currentBaud in fastInitBaudMin..fastInitBaudMax) {
                                // Measure the new deferMaxNs deadline from t_on2 (after BREAK=OFF finishes),
                                // not dueAtNs, so the HIGH gap width is preserved.
                                armDeferredBreakLocked(clock.nowNs())
                                handled = true
                            } else {
                                ops.setBreak(true)
                                handled = false
                            }
                        }
                    }

                    is State.AwaitingFrame -> {
                        if (!enabled) {
                            handled = true
                        } else {
                            setIdleUnderLeafLock()
                            clearPostSlowInitShiftLocked()
                            val flushRes = executeBreakSequence(
                                observedBreakNs = cur.observedBreakNs,
                                hadRxPurge = cur.hadRxPurge,
                                packet = null,
                                logs = localLogs,
                            )
                            if (flushRes.outcome == WriteOutcome.ABORTED) {
                                throwAbortException(flushRes.errorMessage ?: "Standalone break failed")
                            }
                            if (currentBaud in fastInitBaudMin..fastInitBaudMax) {
                                armDeferredBreakLocked(clock.nowNs())
                                handled = true
                            } else {
                                ops.setBreak(true)
                                handled = false
                            }
                        }
                    }
                }
            }
        } finally {
            if (ownLogs && localLogs.isNotEmpty()) {
                localLogs.forEach(onLog)
            }
        }
        return handled
    }

    /**
     * Handles OP_PURGE. During AWAITING_FRAME, TX purge runs immediately while HW RX purge
     * is deferred into T_iniH (with PTY RX flushed immediately).
     */
    fun onPurge(
        purgeWrite: Boolean,
        purgeRead: Boolean,
        applyImmediatePurge: (Boolean, Boolean) -> Unit,
        logs: MutableList<String>? = null,
    ) {
        val localLogs = logs ?: mutableListOf()
        val ownLogs = logs == null
        try {
            synchronized(txSequenceLock) {
                if (isClosed()) {
                    applyImmediatePurge(purgeWrite, purgeRead)
                    return
                }
                val cur = coalescerLock.withLock { state }
                when (cur) {
                    is State.AwaitingFrame -> {
                        if (purgeRead) {
                            coalescerLock.withLock {
                                val latest = state
                                if (!closed && latest is State.AwaitingFrame) {
                                    state = latest.copy(hadRxPurge = true)
                                    condition.signalAll()
                                }
                            }
                            ops.flushPtyOnly(flushTx = false, flushRx = true)
                        }
                        if (purgeWrite) {
                            applyImmediatePurge(true, false)
                        }
                    }

                    is State.PendingShiftedBreakOff -> {
                        if (purgeRead) {
                            flushPendingBreakOffOrThrowLocked(cur.dueAtNs, cur.shiftNs, localLogs)
                            applyImmediatePurge(purgeWrite, true)
                        } else if (purgeWrite) {
                            applyImmediatePurge(true, false)
                        }
                    }

                    is State.Idle,
                    is State.DeferredBreakOn,
                    is State.PassthroughLongBreak,
                    -> {
                        if (purgeWrite || purgeRead) {
                            applyImmediatePurge(purgeWrite, purgeRead)
                        }
                    }
                }
            }
        } finally {
            if (ownLogs && localLogs.isNotEmpty()) {
                localLogs.forEach(onLog)
            }
        }
    }

    /**
     * Wraps a REAL baud or line-control hardware change under [txSequenceLock].
     * Redundant changes should be filtered by caller before invoking this method.
     */
    fun onConfigChange(
        applyParams: () -> Unit,
        logs: MutableList<String>? = null,
    ) {
        val localLogs = logs ?: mutableListOf()
        val ownLogs = logs == null
        try {
            synchronized(txSequenceLock) {
                if (isClosed()) {
                    applyParams()
                    return
                }
                val cur = coalescerLock.withLock { state }
                clearPostSlowInitShiftLocked()
                when (cur) {
                    is State.Idle -> applyParams()

                    is State.DeferredBreakOn -> {
                        // FtdiSerialDriver.setParameters() overwrites breakConfig without 0x4000,
                        // so apply parameters BEFORE promoting DEFERRED_BREAK_ON -> setBreak(true).
                        try {
                            applyParams()
                        } catch (e: UnsupportedOperationException) {
                            throw e
                        } catch (e: IllegalArgumentException) {
                            throw e
                        } catch (e: Exception) {
                            setIdleUnderLeafLock()
                            throw e
                        }
                        promoteDeferredBreakLocked(cur.armedAtNs, localLogs)
                    }

                    is State.PassthroughLongBreak -> {
                        applyParams()
                        // FtdiSerialDriver.setParameters() clears 0x4000; restore asserted break.
                        if (isUsable()) {
                            try {
                                ops.setBreak(true)
                            } catch (e: Exception) {
                                setIdleUnderLeafLock()
                                localLogs += "K-Line BREAK re-assert after setParameters failed: ${e.message}"
                            }
                        }
                    }

                    is State.PendingShiftedBreakOff -> {
                        flushPendingBreakOffOrThrowLocked(cur.dueAtNs, cur.shiftNs, localLogs)
                        clearPostSlowInitShiftLocked()
                        applyParams()
                    }

                    is State.AwaitingFrame -> {
                        setIdleUnderLeafLock()
                        val flushRes = executeBreakSequence(
                            observedBreakNs = cur.observedBreakNs,
                            hadRxPurge = cur.hadRxPurge,
                            packet = null,
                            logs = localLogs,
                        )
                        if (flushRes.outcome == WriteOutcome.ABORTED) {
                            throwAbortException(flushRes.errorMessage ?: "Standalone break failed")
                        }
                        applyParams()
                    }
                }
            }
        } finally {
            if (ownLogs && localLogs.isNotEmpty()) {
                localLogs.forEach(onLog)
            }
        }
    }

    /**
     * Wraps a REAL DTR/RTS modem-line change under [txSequenceLock].
     * Unchanged modem calls should skip invoking this method.
     */
    fun onModemChange(
        applyModem: () -> Unit,
        logs: MutableList<String>? = null,
    ) {
        synchronized(txSequenceLock) {
            if (isClosed()) {
                applyModem()
                return
            }
            val cur = coalescerLock.withLock { state }
            when (cur) {
                is State.Idle,
                is State.DeferredBreakOn,
                is State.PassthroughLongBreak,
                is State.PendingShiftedBreakOff,
                is State.AwaitingFrame,
                -> applyModem()
            }
        }
    }

    /**
     * Intercepts outbound PTY writes under [txSequenceLock].
     * Calls [onLog] and [onUnexpectedDisconnect] strictly outside all locks.
     */
    fun interceptWrite(packet: ByteArray): WriteAttemptResult {
        if (packet.isEmpty()) return WriteAttemptResult(WriteOutcome.OK)
        val writeArrivalNs = clock.nowNs()
        val logs = mutableListOf<String>()
        var disconnectReason: String? = null
        val result: WriteAttemptResult
        synchronized(txSequenceLock) {
            if (isClosed() || !isStillActive()) {
                return WriteAttemptResult(WriteOutcome.ABORTED, "USB serial bridge inactive")
            }
            val cur = coalescerLock.withLock { state }
            result = when (cur) {
                is State.Idle -> writeWithPostSlowInitShiftLocked(packet, writeArrivalNs)

                is State.DeferredBreakOn,
                is State.PassthroughLongBreak,
                -> ops.writeFrame(packet)

                is State.PendingShiftedBreakOff -> {
                    val flushRes = flushPendingBreakOffLocked(cur.dueAtNs, cur.shiftNs, logs)
                    if (flushRes.outcome != WriteOutcome.OK) {
                        flushRes
                    } else {
                        writeWithPostSlowInitShiftLocked(packet, writeArrivalNs)
                    }
                }

                is State.AwaitingFrame -> {
                    setIdleUnderLeafLock()
                    if (packet.size <= maxFastInitFrameBytes) {
                        executeBreakSequence(
                            observedBreakNs = cur.observedBreakNs,
                            hadRxPurge = cur.hadRxPurge,
                            packet = packet,
                            logs = logs,
                        )
                    } else {
                        val breakRes = executeBreakSequence(
                            observedBreakNs = cur.observedBreakNs,
                            hadRxPurge = cur.hadRxPurge,
                            packet = null,
                            logs = logs,
                        )
                        if (breakRes.outcome != WriteOutcome.OK) {
                            breakRes
                        } else {
                            ops.writeFrame(packet)
                        }
                    }
                }
            }
            if (result.errorMessage != null && isStillActive()) {
                logs += result.errorMessage
            }
            if (result.outcome == WriteOutcome.FAILED && isStillActive()) {
                disconnectReason = result.errorMessage ?: "USB serial write error"
            }
        }
        // Emit logs and disconnect callback strictly outside txSequenceLock and coalescerLock.
        if (isStillActive() || disconnectReason != null) {
            logs.forEach(onLog)
        }
        disconnectReason?.let(onUnexpectedDisconnect)
        return result
    }

    /**
     * Executes one due timer transition, if ready. Safe to call directly from deterministic
     * unit tests without starting a background thread.
     */
    fun stepTimer(allowEarlySpinForPendingOff: Boolean = false): Boolean {
        val logs = mutableListOf<String>()
        var fired = false
        synchronized(txSequenceLock) {
            if (isClosed()) return false
            if (!isUsable()) {
                setIdleUnderLeafLock()
                return false
            }
            val cur = coalescerLock.withLock {
                if (closed) State.Idle else state
            }
            val now = clock.nowNs()
            when (cur) {
                is State.Idle,
                is State.PassthroughLongBreak,
                -> fired = false

                is State.DeferredBreakOn -> {
                    if (now >= cur.armedAtNs + deferMaxNs) {
                        fired = true
                        try {
                            promoteDeferredBreakLocked(cur.armedAtNs, logs)
                        } catch (e: Exception) {
                            logs += "K-Line Slow-Init promotion failed: ${e.message}"
                        }
                    }
                }

                is State.PendingShiftedBreakOff -> {
                    val triggerAt = if (allowEarlySpinForPendingOff) {
                        cur.dueAtNs - spinThresholdNs
                    } else {
                        cur.dueAtNs
                    }
                    if (now >= triggerAt) {
                        fired = true
                        val flushRes = flushPendingBreakOffLocked(cur.dueAtNs, cur.shiftNs, logs)
                        flushRes.errorMessage?.let { logs += it }
                    }
                }

                is State.AwaitingFrame -> {
                    if (now >= cur.breakOffAtNs + captureWindowNs) {
                        fired = true
                        val stillCurrent = coalescerLock.withLock {
                            if (closed || state !== cur) {
                                false
                            } else {
                                state = State.Idle
                                condition.signalAll()
                                true
                            }
                        }
                        if (stillCurrent) {
                            val res = executeBreakSequence(
                                observedBreakNs = cur.observedBreakNs,
                                hadRxPurge = cur.hadRxPurge,
                                packet = null,
                                logs = logs,
                            )
                            res.errorMessage?.let { logs += it }
                        }
                    }
                }
            }
        }
        if (logs.isNotEmpty()) {
            logs.forEach(onLog)
        }
        return fired
    }

    private fun runTimerLoop() {
        while (true) {
            var shouldCheckStep = false
            coalescerLock.withLock {
                if (closed) return
                val cur = state
                val deadline = timerDeadlineFor(cur)
                if (deadline == null) {
                    try {
                        condition.await()
                    } catch (_: InterruptedException) {
                        if (closed) return
                    }
                    return@withLock
                }
                val lead = if (cur is State.PendingShiftedBreakOff) spinThresholdNs else 0L
                val waitNs = deadline - clock.nowNs() - lead
                if (waitNs > 0L) {
                    try {
                        condition.awaitNanos(waitNs.coerceAtMost(MAX_WAIT_SLICE_NS))
                    } catch (_: InterruptedException) {
                        if (closed) return
                    }
                } else {
                    shouldCheckStep = true
                }
            }
            if (shouldCheckStep && !isClosed()) {
                stepTimer(allowEarlySpinForPendingOff = true)
            }
        }
    }

    private fun timerDeadlineFor(cur: State): Long? = when (cur) {
        is State.Idle,
        is State.PassthroughLongBreak,
        -> null
        is State.DeferredBreakOn -> cur.armedAtNs + deferMaxNs
        is State.PendingShiftedBreakOff -> cur.dueAtNs
        is State.AwaitingFrame -> cur.breakOffAtNs + captureWindowNs
    }

    private fun armDeferredBreakLocked(armedAtNs: Long) {
        ops.onActivity()
        coalescerLock.withLock {
            if (!closed) {
                state = State.DeferredBreakOn(armedAtNs = armedAtNs)
                postSlowInitDueAtNs = 0L
                postSlowInitShiftNs = 0L
                condition.signalAll()
            }
        }
    }

    private fun writeWithPostSlowInitShiftLocked(
        packet: ByteArray,
        writeArrivalNs: Long,
    ): WriteAttemptResult {
        val shiftNs = consumePostSlowInitShiftLocked(writeArrivalNs)
        if (shiftNs > 0L && !sleepUntilSafe(writeArrivalNs + shiftNs)) {
            return WriteAttemptResult(
                WriteOutcome.ABORTED,
                "Post-Slow-Init stop-bit shift sleep aborted (no frame sent)",
            )
        }
        return ops.writeFrame(packet)
    }

    private fun consumePostSlowInitShiftLocked(writeArrivalNs: Long): Long =
        coalescerLock.withLock {
            val shift = postSlowInitShiftNs
            if (shift <= 0L) {
                0L
            } else {
                val elapsed = writeArrivalNs - postSlowInitDueAtNs
                postSlowInitDueAtNs = 0L
                postSlowInitShiftNs = 0L
                if (elapsed in 0L until POST_SLOW_INIT_WINDOW_NS) shift else 0L
            }
        }

    private fun clearPostSlowInitShiftLocked() {
        coalescerLock.withLock {
            postSlowInitDueAtNs = 0L
            postSlowInitShiftNs = 0L
        }
    }

    private fun promoteDeferredBreakLocked(
        armedAtNs: Long,
        logs: MutableList<String>,
    ) {
        val shouldPromote = coalescerLock.withLock {
            !closed && state is State.DeferredBreakOn
        }
        if (!shouldPromote || !isUsable()) {
            coalescerLock.withLock {
                if (state is State.DeferredBreakOn) {
                    state = State.Idle
                    condition.signalAll()
                }
            }
            return
        }
        val actualBreakOnStartNs = clock.nowNs()
        try {
            ops.setBreak(true)
        } catch (e: Exception) {
            coalescerLock.withLock {
                if (state is State.DeferredBreakOn) {
                    state = State.Idle
                    condition.signalAll()
                }
            }
            throw e
        }
        val shiftNs = (actualBreakOnStartNs - armedAtNs).coerceIn(0L, maxShiftNs)
        var closedMidCall = false
        coalescerLock.withLock {
            if (!closed && state is State.DeferredBreakOn) {
                state = State.PassthroughLongBreak(armedAtNs = armedAtNs, shiftNs = shiftNs)
                condition.signalAll()
            } else {
                closedMidCall = closed
            }
        }
        if (closedMidCall && ops.isAttached()) {
            try {
                ops.setBreak(false)
            } catch (e: Exception) {
                logs += "K-Line Slow-Init cleanup BREAK=OFF failed: ${e.message}"
            }
        } else if (usbDebug) {
            logs += "K-Line Slow-Init promotion: shiftUs=${shiftNs / 1000L}"
        }
    }

    private fun flushPendingBreakOffLocked(
        dueAtNs: Long,
        shiftNs: Long,
        logs: MutableList<String>,
    ): WriteAttemptResult {
        return try {
            flushPendingBreakOffOrThrowLocked(dueAtNs, shiftNs, logs)
            WriteAttemptResult(WriteOutcome.OK)
        } catch (e: Exception) {
            WriteAttemptResult(
                WriteOutcome.ABORTED,
                "Shifted BREAK=OFF failed: ${e.message}",
            )
        }
    }

    private fun flushPendingBreakOffOrThrowLocked(
        dueAtNs: Long,
        shiftNs: Long,
        logs: MutableList<String>,
    ) {
        val sleptOk = sleepUntilSafe(dueAtNs)
        if (!isUsable()) {
            coalescerLock.withLock {
                if (state is State.PendingShiftedBreakOff) {
                    state = State.Idle
                    postSlowInitDueAtNs = 0L
                    postSlowInitShiftNs = 0L
                    condition.signalAll()
                }
            }
            throw IllegalStateException("USB serial device detached")
        }
        var breakOffSucceeded = false
        try {
            ops.setBreak(false)
            breakOffSucceeded = true
        } finally {
            coalescerLock.withLock {
                if (state is State.PendingShiftedBreakOff) {
                    state = State.Idle
                    if (!closed && breakOffSucceeded) {
                        postSlowInitDueAtNs = dueAtNs
                        postSlowInitShiftNs = shiftNs.coerceIn(0L, maxShiftNs)
                    } else {
                        postSlowInitDueAtNs = 0L
                        postSlowInitShiftNs = 0L
                    }
                    condition.signalAll()
                }
            }
        }
        if (!sleptOk) {
            logs += "Shifted BREAK=OFF sleep interrupted; released break safely"
        }
    }

    private fun executeBreakSequence(
        observedBreakNs: Long,
        hadRxPurge: Boolean,
        packet: ByteArray?,
        logs: MutableList<String>,
    ): WriteAttemptResult {
        if (!isUsable()) {
            return WriteAttemptResult(WriteOutcome.ABORTED, "Fast-Init aborted: USB detached or closed")
        }
        val isFastInitDuration = observedBreakNs >= minFastInitBreakNs
        val breakDurNs = if (isFastInitDuration) {
            breakOffOffsetNs
        } else {
            observedBreakNs.coerceIn(minShortBreakNs, minFastInitBreakNs)
        }

        var rxGateActive = false
        var breakAsserted = false
        var attemptedBreakOff = false
        var breakOnRttNs = 0L
        var breakOffRttNs = 0L
        var purgeRttNs = -1L
        var t0 = 0L
        var tBreakOffDone = 0L
        var tWupSubmitNs = 0L
        var tWupDoneNs = 0L
        var effectivePacket: ByteArray? = packet
        var drainedBytes = 0
        var writeResult = WriteAttemptResult(WriteOutcome.OK)

        try {
            if (hadRxPurge) {
                ops.beginRxPurgeGate()
                rxGateActive = true
            }
            if (!isUsable()) {
                return WriteAttemptResult(WriteOutcome.ABORTED, "Fast-Init aborted before BREAK=ON")
            }

            try {
                val tBeforeOn = clock.nowNs()
                try {
                    ops.setBreak(true)
                } catch (e: Exception) {
                    return WriteAttemptResult(
                        WriteOutcome.ABORTED,
                        "Fast-Init BREAK=ON failed (no frame sent): ${e.message}",
                    )
                }
                val tAfterOn = clock.nowNs()
                breakAsserted = true
                breakOnRttNs = (tAfterOn - tBeforeOn).coerceAtLeast(0L)
                t0 = tBeforeOn

                val tBreakOff = t0 + breakDurNs
                if (!sleepUntilSafe(tBreakOff)) {
                    return WriteAttemptResult(
                        WriteOutcome.ABORTED,
                        "Fast-Init sleep aborted before BREAK=OFF (no frame sent)",
                    )
                }

                val tBeforeOff = clock.nowNs()
                attemptedBreakOff = true
                try {
                    ops.setBreak(false)
                    breakAsserted = false
                } catch (e: Exception) {
                    return WriteAttemptResult(
                        WriteOutcome.ABORTED,
                        "Fast-Init BREAK=OFF failed (no frame sent): ${e.message}",
                    )
                }
                tBreakOffDone = clock.nowNs()
                breakOffRttNs = (tBreakOffDone - tBeforeOff).coerceAtLeast(0L)
            } finally {
                if (breakAsserted && !attemptedBreakOff && ops.isAttached()) {
                    try {
                        ops.setBreak(false)
                        breakAsserted = false
                    } catch (e: Exception) {
                        logs += "Fast-Init BREAK=OFF cleanup failed: ${e.message}"
                    }
                }
            }

            if (hadRxPurge) {
                val tEchoDrain = if (isFastInitDuration) {
                    maxOf(
                        t0 + rxPurgeOffsetNs,
                        tBreakOffDone + rxEchoDrainAfterBreakOffNs,
                    ).coerceAtMost(t0 + rxPurgeMaxOffsetNs)
                } else {
                    (tBreakOffDone + rxEchoDrainAfterBreakOffNs)
                        .coerceAtMost(t0 + rxPurgeMaxOffsetNs)
                }
                if (!sleepUntilSafe(tEchoDrain)) {
                    return WriteAttemptResult(
                        WriteOutcome.ABORTED,
                        "Fast-Init sleep aborted before RX purge (no frame sent)",
                    )
                }
                val tBeforePurge = clock.nowNs()
                try {
                    ops.completeRxPurge()
                } catch (e: UnsupportedOperationException) {
                    logs += "Fast-Init HW RX purge unsupported (continuing): ${e.message}"
                } catch (e: Exception) {
                    return WriteAttemptResult(
                        WriteOutcome.ABORTED,
                        "Fast-Init RX purge failed (no frame sent): ${e.message}",
                    )
                } finally {
                    purgeRttNs = (clock.nowNs() - tBeforePurge).coerceAtLeast(0L)
                }
            }
        } finally {
            if (rxGateActive) {
                try {
                    ops.endRxPurgeGate()
                } catch (e: Exception) {
                    logs += "Fast-Init RX purge gate cleanup failed: ${e.message}"
                }
            }
        }

        if (packet != null) {
            if (isFastInitDuration) {
                if (packet.size < maxFastInitFrameBytes) {
                    val tDrain = minOf(t0 + txDrainOffsetNs, t0 + txOffsetNs)
                    if (!sleepUntilSafe(tDrain)) {
                        return WriteAttemptResult(
                            WriteOutcome.ABORTED,
                            "Fast-Init sleep aborted before TX drain (no frame sent)",
                        )
                    }
                    val remaining = maxFastInitFrameBytes - packet.size
                    val extra = ops.drainPendingTx(remaining)
                    if (extra.isNotEmpty()) {
                        val bounded = if (extra.size > remaining) extra.copyOf(remaining) else extra
                        effectivePacket = packet + bounded
                        drainedBytes = bounded.size
                    }
                }
                val tTx = t0 + txOffsetNs
                if (!sleepUntilSafe(tTx)) {
                    return WriteAttemptResult(
                        WriteOutcome.ABORTED,
                        "Fast-Init sleep aborted before TX frame (no frame sent)",
                    )
                }
            }
            if (!isUsable()) {
                return WriteAttemptResult(WriteOutcome.ABORTED, "Fast-Init aborted before TX frame")
            }
            val toSend = effectivePacket ?: packet
            tWupSubmitNs = clock.nowNs()
            writeResult = ops.writeFrame(toSend).copy(sentPacket = toSend)
            tWupDoneNs = clock.nowNs()
        }

        // Defer all timing string formatting until after writeFrame completes.
        if (shouldLogTiming(isFastInitDuration, packet != null)) {
            val tIniLUs = (tBreakOffDone - t0) / 1000L
            val tWupSubmitUs = if (tWupSubmitNs > 0L) (tWupSubmitNs - t0) / 1000L else -1L
            val tWupDoneUs = if (tWupDoneNs > 0L) (tWupDoneNs - t0) / 1000L else -1L
            val purgeUs = if (purgeRttNs >= 0L) purgeRttNs / 1000L else -1L
            logs += "Fast-Init: breakOnRttUs=${breakOnRttNs / 1000L} breakOffRttUs=${breakOffRttNs / 1000L} " +
                "purgeRttUs=$purgeUs tIniLUs=$tIniLUs tWupSubmitUs=$tWupSubmitUs tWupDoneUs=$tWupDoneUs " +
                "len=${effectivePacket?.size ?: 0} drained=$drainedBytes rxPurge=$hadRxPurge outcome=${writeResult.outcome}"
        }
        return writeResult
    }

    private fun shouldLogTiming(isFastInitDuration: Boolean, hasFrame: Boolean): Boolean {
        if (usbDebug) return true
        if (isFastInitDuration && hasFrame) {
            return coalescerLock.withLock {
                if (!fastInitLoggedOnce) {
                    fastInitLoggedOnce = true
                    true
                } else {
                    false
                }
            }
        }
        return false
    }

    private fun sleepUntilSafe(targetNs: Long): Boolean {
        if (!isUsable()) return false
        var rc = clock.sleepUntilNs(targetNs, spinThresholdNs)
        if (rc == 0) return isUsable()
        if (rc == ERR_EINTR && isUsable() && clock.nowNs() < targetNs) {
            rc = clock.sleepUntilNs(targetNs, spinThresholdNs)
            if (rc == 0) return isUsable()
        }
        return false
    }

    private fun setIdleUnderLeafLock() {
        coalescerLock.withLock {
            state = State.Idle
            condition.signalAll()
        }
    }

    private fun throwAbortException(message: String): Nothing {
        if (!ops.isAttached()) {
            throw IllegalStateException(message)
        }
        throw IOException(message)
    }

    private fun isClosed(): Boolean = coalescerLock.withLock { closed }

    private fun isUsable(): Boolean = !isClosed() && isStillActive() && ops.isAttached()

    companion object {
        const val FAST_INIT_BAUD_MIN = 4_800
        const val FAST_INIT_BAUD_MAX = 10_600
        const val DEFER_MAX_NS = 75_000_000L
        const val CAPTURE_WINDOW_NS = 65_000_000L
        const val MIN_FAST_INIT_BREAK_NS = 15_000_000L
        const val MAX_FAST_INIT_FRAME_BYTES = 64
        const val BREAK_OFF_OFFSET_NS = 24_950_000L
        const val RX_PURGE_OFFSET_NS = 30_000_000L
        const val RX_ECHO_DRAIN_AFTER_BREAK_OFF_NS = 4_000_000L
        const val RX_PURGE_MAX_OFFSET_NS = 45_000_000L
        const val TX_DRAIN_OFFSET_NS = 45_000_000L
        const val TX_OFFSET_NS = 49_680_000L
        const val SPIN_THRESHOLD_NS = 3_500_000L
        const val MAX_SHIFT_NS = 85_000_000L
        const val POST_SLOW_INIT_RX_CLEAR_GRACE_NS = 40_000_000L
        const val POST_SLOW_INIT_WINDOW_NS = 2_000_000_000L
        const val MIN_SHORT_BREAK_NS = 1_000_000L

        private const val MAX_WAIT_SLICE_NS = 50_000_000L
        private const val ERR_EINTR = -4
    }
}
