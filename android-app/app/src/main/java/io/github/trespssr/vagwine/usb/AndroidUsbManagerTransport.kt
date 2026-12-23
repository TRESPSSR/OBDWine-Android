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

    val customProbeTableEntries: List<Pair<Int, Int>> = CableCatalog.allKnownVidPids()

    override suspend fun detectCables(): List<CableInfo> {
        val manager = usbManager ?: return emptyList()
        return findMatchingUsbDevices().mapNotNull { device ->
            val spec = CableCatalog.lookup(device.vendorId, device.productId)
            val hidMode = isHidDevice(device, spec)
            val genericFtdi = isGenericFtdiDevice(device, spec)
            if (!shouldIncludeUsbDevice(device.vendorId, device.productId, hidMode, genericFtdi)) return@mapNotNull null
            val cableType = when {
                hidMode -> CableType.STM32_HID
                genericFtdi -> CableType.FTDI_SERIAL
                else -> spec!!.type
            }
            val recommendedMode = when {
                spec != null && hidMode && spec.type != CableType.STM32_HID -> LaunchMode.HID_HELPER
                spec != null -> spec.mode
                genericFtdi -> LaunchMode.DIRECT_EXE
                else -> LaunchMode.HID_HELPER
            }

            CableInfo(
                vendorId = device.vendorId,
                productId = device.productId,
                productName = runCatching { device.productName }.getOrNull()?.takeIf { it.isNotBlank() }
                    ?: spec?.defaultName
                    ?: if (genericFtdi) {
                        "FTDI USB Interface (%04X)".format(device.productId)
                    } else {
                        "USB HID Interface"
                    },
                cableType = cableType,
                transportSource = TransportSource.USB_MANAGER,
                recommendedMode = recommendedMode,
                deviceNode = if (manager.hasPermission(device)) {
                    "${device.deviceName} (permitted)"
                } else {
                    "${device.deviceName} (needs USB permission)"
                },
                needsPermission = !manager.hasPermission(device),
            )
        }
    }

    fun findMatchingUsbDevices(): List<UsbDevice> {
        val manager = usbManager ?: return emptyList()
        val allDevices = manager.deviceList.values
        val primaryDevices = allDevices.filter { dev ->
            val spec = CableCatalog.lookup(dev.vendorId, dev.productId)
            if (spec != null) {
                // Don't emit catalog STM32_HID devices that are currently in non-HID mode.
                spec.type != CableType.STM32_HID || isHidDevice(dev, spec)
            } else {
                isGenericFtdiDevice(dev, null)
            }
        }
        if (primaryDevices.isNotEmpty()) {
            // When any known diagnostic cable or FTDI interface is present, never probe unknown generic HID peripherals
            // (protects Android car head-unit USB touchscreens and steering-wheel CANBUS controllers).
            return primaryDevices.sortedWith(
                compareByDescending<UsbDevice> { CableCatalog.lookup(it.vendorId, it.productId) != null }
                    .thenBy { it.deviceId },
            )
        }
        return allDevices
            .filter { device ->
                CableCatalog.lookup(device.vendorId, device.productId) == null && isHidDevice(device, null)
            }
            .sortedBy { it.deviceId }
    }

    fun findDeviceForCable(cable: CableInfo): UsbDevice? {
        val manager = usbManager ?: return null
        val matching = manager.deviceList.values.filter {
            it.vendorId == cable.vendorId && it.productId == cable.productId
        }
        if (matching.isEmpty()) return null
        if (matching.size == 1) return matching[0]
        val rawNode = cable.deviceNode?.substringBefore(" (")?.trim()?.takeIf { it.isNotEmpty() }
        if (rawNode != null) {
            matching.firstOrNull { it.deviceName == rawNode }?.let { return it }
            rawNode.toIntOrNull()?.let { id ->
                matching.firstOrNull { it.deviceId == id }?.let { return it }
            }
        }
        return matching.minByOrNull { it.deviceId }
    }

    fun hasPermission(device: UsbDevice): Boolean = usbManager?.hasPermission(device) == true

    fun openDeviceConnection(device: UsbDevice): UsbDeviceConnection? {
        val manager = usbManager ?: return null
        if (!manager.hasPermission(device)) return null
        return manager.openDevice(device)
    }

    companion object {
        internal fun shouldIncludeUsbDevice(
            vendorId: Int,
            productId: Int,
            hidMode: Boolean,
            genericFtdi: Boolean = false,
        ): Boolean {
            val spec = CableCatalog.lookup(vendorId, productId)
            if (spec?.type == CableType.STM32_HID && !hidMode) return false
            if (spec == null && !hidMode && !genericFtdi) return false
            return true
        }

        private fun hasExcludedNonDiagnosticClass(device: UsbDevice): Boolean {
            for (i in 0 until device.interfaceCount) {
                val cls = device.getInterface(i).interfaceClass
                // Ignore composite hubs, audio DACs/headsets, printers, mass storage, and video devices.
                if (cls == UsbConstants.USB_CLASS_AUDIO ||
                    cls == UsbConstants.USB_CLASS_PRINTER ||
                    cls == UsbConstants.USB_CLASS_MASS_STORAGE ||
                    cls == UsbConstants.USB_CLASS_HUB ||
                    cls == UsbConstants.USB_CLASS_VIDEO
                ) {
                    return true
                }
            }
            return false
        }

        fun hasHidInterface(device: UsbDevice): Boolean {
            for (i in 0 until device.interfaceCount) {
                if (device.getInterface(i).interfaceClass == UsbConstants.USB_CLASS_HID) return true
            }
            return false
        }

        fun hasCustomHidInterface(device: UsbDevice): Boolean {
            if (hasExcludedNonDiagnosticClass(device)) return false
            var foundCustomHid = false
            for (i in 0 until device.interfaceCount) {
                val intf = device.getInterface(i)
                if (intf.interfaceClass == UsbConstants.USB_CLASS_HID) {
                    // Reject standard boot keyboards/mice/pointing devices so unrelated peripherals are ignored.
                    if (intf.interfaceProtocol == 1 || intf.interfaceProtocol == 2) {
                        return false
                    }
                    if (intf.interfaceSubclass == 0 && intf.interfaceProtocol == 0) {
                        for (j in 0 until intf.endpointCount) {
                            if (intf.getEndpoint(j).type == UsbConstants.USB_ENDPOINT_XFER_INT) {
                                foundCustomHid = true
                                break
                            }
                        }
                    }
                }
            }
            return foundCustomHid
        }

        fun hasVendorBulkInterface(device: UsbDevice): Boolean {
            for (i in 0 until device.interfaceCount) {
                val intf = device.getInterface(i)
                if (intf.interfaceClass == UsbConstants.USB_CLASS_VENDOR_SPEC) {
                    var hasIn = false
                    var hasOut = false
                    for (j in 0 until intf.endpointCount) {
                        val ep = intf.getEndpoint(j)
                        if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                            if (ep.direction == UsbConstants.USB_DIR_IN) hasIn = true
                            if (ep.direction == UsbConstants.USB_DIR_OUT) hasOut = true
                        }
                    }
                    if (hasIn && hasOut) return true
                }
            }
            return false
        }

        fun isGenericFtdiDevice(
            device: UsbDevice,
            spec: io.github.trespssr.vagwine.core.CableSpec? = CableCatalog.lookup(device.vendorId, device.productId),
        ): Boolean {
            if (spec != null) return false
            if (device.vendorId != 0x0403) return false
            if (hasExcludedNonDiagnosticClass(device)) return false
            if (hasCustomHidInterface(device) && !hasVendorBulkInterface(device)) return false
            return device.interfaceCount == 0 || hasVendorBulkInterface(device)
        }

        fun isHidDevice(device: UsbDevice, spec: io.github.trespssr.vagwine.core.CableSpec? = CableCatalog.lookup(device.vendorId, device.productId)): Boolean {
            if (spec?.type == CableType.STM32_HID) {
                return device.interfaceCount == 0 || hasHidInterface(device)
            }
            if (spec != null) return false
            return hasCustomHidInterface(device) && !hasVendorBulkInterface(device)
        }
    }
}
