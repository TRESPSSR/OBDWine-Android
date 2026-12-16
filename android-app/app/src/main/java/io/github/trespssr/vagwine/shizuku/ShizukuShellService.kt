package io.github.trespssr.vagwine.shizuku

import android.content.Context
import android.util.Log
import androidx.annotation.Keep
import java.io.BufferedReader
import java.io.InputStreamReader
import kotlin.system.exitProcess

@Keep
class ShizukuShellService : IShizukuShellService.Stub {
    @Suppress("unused")
    constructor()

    @Suppress("unused")
    constructor(@Suppress("UNUSED_PARAMETER") context: Context)

    override fun destroy() {
        exitProcess(0)
    }

    override fun exec(command: String): String {
        return try {
            val proc = ProcessBuilder("/system/bin/sh", "-c", command)
                .redirectErrorStream(true)
                .start()
            val out = BufferedReader(InputStreamReader(proc.inputStream)).readText()
            val rc = proc.waitFor()
            "rc=$rc\n$out".trim()
        } catch (t: Throwable) {
            Log.e("ShizukuShellService", "exec failed", t)
            "error=${t.message}"
        }
    }
}
