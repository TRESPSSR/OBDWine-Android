package io.github.trespssr.vagwine.core

import android.content.Context
import androidx.annotation.VisibleForTesting
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

object LogRepository {
    data class LogEntry(val id: Long, val text: String)

    private const val MAX_LINES = 4000
    private const val MAX_DISK_QUEUE = 16384
    private const val MAX_LOG_BYTES = 5L * 1024L * 1024L
    private const val STARTUP_TAIL_BYTES = 64L * 1024L
    private const val UI_PUBLISH_INTERVAL_MS = 100L
    private const val UI_PUBLISH_INTERVAL_NS = UI_PUBLISH_INTERVAL_MS * 1_000_000L
    private const val DISK_FLUSH_LINE_THRESHOLD = 64
    private const val DISK_FLUSH_INTERVAL_NS = 100L * 1_000_000L

    private val lock = Object()
    private val uiPublishLock = Any()
    private val timeFormat: ThreadLocal<SimpleDateFormat> = ThreadLocal.withInitial {
        SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    }
    private val buffer = ArrayDeque<LogEntry>(MAX_LINES)
    private val pendingDiskLines = ArrayDeque<String>()
    private val pendingBarriers = ArrayList<CountDownLatch>()
    private val _entries = MutableStateFlow<List<LogEntry>>(emptyList())
    private val _lines = MutableStateFlow<List<String>>(emptyList())

    @Volatile
    private var logFile: File? = null
    private var backupFile: File? = null
    private var writerRunning = false
    private var writerThread: Thread? = null
    private var writerWaiting = false
    private var shutdownRequested = false
    private var clearPending = false
    private var clearGeneration: Long = 0L
    private var nextSeq: Long = 1L
    private var bufferVersion: Long = 0L
    private var lastSnapshottedEntriesVersion: Long = 0L
    private var lastSnapshottedLinesVersion: Long = 0L
    private var publishedEntriesVersion: Long = 0L
    private var publishedLinesVersion: Long = 0L

    val entries: StateFlow<List<LogEntry>> = _entries.asStateFlow()
    val lines: StateFlow<List<String>> = _lines.asStateFlow()

    fun init(context: Context) {
        initInDir(File(context.filesDir, "logs"))
    }

    @VisibleForTesting
    internal fun initForTest(logDir: File) {
        initInDir(logDir)
    }

    private fun initInDir(dir: File) {
        synchronized(lock) {
            if (logFile != null) return
            dir.mkdirs()
            val latest = File(dir, "session-latest.log")
            val backup = File(dir, "session-prev.log")
            logFile = latest
            backupFile = backup
            shutdownRequested = false
            val initialLoadGen = clearGeneration
            if (!writerRunning) {
                writerRunning = true
                writerThread = Thread({ writerLoop(latest, backup, initialLoadGen) }, "vagwine-log-writer").apply {
                    isDaemon = true
                    start()
                }
            }
        }
    }

    fun sessionLogFile(context: Context): File {
        init(context)
        flushSync()
        return logFile ?: File(File(context.filesDir, "logs"), "session-latest.log")
    }

    fun append(tag: String, message: String) {
        val stamp = timeFormat.get()!!.format(Date())
        appendRaw("[$stamp][$tag] $message")
    }

    fun appendRaw(line: String) {
        var entriesSnap: List<LogEntry>? = null
        var linesSnap: List<String>? = null
        var snapVersion = 0L
        synchronized(lock) {
            if (buffer.size >= MAX_LINES) {
                buffer.removeFirst()
            }
            buffer.addLast(LogEntry(id = nextSeq++, text = line))
            bufferVersion++
            if (writerRunning) {
                if (pendingDiskLines.size >= MAX_DISK_QUEUE) {
                    pendingDiskLines.removeFirst()
                }
                pendingDiskLines.addLast(line)
                if (writerWaiting) {
                    lock.notifyAll()
                }
            } else {
                snapVersion = bufferVersion
                if (_entries.subscriptionCount.value > 0) {
                    entriesSnap = buffer.toList()
                    lastSnapshottedEntriesVersion = snapVersion
                }
                if (_lines.subscriptionCount.value > 0) {
                    linesSnap = buffer.map { it.text }
                    lastSnapshottedLinesVersion = snapVersion
                }
            }
        }
        if (entriesSnap != null || linesSnap != null) {
            publishUi(entriesSnap, linesSnap, snapVersion)
        }
    }

