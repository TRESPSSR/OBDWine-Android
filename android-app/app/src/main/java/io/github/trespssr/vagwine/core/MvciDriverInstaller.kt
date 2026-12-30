package io.github.trespssr.vagwine.core

import android.content.Context
import io.github.trespssr.vagwine.model.AppSettings
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object MvciDriverInstaller {
    const val DRIVER_REL_DIR = "drive_c/Program Files (x86)/XHorse Electronics/MVCI Driver for TOYOTA TIS"
    const val DRIVER_DLL_NAME = "MVCI32.dll"
    const val WINDOWS_DLL_PATH =
        "C:\\Program Files (x86)\\XHorse Electronics\\MVCI Driver for TOYOTA TIS\\MVCI32.dll"
    const val REG_SUBKEY_WOW64 =
        "HKEY_LOCAL_MACHINE\\Software\\Wow6432Node\\PassThruSupport.04.04\\XHorse - MVCI"

    fun driverDir(prefixDir: File): File = File(prefixDir, DRIVER_REL_DIR)

    fun driverDllFile(prefixDir: File): File = File(driverDir(prefixDir), DRIVER_DLL_NAME)

    fun isInstalledInPrefix(prefixDir: File): Boolean {
        val dll = driverDllFile(prefixDir)
        if (!dll.isFile || dll.length() < 4096L) return false
        val systemReg = File(prefixDir, "system.reg")
        if (!systemReg.isFile) return false
        return runCatching {
            systemReg.useLines { lines ->
                lines.any { line ->
                    line.contains("PassThruSupport.04.04", ignoreCase = true) &&
                        line.contains("XHorse - MVCI", ignoreCase = true)
                }
            }
        }.getOrDefault(false)
    }

    fun isInstalled(context: Context, settings: AppSettings): Boolean =
        isInstalledInPrefix(BionicRuntimeBootstrapper.winePrefixDir(context, settings))

    internal fun buildInstallRegContent(): String {
        val escapedDll = WINDOWS_DLL_PATH.replace("\\", "\\\\")
        return buildString {
            append("Windows Registry Editor Version 5.00\r\n\r\n")
            append("[$REG_SUBKEY_WOW64]\r\n")
            append("\"Name\"=\"XHorse - MVCI\"\r\n")
            append("\"Vendor\"=\"XHorse ELECTRONICS Co., Ltd. (Open-Source Shim)\"\r\n")
            append("\"FunctionLibrary\"=\"$escapedDll\"\r\n")
            append("\"APIVersion\"=\"04.04\"\r\n")
            append("\"ProductVersion\"=\"1.1.0\"\r\n")
            append("\"ProtocolsSupported\"=\"J1850VPW:1, J1850PWM:1, CAN:1, ISO9141:1, ISO14230:1, ISO15765:1\"\r\n")
            append("\"J1850VPW\"=dword:00000001\r\n")
            append("\"J1850PWM\"=dword:00000001\r\n")
            append("\"ISO9141\"=dword:00000001\r\n")
            append("\"ISO14230\"=dword:00000001\r\n")
            append("\"CAN\"=dword:00000001\r\n")
            append("\"ISO15765\"=dword:00000001\r\n")
            append("\"SCI_A_ENGINE\"=dword:00000000\r\n")
            append("\"SCI_A_TRANS\"=dword:00000000\r\n")
            append("\"SCI_B_ENGINE\"=dword:00000000\r\n")
            append("\"SCI_B_TRANS\"=dword:00000000\r\n\r\n")
            append("[$REG_SUBKEY_WOW64\\Parameter]\r\n")
            append("\"Baudrate\"=dword:0001c200\r\n")
            append("\"Comport\"=dword:00000001\r\n")
            append("\"USBDescription\"=\"M-VCI\"\r\n")
            append("\"UseD2XX\"=dword:00000000\r\n")
        }
    }

    internal fun buildRemoveRegContent(): String =
        "Windows Registry Editor Version 5.00\r\n\r\n[-$REG_SUBKEY_WOW64]\r\n"

    private fun toWindowsZPath(unixPath: String): String =
        "Z:" + unixPath.replace('/', '\\')

    suspend fun install(
        context: Context,
        settings: AppSettings,
        onProgress: (String) -> Unit,
        onLog: (String) -> Unit,
    ): Boolean = withContext(Dispatchers.IO) {
        if (!BionicRuntimeBootstrapper.isRuntimeReady(context, settings)) {
            onLog("[j2534] ERROR: Install Wine runtime before registering MVCI driver")
            onProgress("Failed: Wine runtime not ready")
            return@withContext false
        }
        val tmpReg = File(BionicRuntimeBootstrapper.tmpDir(context), "vagwine-mvci-install.reg")
        try {
            onProgress("Installing open-source MVCI J2534 driver...")
            val wineDir = BionicRuntimeBootstrapper.wineDir(context, settings)
            val prefixDir = BionicRuntimeBootstrapper.winePrefixDir(context, settings)
            BionicRuntimeBootstrapper.extractShims(context, wineDir)
            val shim = File(wineDir, "vagwine-shims/win32/mvci32.dll")
            if (!shim.isFile) {
                error("Bundled mvci32.dll shim not found at ${shim.absolutePath}")
            }
            val targetDll = driverDllFile(prefixDir)
            WineRuntimeUtils.writeBytesAtomicallyIfChanged(targetDll, shim.readBytes(), executable = true)
            onLog("[j2534] Installed ${targetDll.absolutePath} (${shim.length()} bytes)")

            BionicArm64ecEngine.stopAllProcesses(context, settings)
            tmpReg.parentFile?.mkdirs()
            tmpReg.writeText(buildInstallRegContent(), Charsets.US_ASCII)
            val rc = BionicArm64ecEngine.runWineCommand(
                context = context,
                settings = settings,
                wineArgs = listOf("regedit", "/S", toWindowsZPath(tmpReg.absolutePath)),
                timeoutMs = 60_000L,
                onLog = onLog,
            )
            BionicArm64ecEngine.waitWineserver(context, settings, 15_000L, onLog)
            if (rc != 0) {
                error("regedit exited with code $rc")
            }
            onLog("[j2534] Registered XHorse - MVCI J2534 provider")
            true
        } catch (t: Throwable) {
            onLog("[j2534] MVCI driver install failed: ${t.message}")
            onProgress("Failed: ${t.message}")
            false
        } finally {
            if (tmpReg.exists()) tmpReg.delete()
        }
    }

    suspend fun remove(
        context: Context,
        settings: AppSettings,
        onLog: (String) -> Unit,
    ): Boolean = withContext(Dispatchers.IO) {
        val tmpReg = File(BionicRuntimeBootstrapper.tmpDir(context), "vagwine-mvci-remove.reg")
        try {
            BionicArm64ecEngine.stopAllProcesses(context, settings)
            if (BionicRuntimeBootstrapper.isRuntimeReady(context, settings)) {
                tmpReg.parentFile?.mkdirs()
                tmpReg.writeText(buildRemoveRegContent(), Charsets.US_ASCII)
                val rc = BionicArm64ecEngine.runWineCommand(
                    context = context,
                    settings = settings,
                    wineArgs = listOf("regedit", "/S", toWindowsZPath(tmpReg.absolutePath)),
                    timeoutMs = 30_000L,
                    onLog = onLog,
                )
                onLog("[j2534] Removed MVCI registry entry (rc=$rc)")
                BionicArm64ecEngine.waitWineserver(context, settings, 15_000L, onLog)
            }
            val prefixDir = BionicRuntimeBootstrapper.winePrefixDir(context, settings)
            val dll = driverDllFile(prefixDir)
            if (dll.exists()) dll.delete()
            val dir = driverDir(prefixDir)
            if (dir.isDirectory && dir.list().isNullOrEmpty()) dir.delete()
            true
        } catch (t: Throwable) {
            onLog("[j2534] MVCI driver removal failed: ${t.message}")
            false
        } finally {
            if (tmpReg.exists()) tmpReg.delete()
        }
    }
}
