package io.github.trespssr.vagwine.usb

import io.github.trespssr.vagwine.model.CableInfo

interface UsbTransport {
    val name: String
    val requiresRoot: Boolean

    suspend fun detectCables(): List<CableInfo>

    fun buildChrootPrepareSnippet(rootfs: String, winePrefix: String): String

    suspend fun release() = Unit
}
