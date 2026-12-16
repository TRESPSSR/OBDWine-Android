package io.github.trespssr.vagwine.core

import android.content.Context
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

object LogRepository {
    private const val MAX_LINES = 4000
    private const val MAX_DISK_QUEUE = 16384
    private const val MAX_LOG_BYTES = 5L * 1024L * 1024L
    private const val UI_PUBLISH_INTERVAL_MS = 100L

    private val lock = Object()
    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val buffer = ArrayDeque<String>(MAX_LINES)
    private val pendingDiskLines = ArrayDeque<String>()
    private val pendingBarriers = ArrayList<CountDownLatch>()
    private val _lines = MutableStateFlow<List<String>>(emptyList())

    @Volatile
    private var logFile: File? = null
    private var backupFile: File? = null
    private var writerRunning = false
    private var writerThread: Thread? = null
    private var uiDirty = false
    private var clearPending = false

    val lines: StateFlow<List<String>> = _lines.asStateFlow()

    fun init(context: Context) {
        synchronized(lock) {
            if (logFile != null) return
            val dir = File(context.filesDir, "logs").apply { mkdirs() }
            val latest = File(dir, "session-latest.log")
            val backup = File(dir, "session-prev.log")
            rotateIfOversized(latest, backup)
            logFile = latest
            backupFile = backup
            if (buffer.isEmpty() && latest.isFile) {
                runCatching {
                    latest.readLines(Charsets.UTF_8).takeLast(400).forEach { line ->
                        buffer.addLast(line)
                    }
                    _lines.value = buffer.toList()
                }
            }
            if (!writerRunning) {
                writerRunning = true
                writerThread = Thread({ writerLoop(latest, backup) }, "vagwine-log-writer").apply {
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
        val stamp = synchronized(timeFormat) { timeFormat.format(Date()) }
        appendRaw("[$stamp][$tag] $message")
    }

    fun appendRaw(line: String) {
        synchronized(lock) {
            if (buffer.size >= MAX_LINES) {
                buffer.removeFirst()
            }
            buffer.addLast(line)
            if (writerRunning) {
                if (pendingDiskLines.size >= MAX_DISK_QUEUE) {
                    pendingDiskLines.removeFirst()
                }
                pendingDiskLines.addLast(line)
                uiDirty = true
                lock.notifyAll()
            } else {
                _lines.value = buffer.toList()
                uiDirty = false
            }
        }
    }

    fun flushSync(timeoutMs: Long = 2000L) {
        val latch = CountDownLatch(1)
        val waitOnWriter = synchronized(lock) {
            if (uiDirty) {
                _lines.value = buffer.toList()
                uiDirty = false
            }
            if (!writerRunning || writerThread?.isAlive != true) {
                false
            } else {
                pendingBarriers.add(latch)
                lock.notifyAll()
                true
            }
        }
        if (waitOnWriter) {
            runCatching { latch.await(timeoutMs, TimeUnit.MILLISECONDS) }
        }
    }

    fun recentLines(count: Int = 250): List<String> = synchronized(lock) {
        buffer.takeLast(count)
    }

    fun clear() {
        val latch = CountDownLatch(1)
        val waitOnWriter = synchronized(lock) {
            buffer.clear()
            pendingDiskLines.clear()
            uiDirty = false
            _lines.value = emptyList()
            if (!writerRunning || writerThread?.isAlive != true) {
                logFile?.let { f -> runCatching { f.writeText("", Charsets.UTF_8) } }
                false
            } else {
                clearPending = true
                pendingBarriers.add(latch)
                lock.notifyAll()
                true
            }
        }
        if (waitOnWriter) {
            runCatching { latch.await(2000L, TimeUnit.MILLISECONDS) }
        }
    }

    fun snapshotText(): String {
        flushSync()
        return synchronized(lock) {
            buffer.joinToString(separator = "\n", postfix = if (buffer.isEmpty()) "" else "\n")
        }
    }

    private fun writerLoop(latest: File, backup: File) {
        var writer: BufferedWriter? = null
        var writtenBytes = if (latest.isFile) latest.length() else 0L
        var lastUiPublishMs = 0L

        fun closeWriter() {
            runCatching { writer?.close() }
            writer = null
        }

        fun ensureWriter(): BufferedWriter? {
            if (writer != null) return writer
            return runCatching {
                latest.parentFile?.mkdirs()
                BufferedWriter(OutputStreamWriter(FileOutputStream(latest, true), Charsets.UTF_8), 32 * 1024)
            }.getOrNull().also { writer = it }
        }

        while (true) {
            val batch = ArrayList<String>(128)
            val barriers = ArrayList<CountDownLatch>(4)
            var doClear = false
            var uiSnapshot: List<String>? = null

            synchronized(lock) {
                while (
                    pendingDiskLines.isEmpty() &&
                    pendingBarriers.isEmpty() &&
                    !clearPending &&
                    !uiDirty
                ) {
                    runCatching { lock.wait(UI_PUBLISH_INTERVAL_MS) }
                }

                val waitUntil = System.currentTimeMillis()
                if (
                    pendingDiskLines.isEmpty() &&
                    pendingBarriers.isEmpty() &&
                    !clearPending &&
                    uiDirty &&
                    (waitUntil - lastUiPublishMs) < UI_PUBLISH_INTERVAL_MS
                ) {
                    val rem = UI_PUBLISH_INTERVAL_MS - (waitUntil - lastUiPublishMs)
                    if (rem > 0) {
                        runCatching { lock.wait(rem) }
                    }
                }

                doClear = clearPending
                clearPending = false
                while (pendingDiskLines.isNotEmpty()) {
                    batch.add(pendingDiskLines.removeFirst())
                }
                if (pendingBarriers.isNotEmpty()) {
                    barriers.addAll(pendingBarriers)
                    pendingBarriers.clear()
                }
                val now = System.currentTimeMillis()
                if (uiDirty && ((now - lastUiPublishMs) >= UI_PUBLISH_INTERVAL_MS || barriers.isNotEmpty() || batch.isEmpty())) {
                    uiSnapshot = buffer.toList()
                    uiDirty = false
                    lastUiPublishMs = now
                }
            }

            if (doClear) {
                closeWriter()
                runCatching { FileOutputStream(latest, false).close() }
                writtenBytes = 0L
            }

            if (batch.isNotEmpty()) {
                runCatching {
                    val out = ensureWriter()
                    if (out != null) {
                        for (line in batch) {
                            out.write(line)
                            out.newLine()
                            writtenBytes += line.length.toLong() + 1L
                        }
                        out.flush()
                        if (writtenBytes >= MAX_LOG_BYTES) {
                            closeWriter()
                            rotateIfOversized(latest, backup)
                            writtenBytes = if (latest.isFile) latest.length() else 0L
                        }
                    }
                }.onFailure {
                    closeWriter()
                }
            }

            if (uiSnapshot != null) {
                _lines.value = uiSnapshot!!
            }

            for (latch in barriers) {
                latch.countDown()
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
