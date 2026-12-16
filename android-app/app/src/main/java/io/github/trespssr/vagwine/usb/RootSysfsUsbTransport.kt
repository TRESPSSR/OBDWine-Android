package io.github.trespssr.vagwine.usb

import io.github.trespssr.vagwine.core.CableCatalog
import io.github.trespssr.vagwine.core.RootShell
import io.github.trespssr.vagwine.model.CableInfo
import io.github.trespssr.vagwine.model.TransportSource

class RootSysfsUsbTransport(
    private val rootShell: RootShell,
) : UsbTransport {
    override val name: String = "Root sysfs / ftdi_sio / hidraw"
    override val requiresRoot: Boolean = true

    override suspend fun detectCables(): List<CableInfo> {
        val script = """
            for dev in /sys/bus/usb/devices/*; do
              [ -f "${'$'}dev/idVendor" ] && [ -f "${'$'}dev/idProduct" ] || continue
              vid="${'$'}(tr -d '\r\n' < "${'$'}dev/idVendor" 2>/dev/null || true)"
              pid="${'$'}(tr -d '\r\n' < "${'$'}dev/idProduct" 2>/dev/null || true)"
              prod="${'$'}(tr -d '\r\n' < "${'$'}dev/product" 2>/dev/null || true)"
              node=""
              for tp in "${'$'}dev"/*/ttyUSB* "${'$'}dev"/ttyUSB*; do
                [ -e "${'$'}tp" ] && { node="/dev/${'$'}{tp##*/}"; break; }
              done
              if [ -z "${'$'}node" ]; then
                for hp in "${'$'}dev"/*/hidraw/hidraw* "${'$'}dev"/*/hidraw*; do
                  [ -e "${'$'}hp" ] && { node="/dev/${'$'}{hp##*/}"; break; }
                done
              fi
              printf '%s|%s|%s|%s\n' "${'$'}vid" "${'$'}pid" "${'$'}prod" "${'$'}node"
            done
        """.trimIndent()
        val result = rootShell.exec(script, timeoutSeconds = 8L)
        if (result.exitCode != 0) return emptyList()

        val found = mutableListOf<CableInfo>()
        for (line in result.stdout.lineSequence()) {
            val parts = line.split('|')
            if (parts.size < 2) continue
            val vid = parts[0].trim().toIntOrNull(16) ?: continue
            val pid = parts[1].trim().toIntOrNull(16) ?: continue
            val spec = CableCatalog.lookup(vid, pid) ?: continue
            val productName = parts.getOrNull(2)?.trim().orEmpty().ifEmpty { spec.defaultName }
            val node = parts.getOrNull(3)?.trim()?.ifEmpty { null }
            found += CableInfo(
                vendorId = vid,
                productId = pid,
                productName = productName,
                cableType = spec.type,
                transportSource = TransportSource.SYSFS,
                recommendedMode = spec.mode,
                deviceNode = node,
            )
        }
        return found
    }

    override fun buildChrootPrepareSnippet(rootfs: String, winePrefix: String): String {
        val qRootfs = rootShell.shellQuote(rootfs)
        val qWinePrefix = rootShell.shellQuote(winePrefix)
        return """
            prepare_usb_devices() {
              local rootfs=$qRootfs
              local wine_prefix=$qWinePrefix
              local dev vid pid usbid id_pair ftdi_found=0 tty_path tty_name="" i
              local ftdi_devs="" ftdi_ids=""

              for dev in /sys/bus/usb/devices/*; do
                [ -f "${'$'}dev/idVendor" ] && [ -f "${'$'}dev/idProduct" ] || continue
                vid="${'$'}(tr -d '\r\n' < "${'$'}dev/idVendor" 2>/dev/null || true)"
                pid="${'$'}(tr -d '\r\n' < "${'$'}dev/idProduct" 2>/dev/null || true)"
                usbid="${'$'}{vid}:${'$'}{pid}"
                case "${'$'}usbid" in
                  0483:a0cb|0483:a00f)
                    printf 'on' > "${'$'}dev/power/control" 2>/dev/null || true
                    printf -- '-1' > "${'$'}dev/power/autosuspend_delay_ms" 2>/dev/null || true
                    printf '[vagwine] Detected STM32 HID cable (%s): USB autosuspend disabled\n' "${'$'}usbid"
                    ;;
                  0403:fa20|0403:fa24|0403:fa30|0403:6001)
                    ftdi_found=1
                    printf 'on' > "${'$'}dev/power/control" 2>/dev/null || true
                    printf -- '-1' > "${'$'}dev/power/autosuspend_delay_ms" 2>/dev/null || true
                    ftdi_devs="${'$'}ftdi_devs ${'$'}dev"
                    id_pair="${'$'}vid:${'$'}pid"
                    case " ${'$'}ftdi_ids " in
                      *" ${'$'}id_pair "*) ;;
                      *) ftdi_ids="${'$'}ftdi_ids ${'$'}id_pair" ;;
                    esac
                    printf '[vagwine] Detected FTDI cable (%s:%s): USB autosuspend disabled\n' "${'$'}vid" "${'$'}pid"
                    ;;
                esac
              done

              if [ "${'$'}ftdi_found" -eq 1 ]; then
                if command -v modprobe >/dev/null 2>&1; then
                  modprobe ftdi_sio 2>/dev/null || true
                fi
                for dev in ${'$'}ftdi_devs; do
                  for tty_path in "${'$'}dev"/*/ttyUSB* "${'$'}dev"/ttyUSB*; do
                    if [ -e "${'$'}tty_path" ]; then
                      tty_name="${'$'}{tty_path##*/}"
                      break 2
                    fi
                  done
                done
                if [ -z "${'$'}tty_name" ] && [ -w /sys/bus/usb-serial/drivers/ftdi_sio/new_id ]; then
                  for id_pair in ${'$'}ftdi_ids; do
                    if printf '%s %s\n' "${'$'}{id_pair%:*}" "${'$'}{id_pair#*:}" > /sys/bus/usb-serial/drivers/ftdi_sio/new_id 2>/dev/null; then
                      printf '[vagwine] Bound FTDI cable (%s %s) to ftdi_sio\n' "${'$'}{id_pair%:*}" "${'$'}{id_pair#*:}"
                    fi
                  done
                  i=0
                  while [ "${'$'}i" -lt 10 ] && [ -z "${'$'}tty_name" ]; do
                    sleep 0.2
                    for dev in ${'$'}ftdi_devs; do
                      for tty_path in "${'$'}dev"/*/ttyUSB* "${'$'}dev"/ttyUSB*; do
                        if [ -e "${'$'}tty_path" ]; then
                          tty_name="${'$'}{tty_path##*/}"
                          break 2
                        fi
                      done
                    done
                    i=${'$'}((i + 1))
                  done
                fi
                if [ -z "${'$'}tty_name" ] && [ -e /dev/ttyUSB0 ]; then
                  tty_name="ttyUSB0"
                fi
                if [ -n "${'$'}tty_name" ] && [ -e "/dev/${'$'}tty_name" ]; then
                  mkdir -p "${'$'}rootfs${'$'}wine_prefix/dosdevices"
                  ln -sfn "/dev/${'$'}tty_name" "${'$'}rootfs${'$'}wine_prefix/dosdevices/com1"
                  printf '[vagwine] Mapped Wine COM1 -> /dev/%s\n' "${'$'}tty_name"
                fi
              fi
            }
            prepare_usb_devices
        """.trimIndent()
    }
}