    fun syncUiSnapshot() {
        var entriesSnap: List<LogEntry>? = null
        var linesSnap: List<String>? = null
        var snapVersion = 0L
        synchronized(lock) {
            snapVersion = bufferVersion
            if (bufferVersion > lastSnapshottedEntriesVersion) {
                entriesSnap = buffer.toList()
                lastSnapshottedEntriesVersion = snapVersion
            }
            if (bufferVersion > lastSnapshottedLinesVersion && _lines.subscriptionCount.value > 0) {
                linesSnap = buffer.map { it.text }
                lastSnapshottedLinesVersion = snapVersion
            }
        }
        if (entriesSnap != null || linesSnap != null) {
            publishUi(entriesSnap, linesSnap, snapVersion)
        }
    }

    fun flushSync(timeoutMs: Long = 2000L) {
        val latch = CountDownLatch(1)
        var entriesSnap: List<LogEntry>? = null
        var linesSnap: List<String>? = null
        var snapVersion = 0L
        val waitOnWriter = synchronized(lock) {
            snapVersion = bufferVersion
            if (bufferVersion > lastSnapshottedEntriesVersion && _entries.subscriptionCount.value > 0) {
                entriesSnap = buffer.toList()
                lastSnapshottedEntriesVersion = snapVersion
            }
            if (bufferVersion > lastSnapshottedLinesVersion && _lines.subscriptionCount.value > 0) {
                linesSnap = buffer.map { it.text }
                lastSnapshottedLinesVersion = snapVersion
            }
            if (!writerRunning || writerThread?.isAlive != true) {
                false
            } else {
                pendingBarriers.add(latch)
                lock.notifyAll()
                true
            }
        }
        if (entriesSnap != null || linesSnap != null) {
            publishUi(entriesSnap, linesSnap, snapVersion)
        }
        if (waitOnWriter) {
            runCatching { latch.await(timeoutMs, TimeUnit.MILLISECONDS) }
        }
    }

    fun recentLines(count: Int = 250): List<String> = synchronized(lock) {
        buffer.takeLast(count).map { it.text }
    }

    fun clear() {
        val latch = CountDownLatch(1)
        val clearVersion: Long
        val fileToTruncate: File?
        val waitOnWriter = synchronized(lock) {
            clearGeneration++
            buffer.clear()
            pendingDiskLines.clear()
            bufferVersion++
            clearVersion = bufferVersion
            lastSnapshottedEntriesVersion = clearVersion
            lastSnapshottedLinesVersion = clearVersion
            if (!writerRunning || writerThread?.isAlive != true) {
                fileToTruncate = logFile
                false
            } else {
                fileToTruncate = null
                clearPending = true
                pendingBarriers.add(latch)
                lock.notifyAll()
                true
            }
        }
        publishUi(emptyList(), emptyList(), clearVersion)
        fileToTruncate?.let { f -> runCatching { f.writeText("", Charsets.UTF_8) } }
        if (waitOnWriter) {
            runCatching { latch.await(2000L, TimeUnit.MILLISECONDS) }
        }
    }

    fun snapshotText(): String {
        flushSync()
        return synchronized(lock) {
            if (buffer.isEmpty()) {
                ""
            } else {
                buildString(buffer.size * 64) {
                    for (entry in buffer) {
                        append(entry.text)
                        append('\n')
                    }
                }
            }
        }
    }

    @VisibleForTesting
    internal fun resetForTest() {
        val threadToJoin: Thread?
        synchronized(lock) {
            shutdownRequested = true
            threadToJoin = writerThread
            lock.notifyAll()
        }
        if (threadToJoin != null && threadToJoin !== Thread.currentThread()) {
            runCatching { threadToJoin.join(2000L) }
        }
        synchronized(lock) {
            buffer.clear()
            pendingDiskLines.clear()
            val leftoverBarriers = pendingBarriers.toList()
            pendingBarriers.clear()
            leftoverBarriers.forEach { it.countDown() }
            logFile = null
            backupFile = null
            writerRunning = false
            writerThread = null
            writerWaiting = false
            shutdownRequested = false
            clearPending = false
            clearGeneration = 0L
            nextSeq = 1L
            bufferVersion = 0L
            lastSnapshottedEntriesVersion = 0L
            lastSnapshottedLinesVersion = 0L
        }
        synchronized(uiPublishLock) {
            publishedEntriesVersion = 0L
            publishedLinesVersion = 0L
            _entries.value = emptyList()
            _lines.value = emptyList()
        }
    }

    private fun publishUi(
        entriesSnapshot: List<LogEntry>?,
        linesSnapshot: List<String>?,
        snapshotVersion: Long,
    ) {
        synchronized(uiPublishLock) {
            if (entriesSnapshot != null && snapshotVersion > publishedEntriesVersion) {
                publishedEntriesVersion = snapshotVersion
                _entries.value = entriesSnapshot
            }
            if (linesSnapshot != null && snapshotVersion > publishedLinesVersion) {
                publishedLinesVersion = snapshotVersion
                _lines.value = linesSnapshot
            }
        }
    }

