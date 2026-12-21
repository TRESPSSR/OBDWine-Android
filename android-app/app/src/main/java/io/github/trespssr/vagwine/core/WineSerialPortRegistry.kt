package io.github.trespssr.vagwine.core

import java.io.File

object WineSerialPortRegistry {
    private const val SECTION_WINE_PORTS = "Software\\\\Wine\\\\Ports"

    internal fun patchSystemRegCom1(content: String, slavePath: String?): String {
        return if (!slavePath.isNullOrBlank()) {
            val escaped = slavePath.replace("\\", "\\\\").replace("\"", "\\\"")
            val upserts = linkedMapOf("COM1" to escaped)
            WineLocaleManager.patchSection(
                content = content,
                targetSection = SECTION_WINE_PORTS,
                upserts = upserts,
            )
        } else {
            WineLocaleManager.patchSection(
                content = content,
                targetSection = SECTION_WINE_PORTS,
                upserts = LinkedHashMap(),
                removeKeys = setOf("COM1"),
            )
        }
    }

    fun syncCom1Port(
        prefixDir: File,
        slavePath: String?,
        onBeforeWrite: (() -> Unit)? = null,
        onLog: (String) -> Unit,
    ): Boolean {
        val systemReg = File(prefixDir, "system.reg")
        if (!systemReg.isFile) return false
        val orig = systemReg.readText(Charsets.UTF_8)
        if (patchSystemRegCom1(orig, slavePath) == orig) return false

        onBeforeWrite?.invoke()

        val fresh = systemReg.readText(Charsets.UTF_8)
        val next = patchSystemRegCom1(fresh, slavePath)
        if (next == fresh) return false

        WineLocaleManager.writeTextPreservingMode(systemReg, next)
        if (!slavePath.isNullOrBlank()) {
            onLog("[usb] Synced Wine COM1 port -> $slavePath")
        } else {
            onLog("[usb] Cleared stale Wine COM1 port mapping")
        }
        return true
    }
}
