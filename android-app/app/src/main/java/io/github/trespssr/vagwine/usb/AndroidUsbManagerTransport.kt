package io.github.trespssr.vagwine.usb

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import io.github.trespssr.vagwine.core.CableCatalog
import io.github.trespssr.vagwine.model.CableInfo
import io.github.trespssr.vagwine.model.CableType
import io.github.trespssr.vagwine.model.LaunchMode
import io.github.trespssr.vagwine.model.TransportSource

class AndroidUsbManagerTransport(
    context: Context,
) : UsbTransport {
    private val usbManager = context.getSystemService(UsbManager::class.java)

    override val name: String = "Android UsbManager (Non-root FTDI PTY / HID Broker)"
    override val requiresRoot: Boolean = false

    val customProbeTableEntries: List<Pair<Int, Int>> = CableCatalog.allKnownVidPids()

    override suspend fun detectCables(): List<CableInfo> {
        val manager = usbManager ?: return emptyList()
        return manager.deviceList.values.mapNotNull { device ->
            val spec = CableCatalog.lookup(device.vendorId, device.productId)
            val isGenericHid = spec == null && hasHidInterface(device)
            if (spec == null && !isGenericHid) return@mapNotNull null

            CableInfo(
                vendorId = device.vendorId,
                productId = device.productId,
                productName = device.productName?.takeIf { it.isNotBlank() }
                    ?: spec?.defaultName
                    ?: "USB HID Interface",
                cableType = spec?.type ?: CableType.STM32_HID,
                transportSource = TransportSource.USB_MANAGER,
                recommendedMode = spec?.mode ?: LaunchMode.HID_HELPER,
                deviceNode = if (manager.hasPermission(device)) {
                    "${device.deviceName} (permitted)"
                } else {
                    "${device.deviceName} (needs USB permission)"
                },
            )
        }
    }

    fun findMatchingUsbDevices(): List<UsbDevice> {
        val manager = usbManager ?: return emptyList()
        return manager.deviceList.values.filter { device ->
            CableCatalog.lookup(device.vendorId, device.productId) != null || hasHidInterface(device)
        }
    }

    fun findDeviceForCable(cable: CableInfo): UsbDevice? {
        val manager = usbManager ?: return null
        return manager.deviceList.values.firstOrNull {
            it.vendorId == cable.vendorId && it.productId == cable.productId
        }
    }

    fun hasPermission(device: UsbDevice): Boolean = usbManager?.hasPermission(device) == true

    fun openDeviceConnection(device: UsbDevice): UsbDeviceConnection? {
        val manager = usbManager ?: return null
        if (!manager.hasPermission(device)) return null
        return manager.openDevice(device)
    }

    override fun buildChrootPrepareSnippet(rootfs: String, winePrefix: String): String = ":"

    companion object {
        fun hasHidInterface(device: UsbDevice): Boolean {
            for (i in 0 until device.interfaceCount) {
                if (device.getInterface(i).interfaceClass == UsbConstants.USB_CLASS_HID) return true
            }
            return false
        }
    }
}