    private fun readTailLines(file: File, maxLines: Int = 400): List<String> {
        if (!file.isFile) return emptyList()
        return runCatching {
            val len = file.length()
            if (len <= 0L) return@runCatching emptyList()
            val startOffset = (len - STARTUP_TAIL_BYTES).coerceAtLeast(0L)
            val toRead = (len - startOffset).toInt().coerceAtMost(STARTUP_TAIL_BYTES.toInt())
            val buf = ByteArray(toRead)
            var got = 0
            RandomAccessFile(file, "r").use { raf ->
                if (startOffset > 0L) raf.seek(startOffset)
                while (got < toRead) {
                    val n = raf.read(buf, got, toRead - got)
                    if (n <= 0) break
                    got += n
                }
            }
            if (got <= 0) return@runCatching emptyList()
            val text = String(buf, 0, got, Charsets.UTF_8)
            val lines = text.split('\n').map { it.trimEnd('\r') }
            val trimmed = if (startOffset > 0L && lines.size > 1) lines.drop(1) else lines
            trimmed.filter { it.isNotEmpty() }.takeLast(maxLines)
        }.getOrDefault(emptyList())
    }

    private fun writerLoop(latest: File, backup: File, initialLoadGen: Long) {
        var writer: BufferedWriter? = null
        var unflushedLines = 0
        var lastFlushNs = System.nanoTime()
        var hasPublishedUi = false
        var lastUiPublishNs = 0L

        fun closeWriter() {
            runCatching { writer?.close() }
            writer = null
            unflushedLines = 0
        }

        fun ensureWriter(): BufferedWriter? {
            if (writer != null) return writer
            return runCatching {
                latest.parentFile?.mkdirs()
                BufferedWriter(OutputStreamWriter(FileOutputStream(latest, true), Charsets.UTF_8), 32 * 1024)
            }.getOrNull().also { writer = it }
        }

        try {
            rotateIfOversized(latest, backup)
            val initialTail = readTailLines(latest, 400)
            if (initialTail.isNotEmpty()) {
                var entriesSnap: List<LogEntry>? = null
                var linesSnap: List<String>? = null
                var snapVersion = 0L
                synchronized(lock) {
                    if (clearGeneration == initialLoadGen && !shutdownRequested) {
                        val existingTexts = buffer.map { it.text }
                        buffer.clear()
                        val combined = (initialTail + existingTexts).takeLast(MAX_LINES)
                        combined.forEach { buffer.addLast(LogEntry(id = nextSeq++, text = it)) }
                        bufferVersion++
                        snapVersion = bufferVersion
                        if (_entries.subscriptionCount.value > 0) {
                            entriesSnap = buffer.toList()
                            lastSnapshottedEntriesVersion = snapVersion
                        }
                        if (_lines.subscriptionCount.value > 0) {
                            linesSnap = buffer.map { it.text }
                            lastSnapshottedLinesVersion = snapVersion
                        }
                    }
                }
                if (entriesSnap != null || linesSnap != null) {
                    publishUi(entriesSnap, linesSnap, snapVersion)
                    hasPublishedUi = true
                    lastUiPublishNs = System.nanoTime()
                }
            }
            var writtenBytes = if (latest.isFile) latest.length() else 0L

            while (true) {
                val batch = ArrayList<String>(128)
                val barriers = ArrayList<CountDownLatch>(4)
                var doClear = false
                var shouldExit = false
                var needsIdleFlush = false
                var entriesSnap: List<LogEntry>? = null
                var linesSnap: List<String>? = null
                var snapVersion = 0L

                synchronized(lock) {
                    while (true) {
                        if (
                            unflushedLines > 0 &&
                            pendingDiskLines.isEmpty() &&
                            pendingBarriers.isEmpty() &&
                            !clearPending &&
                            !shutdownRequested
                        ) {
                            needsIdleFlush = true
                            break
                        }
                        val wantsEntries = _entries.subscriptionCount.value > 0 &&
                            bufferVersion > lastSnapshottedEntriesVersion
                        val wantsLines = _lines.subscriptionCount.value > 0 &&
                            bufferVersion > lastSnapshottedLinesVersion
                        val hasWork = pendingDiskLines.isNotEmpty() ||
                            pendingBarriers.isNotEmpty() ||
                            clearPending ||
                            shutdownRequested ||
                            wantsEntries ||
                            wantsLines
                        if (hasWork) break
                        writerWaiting = true
                        try {
                            lock.wait()
                        } catch (_: InterruptedException) {
                            // Re-check loop predicates.
                        } finally {
                            writerWaiting = false
                        }
                    }

                    val nowNs = System.nanoTime()
                    val uiDue = !hasPublishedUi || (nowNs - lastUiPublishNs) >= UI_PUBLISH_INTERVAL_NS
                    if (
                        !shutdownRequested &&
                        !needsIdleFlush &&
                        pendingDiskLines.isEmpty() &&
                        pendingBarriers.isEmpty() &&
                        !clearPending &&
                        !uiDue
                    ) {
                        val remMs = ((UI_PUBLISH_INTERVAL_NS - (nowNs - lastUiPublishNs)) + 999_999L) / 1_000_000L
                        if (remMs > 0L) {
                            writerWaiting = true
                            try {
                                lock.wait(remMs)
                            } catch (_: InterruptedException) {
                                // Re-check.
                            } finally {
                                writerWaiting = false
                            }
                        }
                    }

                    doClear = clearPending
                    clearPending = false
                    shouldExit = shutdownRequested
                    while (pendingDiskLines.isNotEmpty()) {
                        batch.add(pendingDiskLines.removeFirst())
                    }
                    if (pendingBarriers.isNotEmpty()) {
                        barriers.addAll(pendingBarriers)
                        pendingBarriers.clear()
                    }

                    val publishNowNs = System.nanoTime()
                    val canPublishUi = !hasPublishedUi ||
                        (publishNowNs - lastUiPublishNs) >= UI_PUBLISH_INTERVAL_NS ||
                        barriers.isNotEmpty() ||
                        shouldExit
                    if (canPublishUi) {
                        snapVersion = bufferVersion
                        if (_entries.subscriptionCount.value > 0 && bufferVersion > lastSnapshottedEntriesVersion) {
                            entriesSnap = buffer.toList()
                            lastSnapshottedEntriesVersion = snapVersion
                        }
                        if (_lines.subscriptionCount.value > 0 && bufferVersion > lastSnapshottedLinesVersion) {
                            linesSnap = buffer.map { it.text }
                            lastSnapshottedLinesVersion = snapVersion
                        }
                        if (entriesSnap != null || linesSnap != null) {
                            hasPublishedUi = true
                            lastUiPublishNs = publishNowNs
                        }
                    }
                }

                if (doClear) {
                    closeWriter()
                    runCatching { FileOutputStream(latest, false).close() }
                    writtenBytes = 0L
                    lastFlushNs = System.nanoTime()
                }

                if (batch.isNotEmpty()) {
                    runCatching {
                        val out = ensureWriter()
                        if (out != null) {
                            for (line in batch) {
                                out.write(line)
                                out.newLine()
                                writtenBytes += line.length.toLong() + 1L
                                unflushedLines++
                            }
                            val flushNowNs = System.nanoTime()
                            val shouldFlush = unflushedLines >= DISK_FLUSH_LINE_THRESHOLD ||
                                (flushNowNs - lastFlushNs) >= DISK_FLUSH_INTERVAL_NS ||
                                barriers.isNotEmpty() ||
                                shouldExit
                            if (shouldFlush) {
                                out.flush()
                                unflushedLines = 0
                                lastFlushNs = flushNowNs
                            }
                            if (writtenBytes >= MAX_LOG_BYTES) {
                                out.flush()
                                unflushedLines = 0
                                lastFlushNs = flushNowNs
                                closeWriter()
                                rotateIfOversized(latest, backup)
                                writtenBytes = if (latest.isFile) latest.length() else 0L
                            }
                        }
                    }.onFailure {
                        closeWriter()
                    }
                } else if (unflushedLines > 0 && (needsIdleFlush || barriers.isNotEmpty() || shouldExit)) {
                    runCatching {
                        writer?.flush()
                        unflushedLines = 0
                        lastFlushNs = System.nanoTime()
                    }.onFailure {
                        closeWriter()
                    }
                }

                if (entriesSnap != null || linesSnap != null) {
                    publishUi(entriesSnap, linesSnap, snapVersion)
                }

                for (latch in barriers) {
                    latch.countDown()
                }

                if (shouldExit) break
            }
        } finally {
            closeWriter()
            synchronized(lock) {
                if (writerThread === Thread.currentThread()) {
                    writerRunning = false
                    writerThread = null
                }
                writerWaiting = false
                val remaining = pendingBarriers.toList()
                pendingBarriers.clear()
                remaining.forEach { it.countDown() }
            }
        }
    }

    private fun rotateIfOversized(current: File, backup: File) {
        if (current.isFile && current.length() >= MAX_LOG_BYTES) {
            runCatching {
                if (backup.exists()) backup.delete()
                current.renameTo(backup)
            }
        }
    }
}
