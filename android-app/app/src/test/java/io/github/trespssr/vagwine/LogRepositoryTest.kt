package io.github.trespssr.vagwine

import io.github.trespssr.vagwine.core.LogRepository
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class LogRepositoryTest {
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        LogRepository.resetForTest()
        tempDir = Files.createTempDirectory("vagwine-log-repo-test").toFile()
    }

    @After
    fun tearDown() {
        LogRepository.resetForTest()
        tempDir.deleteRecursively()
    }

    @Test
    fun `append and appendRaw respect max lines with monotonic ids`() {
        LogRepository.initForTest(tempDir)
        LogRepository.append("usb", "hello")
        LogRepository.appendRaw("[raw] line")
        LogRepository.flushSync()
        LogRepository.syncUiSnapshot()

        val initial = LogRepository.entries.value
        assertEquals(2, initial.size)
        assertTrue(
            "Expected timestamped tagged line, got: ${initial[0].text}",
            Regex("""^\[\d{2}:\d{2}:\d{2}\.\d{3}]\[usb] hello$""").matches(initial[0].text),
        )
        assertEquals("[raw] line", initial[1].text)
        assertTrue(initial[1].id > initial[0].id)

        for (i in 0 until 4500) {
            LogRepository.appendRaw("line-$i")
        }
        LogRepository.flushSync()
        LogRepository.syncUiSnapshot()

        val bounded = LogRepository.entries.value
        assertEquals(4000, bounded.size)
        assertEquals("line-500", bounded.first().text)
        assertEquals("line-4499", bounded.last().text)
        for (i in 1 until bounded.size) {
            assertTrue("IDs must strictly increase at $i", bounded[i].id > bounded[i - 1].id)
        }

        val recent = LogRepository.recentLines(5)
        assertEquals(listOf("line-4495", "line-4496", "line-4497", "line-4498", "line-4499"), recent)

        val snapshot = LogRepository.snapshotText()
        assertTrue(snapshot.endsWith("\n"))
        assertEquals(4000, snapshot.trimEnd('\n').split('\n').size)
    }

    @Test
    fun `clear empties buffer, flows, and disk file while keeping monotonic ids`() {
        LogRepository.initForTest(tempDir)
        LogRepository.appendRaw("before-clear-1")
        LogRepository.appendRaw("before-clear-2")
        LogRepository.flushSync()
        LogRepository.syncUiSnapshot()

        val preClearLastId = LogRepository.entries.value.last().id
        val logFile = File(tempDir, "session-latest.log")
        assertTrue(logFile.isFile && logFile.length() > 0L)

        LogRepository.clear()
        assertTrue(LogRepository.recentLines().isEmpty())
        assertTrue(LogRepository.entries.value.isEmpty())
        assertTrue(LogRepository.lines.value.isEmpty())
        assertEquals("", LogRepository.snapshotText())
        assertEquals(0L, logFile.length())

        LogRepository.appendRaw("after-clear")
        LogRepository.flushSync()
        LogRepository.syncUiSnapshot()

        val after = LogRepository.entries.value
        assertEquals(1, after.size)
        assertEquals("after-clear", after[0].text)
        assertTrue(after[0].id > preClearLastId)
    }

    @Test
    fun `unobserved stateflows skip snapshots until syncUiSnapshot or subscription`() {
        LogRepository.initForTest(tempDir)
        for (i in 0 until 20) {
            LogRepository.appendRaw("msg-$i")
        }
        LogRepository.flushSync()

        assertTrue(LogRepository.entries.value.isEmpty())
        assertTrue(LogRepository.lines.value.isEmpty())

        LogRepository.syncUiSnapshot()
        assertEquals(20, LogRepository.entries.value.size)
        assertTrue(LogRepository.lines.value.isEmpty())

        val gotLines = CountDownLatch(1)
        val observed = AtomicReference<List<String>>(emptyList())
        runBlocking {
            val job = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                LogRepository.lines.collect { list ->
                    if (list.size == 20) {
                        observed.set(list)
                        gotLines.countDown()
                    }
                }
            }
            try {
                LogRepository.syncUiSnapshot()
                assertTrue("Timed out waiting for lines collector", gotLines.await(2000L, TimeUnit.MILLISECONDS))
                assertEquals("msg-0", observed.get().first())
                assertEquals("msg-19", observed.get().last())
            } finally {
                job.cancel()
            }
        }
    }

    @Test
    fun `active collectors receive writerLoop updates`() {
        LogRepository.initForTest(tempDir)
        val entriesReady = CountDownLatch(1)
        val linesReady = CountDownLatch(1)
        val latestEntries = AtomicReference<List<LogRepository.LogEntry>>(emptyList())
        val latestLines = AtomicReference<List<String>>(emptyList())
        runBlocking {
            val entriesJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                LogRepository.entries.collect { list ->
                    if (list.size == 50) {
                        latestEntries.set(list)
                        entriesReady.countDown()
                    }
                }
            }
            val linesJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                LogRepository.lines.collect { list ->
                    if (list.size == 50) {
                        latestLines.set(list)
                        linesReady.countDown()
                    }
                }
            }
            try {
                for (i in 0 until 50) {
                    LogRepository.appendRaw("live-$i")
                }
                LogRepository.flushSync()
                assertTrue(entriesReady.await(2000L, TimeUnit.MILLISECONDS))
                assertTrue(linesReady.await(2000L, TimeUnit.MILLISECONDS))
                assertEquals(latestLines.get(), latestEntries.get().map { it.text })
            } finally {
                entriesJob.cancel()
                linesJob.cancel()
            }
        }
    }

    @Test
    fun `concurrent multi-thread append and flushSync complete without deadlock`() {
        LogRepository.initForTest(tempDir)
        val threadCount = 8
        val linesPerThread = 200
        val expectedTotal = threadCount * linesPerThread
        val startGate = CountDownLatch(1)
        val collectorDone = CountDownLatch(1)
        val linePattern = Regex("""^\[\d{2}:\d{2}:\d{2}\.\d{3}]\[t\d+] msg-\d+$""")

        runBlocking {
            val collectorJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                LogRepository.entries.collect { list ->
                    if (list.size == expectedTotal) {
                        collectorDone.countDown()
                    }
                }
            }
            try {
                val workers = (0 until threadCount).map { tid ->
                    Thread({
                        startGate.await()
                        for (i in 0 until linesPerThread) {
                            LogRepository.append("t$tid", "msg-$i")
                            if (i % 25 == 0) {
                                LogRepository.flushSync(timeoutMs = 2000L)
                            }
                        }
                    }, "log-test-worker-$tid").apply { start() }
                }
                startGate.countDown()
                for (worker in workers) {
                    worker.join(10_000L)
                    assertFalse("Worker ${worker.name} hung/deadlocked", worker.isAlive)
                }
                LogRepository.flushSync(timeoutMs = 2000L)
                assertTrue(collectorDone.await(2000L, TimeUnit.MILLISECONDS))
            } finally {
                collectorJob.cancel()
            }
        }

        val entries = LogRepository.entries.value
        assertEquals(expectedTotal, entries.size)
        val uniqueIds = HashSet<Long>(expectedTotal * 2)
        for (i in entries.indices) {
            assertTrue("Duplicate id ${entries[i].id}", uniqueIds.add(entries[i].id))
            if (i > 0) {
                assertTrue(entries[i].id > entries[i - 1].id)
            }
            assertTrue("Corrupted formatted line: ${entries[i].text}", linePattern.matches(entries[i].text))
        }
        val persisted = File(tempDir, "session-latest.log").readLines(Charsets.UTF_8)
        assertEquals(expectedTotal, persisted.size)
    }

    @Test
    fun `flushSync persists small batches and reloads tail after resetForTest`() {
        LogRepository.initForTest(tempDir)
        for (i in 0 until 10) {
            LogRepository.appendRaw("persisted-$i")
        }
        LogRepository.flushSync()

        val logFile = File(tempDir, "session-latest.log")
        assertEquals((0 until 10).map { "persisted-$it" }, logFile.readLines(Charsets.UTF_8))

        LogRepository.resetForTest()
        assertTrue(LogRepository.entries.value.isEmpty())
        assertTrue(LogRepository.lines.value.isEmpty())
        assertTrue(LogRepository.recentLines().isEmpty())

        LogRepository.initForTest(tempDir)
        LogRepository.flushSync()
        LogRepository.syncUiSnapshot()

        val reloaded = LogRepository.entries.value
        assertEquals((0 until 10).map { "persisted-$it" }, reloaded.map { it.text })
        for (i in 1 until reloaded.size) {
            assertTrue(reloaded[i].id > reloaded[i - 1].id)
        }
    }

    @Test
    fun `appendRaw before init skips unobserved snapshots and updates observed entries`() {
        LogRepository.appendRaw("pre-init-1")
        assertTrue(LogRepository.entries.value.isEmpty())
        assertTrue(LogRepository.lines.value.isEmpty())
        assertEquals(listOf("pre-init-1"), LogRepository.recentLines())

        val gotEntry = CountDownLatch(1)
        runBlocking {
            val job = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                LogRepository.entries.collect { list ->
                    if (list.size == 2) {
                        gotEntry.countDown()
                    }
                }
            }
            try {
                LogRepository.appendRaw("pre-init-2")
                assertTrue(gotEntry.await(2000L, TimeUnit.MILLISECONDS))
                assertEquals(listOf("pre-init-1", "pre-init-2"), LogRepository.entries.value.map { it.text })
            } finally {
                job.cancel()
            }
        }
    }
}
