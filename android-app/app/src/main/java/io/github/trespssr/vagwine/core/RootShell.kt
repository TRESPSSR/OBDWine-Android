package io.github.trespssr.vagwine.core

import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class ShellResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
)

class RootShell {
    @Volatile
    private var cachedSuArgs: List<String>? = null

    fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    suspend fun detectSuArgs(): List<String>? = withContext(Dispatchers.IO) {
        cachedSuArgs?.let { return@withContext it }
        val candidates = listOf(
            listOf("su", "-mm"),
            listOf("su", "-M"),
            listOf("su"),
        )
        for (candidate in candidates) {
            try {
                val proc = ProcessBuilder(candidate + listOf("-c", "id -u"))
                    .redirectErrorStream(true)
                    .start()
                val out = proc.inputStream.bufferedReader().readText().trim()
                val ok = proc.waitFor(5, TimeUnit.SECONDS) && proc.exitValue() == 0 && out == "0"
                if (ok) {
                    cachedSuArgs = candidate
                    return@withContext candidate
                }
                proc.destroyForcibly()
            } catch (_: Exception) {
                // Try next su flag variant.
            }
        }
        null
    }

    suspend fun exec(script: String, timeoutSeconds: Long = 30L): ShellResult = withContext(Dispatchers.IO) {
        val su = detectSuArgs()
            ?: return@withContext ShellResult(1, "", "Root access via su is not granted.")
        val wrapped = "export PATH=\"/system/bin:/vendor/bin:/data/adb/ksu/bin:\$PATH\"\n$script"
        val proc = ProcessBuilder(su + listOf("-c", wrapped)).start()
        val stdout = StringBuilder()
        val stderr = StringBuilder()
        val outThread = Thread {
            runCatching {
                proc.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { stdout.appendLine(it) }
                }
            }
        }.apply { isDaemon = true }
        val errThread = Thread {
            runCatching {
                proc.errorStream.bufferedReader().useLines { lines ->
                    lines.forEach { stderr.appendLine(it) }
                }
            }
        }.apply { isDaemon = true }
        outThread.start()
        errThread.start()
        val finished = proc.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        if (!finished) {
            proc.destroyForcibly()
            runCatching { proc.inputStream.close() }
            runCatching { proc.errorStream.close() }
            outThread.join(1000)
            errThread.join(1000)
            return@withContext ShellResult(124, stdout.toString(), "Command timed out after ${timeoutSeconds}s")
        }
        outThread.join(2000)
        errThread.join(2000)
        ShellResult(proc.exitValue(), stdout.toString(), stderr.toString())
    }

    suspend fun execStreaming(
        script: String,
        onProcessStarted: ((Process) -> Unit)? = null,
        onLine: (String) -> Unit,
    ): Int = withContext(Dispatchers.IO) {
        val su = detectSuArgs() ?: run {
            onLine("[vcds] ERROR: Root access via su is not granted.")
            return@withContext 1
        }
        val wrapped = "export PATH=\"/system/bin:/vendor/bin:/data/adb/ksu/bin:\$PATH\"\n$script"
        val proc = ProcessBuilder(su + listOf("-c", wrapped))
            .redirectErrorStream(true)
            .start()
        onProcessStarted?.invoke(proc)
        runCatching {
            BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    onLine(line)
                }
            }
        }
        proc.waitFor()
    }

    suspend fun readFileHead(path: String, maxBytes: Int = 4096): ByteArray? = withContext(Dispatchers.IO) {
        val su = detectSuArgs() ?: return@withContext null
        val cmd = "head -c $maxBytes ${shellQuote(path)}"
        val proc = ProcessBuilder(su + listOf("-c", cmd)).start()
        val baos = ByteArrayOutputStream()
        val buf = ByteArray(1024)
        runCatching {
            proc.inputStream.use { input ->
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    baos.write(buf, 0, read)
                }
            }
        }
        if (!proc.waitFor(5, TimeUnit.SECONDS) || proc.exitValue() != 0) {
            proc.destroyForcibly()
            return@withContext null
        }
        val result = baos.toByteArray()
        if (result.isEmpty()) null else result
    }
}
