package io.github.trespssr.vagwine.usb

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection

/**
 * Extension hook for cables/loaders that require direct FTDI D2XX transfers instead of Wine `COM1`
 * serial VCP emulation.
 *
 * Pattern (`libusb` Android + `brentr/wineftd2xx`): open the device via Android `UsbManager`, pass
 * [UsbDeviceConnection.getFileDescriptor] into native `libusb_wrap_sys_device(ctx, fd)` with
 * `LIBUSB_OPTION_NO_DEVICE_DISCOVERY`, and route D2XX calls through `ftd2xx.dll.so`.
 */
interface FtdiD2xxTransport {
    fun attachDeviceConnection(device: UsbDevice, connection: UsbDeviceConnection): Int
    fun detach(handle: Int)
}

class PlaceholderFtdiD2xxTransport : FtdiD2xxTransport {
    override fun attachDeviceConnection(device: UsbDevice, connection: UsbDeviceConnection): Int {
        throw UnsupportedOperationException(
            "Direct libusb_wrap_sys_device + ftd2xx.dll.so is optional; FTDI VCP cables use FtdiPtyUsbTransport (COM1) by default.",
        )
    }

    override fun detach(handle: Int) = Unit
}
