package io.github.trespssr.vagwine.usb

import io.github.trespssr.vagwine.model.CableInfo

interface UsbTransport {
    val name: String

    suspend fun detectCables(): List<CableInfo>

    suspend fun release() = Unit
}
