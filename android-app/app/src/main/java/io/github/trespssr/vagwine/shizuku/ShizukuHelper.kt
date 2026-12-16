package io.github.trespssr.vagwine.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import io.github.trespssr.vagwine.BuildConfig
import io.github.trespssr.vagwine.model.ShizukuStatus
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku

class ShizukuHelper(private val context: Context) {
    fun queryStatus(lastResult: String = ""): ShizukuStatus {
        val installed = isShizukuAppInstalled()
        val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        val granted = if (alive) {
            runCatching { Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }
                .getOrDefault(false)
        } else {
            false
        }
        return ShizukuStatus(
            installed = installed,
            binderAlive = alive,
            permissionGranted = granted,
            lastResult = lastResult,
        )
    }

    fun requestPermission(requestCode: Int = 9042) {
        runCatching {
            if (Shizuku.pingBinder() && Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                Shizuku.requestPermission(requestCode)
            }
        }
    }

    suspend fun disablePhantomProcessKiller(): ShizukuStatus = withContext(Dispatchers.IO) {
        val status = queryStatus()
        if (!status.binderAlive) {
            return@withContext status.copy(lastResult = "Shizuku binder not running (start Shizuku via Wireless Debugging)")
        }
        if (!status.permissionGranted) {
            requestPermission()
            return@withContext status.copy(lastResult = "Shizuku permission requested; approve prompt and retry")
        }

        val cmd = """
            settings put global settings_enable_monitor_phantom_procs false
            cmd device_config set_sync_disabled_for_tests persistent
            cmd device_config put activity_manager max_phantom_processes 2147483647
            echo "monitor=$(settings get global settings_enable_monitor_phantom_procs) max=$(cmd device_config get activity_manager max_phantom_processes)"
        """.trimIndent()

        val result = runShellViaUserService(cmd)
        queryStatus(lastResult = result)
    }

    private fun runShellViaUserService(command: String): String {
        val future = CompletableFuture<String>()
        val args = Shizuku.UserServiceArgs(
            ComponentName(context.packageName, ShizukuShellService::class.java.name),
        )
            .daemon(false)
            .processNameSuffix("shizuku")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)

        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                val svc = IShizukuShellService.Stub.asInterface(service)
                try {
                    future.complete(svc.exec(command))
                } catch (t: Throwable) {
                    future.complete("Shizuku RPC failed: ${t.message}")
                } finally {
                    runCatching { svc.destroy() }
                    runCatching { Shizuku.unbindUserService(args, this, true) }
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                if (!future.isDone) future.complete("Shizuku UserService disconnected")
            }
        }

        return try {
            Shizuku.bindUserService(args, conn)
            future.get(10, TimeUnit.SECONDS)
        } catch (t: Throwable) {
            runCatching { Shizuku.unbindUserService(args, conn, true) }
            "Shizuku failed: ${t.message}"
        }
    }

    private fun isShizukuAppInstalled(): Boolean {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    "moe.shizuku.privileged.api",
                    PackageManager.PackageInfoFlags.of(0L),
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo("moe.shizuku.privileged.api", 0)
            }
            true
        }.getOrDefault(false)
    }
}
