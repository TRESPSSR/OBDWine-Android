package io.github.trespssr.vagwine.core

import io.github.trespssr.vagwine.model.AppSettings
import io.github.trespssr.vagwine.model.LaunchMode

data class LaunchScriptConfig(
    val settings: AppSettings,
    val effectiveMode: LaunchMode,
    val x11SocketDir: String,
    val displayNumber: Int = 0,
    val precomputedNoDynarec: String? = null,
    val installerExeHostPath: String? = null,
    val ftdiBrokerPort: Int? = null,
    val ftdiDebug: Boolean = false,
    val ftdiShimWin32HostPath: String? = null,
    val ftdiShimWin64HostPath: String? = null,
    val usbPrepareSnippet: String,
    val sessionLeaseId: String = "android-app",
)

object ChrootScriptBuilder {
    val BLOCKED_DOMAINS = listOf(
        "ross-tech.com",
        "www.ross-tech.com",
        "update.ross-tech.com",
        "updates.ross-tech.com",
        "update-server.ross-tech.com",
        "download.ross-tech.com",
        "vcds.ross-tech.com",
        "ross-tech.de",
        "www.ross-tech.de",
    )

    private const val HOSTS_BEGIN = "# BEGIN VCDS-TERMUX-BLOCK"
    private const val HOSTS_END = "# END VCDS-TERMUX-BLOCK"

    private fun q(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    private fun commonMountHelpers(rootfs: String, wineDir: String): String = """
        ROOTFS=${q(rootfs.trimEnd('/'))}
        WINE_DIR=${q(wineDir)}
        RUN_DIR="${'$'}ROOTFS/.vcds-run"
        HOSTS_BEGIN=${q(HOSTS_BEGIN)}
        HOSTS_END=${q(HOSTS_END)}

        is_mounted() {
          awk -v t="${'$'}1" '${'$'}2 == t { found=1; exit } END { exit !found }' /proc/mounts
        }

        umount_target() {
          local target="${'$'}1"
          is_mounted "${'$'}target" || return 0
          umount "${'$'}target" 2>/dev/null && return 0
          sleep 0.2
          umount "${'$'}target" 2>/dev/null || umount -l "${'$'}target" 2>/dev/null || printf '[vcds] WARNING: Failed to unmount %s\n' "${'$'}target" >&2
        }

        unmount_mountpoint_all() {
          local target="${'$'}1" pass=0
          while is_mounted "${'$'}target" && [ "${'$'}pass" -lt 6 ]; do
            umount_target "${'$'}target"
            pass=${'$'}((pass + 1))
          done
        }

        unmount_all_rootfs_mounts() {
          local pass=0 target targets
          [ -d "${'$'}ROOTFS" ] || return 0
          while [ "${'$'}pass" -lt 6 ]; do
            targets="${'$'}(awk -v p="${'$'}ROOTFS" '${'$'}2 == p || index(${'$'}2, p "/") == 1 { print length(${'$'}2), ${'$'}2 }' /proc/mounts 2>/dev/null | sort -rn | cut -d' ' -f2- || true)"
            [ -z "${'$'}targets" ] && return 0
            printf '%s\n' "${'$'}targets" | while IFS= read -r target; do
              [ -n "${'$'}target" ] || continue
              umount_target "${'$'}target"
            done
            pass=${'$'}((pass + 1))
          done
        }

        MOUNT_LOCK_HELD=0

        acquire_mount_lock() {
          local lock_dir="${'$'}RUN_DIR/mount.lock.d" owner tries=0
          while ! mkdir "${'$'}lock_dir" 2>/dev/null; do
            owner=""
            [ -r "${'$'}lock_dir/pid" ] && owner="${'$'}(tr -d '\r\n' < "${'$'}lock_dir/pid" 2>/dev/null || true)"
            if [ -n "${'$'}owner" ]; then
              case "${'$'}owner" in
                *[!0-9]*) owner="" ;;
              esac
              if [ -z "${'$'}owner" ] || ! kill -0 "${'$'}owner" 2>/dev/null; then
                rm -rf "${'$'}lock_dir" 2>/dev/null || true
                continue
              fi
            elif [ "${'$'}tries" -ge 5 ]; then
              rm -rf "${'$'}lock_dir" 2>/dev/null || true
              continue
            fi
            tries=${'$'}((tries + 1))
            if [ "${'$'}tries" -ge 50 ]; then
              rm -rf "${'$'}lock_dir" 2>/dev/null || true
              mkdir "${'$'}lock_dir" 2>/dev/null || true
              break
            fi
            sleep 0.2
          done
          printf '%s\n' "${'$'}${'$'}" > "${'$'}lock_dir/pid" 2>/dev/null || true
          MOUNT_LOCK_HELD=1
        }

        release_mount_lock() {
          local lock_dir="${'$'}RUN_DIR/mount.lock.d"
          [ "${'$'}MOUNT_LOCK_HELD" -eq 1 ] || return 0
          MOUNT_LOCK_HELD=0
          rm -rf "${'$'}lock_dir" 2>/dev/null || true
        }

        kill_rootfs_orphans() {
          local skip_pids=" ${'$'}${'$'} " cur="${'$'}${'$'}" depth=0 ppid stat_tail
          local root_pids pid still_alive=0 kill_list=""

          while [ "${'$'}depth" -lt 32 ] && [ -r "/proc/${'$'}cur/stat" ]; do
            stat_tail="${'$'}(sed 's/.*) //' "/proc/${'$'}cur/stat" 2>/dev/null || true)"
            ppid="${'$'}(printf '%s\n' "${'$'}stat_tail" | awk '{print ${'$'}2}' 2>/dev/null || true)"
            case "${'$'}ppid" in
              ''|*[!0-9]*|0|1) break ;;
            esac
            skip_pids="${'$'}{skip_pids}${'$'}ppid "
            cur="${'$'}ppid"
            depth=${'$'}((depth + 1))
          done

          root_pids="${'$'}(ls -ld /proc/[0-9]*/root 2>/dev/null | awk -v r="${'$'}ROOTFS" '
            {
              n = split(${'$'}0, a, " -> ")
              if (n == 2 && a[2] == r) {
                split(a[1], b, " ")
                p = b[length(b)]
                sub(/^\/proc\//, "", p)
                sub(/\/root${'$'}/, "", p)
                if (p ~ /^[0-9]+${'$'}/) print p
              }
            }')" || true
          [ -n "${'$'}root_pids" ] || return 0

          for pid in ${'$'}root_pids; do
            [ -n "${'$'}pid" ] || continue
            case "${'$'}skip_pids" in
              *" ${'$'}pid "*) continue ;;
            esac
            kill -TERM "${'$'}pid" 2>/dev/null || true
            kill_list="${'$'}kill_list ${'$'}pid"
          done

          [ -n "${'$'}kill_list" ] || return 0
          sleep 0.3
          for pid in ${'$'}kill_list; do
            if kill -0 "${'$'}pid" 2>/dev/null; then
              kill -KILL "${'$'}pid" 2>/dev/null || true
              still_alive=1
            fi
          done
          [ "${'$'}still_alive" -eq 1 ] && sleep 0.1
          return 0
        }

        prune_dead_leases() {
          local f pid
          [ -d "${'$'}RUN_DIR/leases" ] || return 0
          for f in "${'$'}RUN_DIR/leases"/*; do
            [ -e "${'$'}f" ] || continue
            pid="${'$'}{f##*/}"
            case "${'$'}pid" in
              *[!0-9]*) continue ;;
            esac
            kill -0 "${'$'}pid" 2>/dev/null || rm -f "${'$'}f"
          done
        }

        lease_count() {
          local count=0 f
          [ -d "${'$'}RUN_DIR/leases" ] || { printf '0'; return 0; }
          for f in "${'$'}RUN_DIR/leases"/*; do
            [ -e "${'$'}f" ] && count=${'$'}((count + 1))
          done
          printf '%s' "${'$'}count"
        }

        get_phantom_max() {
          local out=""
          if command -v cmd >/dev/null 2>&1; then
            out="${'$'}(cmd device_config get activity_manager max_phantom_processes 2>/dev/null || true)"
          elif command -v device_config >/dev/null 2>&1; then
            out="${'$'}(device_config get activity_manager max_phantom_processes 2>/dev/null || true)"
          fi
          printf '%s' "${'$'}out" | tr -d '\r\n'
        }

        set_phantom_max() {
          local val="${'$'}1"
          if command -v cmd >/dev/null 2>&1; then
            cmd device_config put activity_manager max_phantom_processes "${'$'}val" >/dev/null 2>&1
          elif command -v device_config >/dev/null 2>&1; then
            device_config put activity_manager max_phantom_processes "${'$'}val" >/dev/null 2>&1
          else
            return 1
          fi
        }

        restore_phantom_guard_locked() {
          local orig
          [ -f "${'$'}RUN_DIR/phantom.orig" ] || return 0
          orig="${'$'}(tr -d '\r\n' < "${'$'}RUN_DIR/phantom.orig")"
          rm -f "${'$'}RUN_DIR/phantom.orig"
          if [ -z "${'$'}orig" ] || [ "${'$'}orig" = "null" ]; then
            cmd device_config delete activity_manager max_phantom_processes >/dev/null 2>&1 || true
          else
            set_phantom_max "${'$'}orig" || true
          fi
        }

        setup_phantom_guard_locked() {
          local orig
          [ -f "${'$'}RUN_DIR/phantom.orig" ] && return 0
          orig="${'$'}(get_phantom_max)"
          printf '%s\n' "${'$'}orig" > "${'$'}RUN_DIR/phantom.orig"
          if set_phantom_max 2147483647; then
            printf '[vcds] Disabled Android phantom process killer for active session\n'
          else
            rm -f "${'$'}RUN_DIR/phantom.orig"
          fi
        }

        write_hosts_block_file() {
          local hf="${'$'}ROOTFS/etc/hosts" tmp
          tmp="${'$'}{hf}.tmp.${'$'}${'$'}"
          if [ -f "${'$'}hf" ]; then
            awk -v b="${'$'}HOSTS_BEGIN" -v e="${'$'}HOSTS_END" '
              ${'$'}0 == b { skip=1; next }
              ${'$'}0 == e { skip=0; next }
              !skip { print }
            ' "${'$'}hf" > "${'$'}tmp"
          else
            : > "${'$'}tmp"
          fi
          grep -qE '^127\.0\.0\.1[[:space:]]+localhost([[:space:]]|${'$'})' "${'$'}tmp" || printf '127.0.0.1 localhost\n' >> "${'$'}tmp"
          grep -qE '^::1[[:space:]]+localhost([[:space:]]|${'$'})' "${'$'}tmp" || printf '::1 localhost\n' >> "${'$'}tmp"
          {
            printf '%s\n' "${'$'}HOSTS_BEGIN"
            ${BLOCKED_DOMAINS.joinToString("\n            ") { "printf '0.0.0.0 %s\\n:: %s\\n' ${q(it)} ${q(it)}" }}
            printf '%s\n' "${'$'}HOSTS_END"
          } >> "${'$'}tmp"
          chmod 0644 "${'$'}tmp"
          mv -f "${'$'}tmp" "${'$'}hf"
        }

        remove_hosts_block_file() {
          local hf="${'$'}ROOTFS/etc/hosts" tmp
          [ -f "${'$'}hf" ] || return 0
          tmp="${'$'}{hf}.tmp.${'$'}${'$'}"
          awk -v b="${'$'}HOSTS_BEGIN" -v e="${'$'}HOSTS_END" '
            ${'$'}0 == b { skip=1; next }
            ${'$'}0 == e { skip=0; next }
            !skip { print }
          ' "${'$'}hf" > "${'$'}tmp"
          chmod 0644 "${'$'}tmp"
          mv -f "${'$'}tmp" "${'$'}hf"
        }

        restore_hosts_guard_locked() {
          if [ -f "${'$'}RUN_DIR/hosts.restore" ]; then
            rm -f "${'$'}RUN_DIR/hosts.restore"
            write_hosts_block_file
            printf '[vcds] Restored Ross-Tech block in %s/etc/hosts\n' "${'$'}ROOTFS"
          fi
        }
    """.trimIndent()

    fun buildPrecleanScript(rootfs: String, wineDir: String = AppSettings.DEFAULT_WINE_DIR): String = """
        ${commonMountHelpers(rootfs, wineDir)}
        [ -d "${'$'}ROOTFS" ] || exit 0
        mkdir -p "${'$'}RUN_DIR/leases"
        acquire_mount_lock
        prune_dead_leases
        if [ "${'$'}(lease_count)" -eq 0 ]; then
          kill_rootfs_orphans
          unmount_all_rootfs_mounts
          restore_phantom_guard_locked
          restore_hosts_guard_locked
        fi
        release_mount_lock
    """.trimIndent()

    fun buildKillScript(
        rootfs: String,
        wineDir: String = AppSettings.DEFAULT_WINE_DIR,
        winePrefix: String = AppSettings.DEFAULT_WINE_PREFIX,
    ): String = """
        ${commonMountHelpers(rootfs, wineDir)}
        [ -d "${'$'}ROOTFS" ] || { printf '[vcds] Chroot not found at %s\n' "${'$'}ROOTFS"; exit 1; }
        mkdir -p "${'$'}RUN_DIR/leases"
        acquire_mount_lock
        if is_mounted "${'$'}ROOTFS/proc"; then
          chroot "${'$'}ROOTFS" /usr/bin/env -i HOME=/root PATH="${'$'}WINE_DIR/bin:/usr/local/bin:/usr/bin:/bin" WINEPREFIX=${q(winePrefix)} WINEARCH=win64 BOX64_NOBANNER=1 BOX64_LOG=0 box64 "${'$'}WINE_DIR/bin/wineserver" -k >/dev/null 2>&1 || true
        fi
        kill_rootfs_orphans
        for f in "${'$'}RUN_DIR/leases"/*; do
          [ -e "${'$'}f" ] && rm -f "${'$'}f"
        done
        unmount_all_rootfs_mounts
        restore_phantom_guard_locked
        restore_hosts_guard_locked
        release_mount_lock
        printf '[vcds] Stopped VCDS chroot processes and cleared mounts under %s\n' "${'$'}ROOTFS"
    """.trimIndent()

    fun buildDetectVcdsFilesScript(
        rootfs: String,
        winePrefix: String = AppSettings.DEFAULT_WINE_PREFIX,
    ): String = """
        ROOTFS=${q(rootfs.trimEnd('/'))}
        WINE_PREFIX=${q(winePrefix)}
        [ -d "${'$'}ROOTFS/etc" ] && [ -x "${'$'}ROOTFS/usr/bin/env" ] || { printf 'ROOTFS=0\n'; exit 0; }
        printf 'ROOTFS=1\n'
        find_ci() {
          local dir="${'$'}1" want="${'$'}(printf '%s' "${'$'}2" | tr '[:upper:]' '[:lower:]')" f
          [ -d "${'$'}ROOTFS${'$'}dir" ] || return 1
          for f in "${'$'}ROOTFS${'$'}dir"/*; do
            [ -f "${'$'}f" ] || continue
            if [ "${'$'}(printf '%s' "${'$'}{f##*/}" | tr '[:upper:]' '[:lower:]')" = "${'$'}want" ]; then
              printf '%s/%s' "${'$'}dir" "${'$'}{f##*/}"
              return 0
            fi
          done
          return 1
        }
        vcds_dir="${'$'}WINE_PREFIX/drive_c/Ross-Tech/VCDS"
        ross="${'$'}WINE_PREFIX/drive_c/Ross-Tech"
        if ! find_ci "${'$'}vcds_dir" "VCDS.exe" >/dev/null 2>&1 && ! find_ci "${'$'}vcds_dir" "VCDS.exeL" >/dev/null 2>&1; then
          for d in "${'$'}ROOTFS${'$'}ross"/VCDS* "${'$'}ROOTFS${'$'}ross"/*; do
            [ -d "${'$'}d" ] || continue
            rel="${'$'}{d#"${'$'}ROOTFS"}"
            if find_ci "${'$'}rel" "VCDS.exe" >/dev/null 2>&1 || find_ci "${'$'}rel" "VCDS.exeL" >/dev/null 2>&1; then
              vcds_dir="${'$'}rel"
              break
            fi
          done
        fi
        printf 'VCDS_DIR=%s\n' "${'$'}vcds_dir"
        find_ci "${'$'}vcds_dir" "VCDS.exe" >/dev/null 2>&1 && printf 'VCDS_EXE=1\n' || printf 'VCDS_EXE=0\n'
        find_ci "${'$'}vcds_dir" "VCDS.exeL" >/dev/null 2>&1 && printf 'VCDS_EXEL=1\n' || printf 'VCDS_EXEL=0\n'
        find_ci "${'$'}vcds_dir" "VCDSLoader.exe" >/dev/null 2>&1 && printf 'VCDS_LOADER=1\n' || printf 'VCDS_LOADER=0\n'
        vii=0
        for vd in "${'$'}WINE_PREFIX/drive_c/Program Files (x86)/VIIPlusLoader" "${'$'}WINE_PREFIX/drive_c/Program Files/VIIPlusLoader" "${'$'}WINE_PREFIX/drive_c/VIIPlusLoader" "${'$'}vcds_dir"; do
          find_ci "${'$'}vd" "VIIPlusLoader.exe" >/dev/null 2>&1 && { vii=1; break; }
        done
        printf 'VIIPLUS=%s\n' "${'$'}vii"
    """.trimIndent()

    fun buildLaunchScript(config: LaunchScriptConfig): String {
        val s = config.settings
        val rootfs = s.normalizedRootfsPath
        val displayStr = ":${config.displayNumber}"
        val allowNetFlag = if (s.allowNet) 1 else 0
        val safeDynarecFlag = if (s.safeDynarec) 1 else 0
        val interpreterFlag = if (s.interpreter) 1 else 0
        val modeArg = config.effectiveMode.id
        val geometry = s.geometryPreset.trim()
        val preNoDynarec = config.precomputedNoDynarec.orEmpty()
        val installerPath = config.installerExeHostPath.orEmpty()
        val ftdiPort = config.ftdiBrokerPort ?: 0
        val ftdiDebugFlag = if (config.ftdiDebug) 1 else 0
        val ftdiShim32 = config.ftdiShimWin32HostPath.orEmpty()
        val ftdiShim64 = config.ftdiShimWin64HostPath.orEmpty()

        return """
            ${commonMountHelpers(rootfs, s.wineDir)}
            WINE_PREFIX=${q(s.winePrefix)}
            X11_DIR=${q(config.x11SocketDir)}
            DISPLAY_NUM=${q(displayStr)}
            DISPLAY_ID=${config.displayNumber}
            ALLOW_NET=$allowNetFlag
            SAFE_DYNAREC=$safeDynarecFlag
            INTERPRETER=$interpreterFlag
            LAUNCH_MODE=${q(modeArg)}
            GEOMETRY=${q(geometry)}
            PRE_NODYNAREC=${q(preNoDynarec)}
            INSTALLER_HOST=${q(installerPath)}
            FTDI_BROKER_PORT=$ftdiPort
            FTDI_DEBUG_FLAG=$ftdiDebugFlag
            FTDI_SHIM_32=${q(ftdiShim32)}
            FTDI_SHIM_64=${q(ftdiShim64)}
            STAGE_DIR=""
            TEMP_APP_LINK=""
            FTDI_SWAP_DIR=""
            BOX64_NODYNAREC_RANGE=""
            TARGET_DIR_ARG=""
            TARGET_FILE_ARG=""

            [ -d "${'$'}ROOTFS/etc" ] && [ -x "${'$'}ROOTFS/usr/bin/env" ] || {
              printf '[vcds] ERROR: Chroot not found at %s\n' "${'$'}ROOTFS" >&2
              exit 1
            }

            find_ci_in_rootfs() {
              local dir="${'$'}1" want_lower f
              want_lower="${'$'}(printf '%s' "${'$'}2" | tr '[:upper:]' '[:lower:]')"
              [ -d "${'$'}ROOTFS${'$'}dir" ] || return 1
              for f in "${'$'}ROOTFS${'$'}dir"/*; do
                [ -f "${'$'}f" ] || continue
                if [ "${'$'}(printf '%s' "${'$'}{f##*/}" | tr '[:upper:]' '[:lower:]')" = "${'$'}want_lower" ]; then
                  printf '%s/%s' "${'$'}dir" "${'$'}{f##*/}"
                  return 0
                fi
              done
              return 1
            }

            detect_vcds_dir() {
              local ross="${'$'}WINE_PREFIX/drive_c/Ross-Tech" d
              if find_ci_in_rootfs "${'$'}ross/VCDS" "VCDS.exe" >/dev/null 2>&1 || find_ci_in_rootfs "${'$'}ross/VCDS" "VCDS.exeL" >/dev/null 2>&1; then
                printf '%s' "${'$'}ross/VCDS"
                return 0
              fi
              for d in "${'$'}ROOTFS${'$'}ross"/VCDS* "${'$'}ROOTFS${'$'}ross"/*; do
                [ -d "${'$'}d" ] || continue
                if find_ci_in_rootfs "${'$'}{d#"${'$'}ROOTFS"}" "VCDS.exe" >/dev/null 2>&1 || find_ci_in_rootfs "${'$'}{d#"${'$'}ROOTFS"}" "VCDS.exeL" >/dev/null 2>&1; then
                  printf '%s' "${'$'}{d#"${'$'}ROOTFS"}"
                  return 0
                fi
              done
              printf '%s' "${'$'}ross/VCDS"
            }

            pe_read_le() {
              local file="${'$'}1" off="${'$'}2" count="${'$'}3" hex
              hex="${'$'}(od -j "${'$'}off" -N "${'$'}count" -An -v -tx1 "${'$'}file" 2>/dev/null | awk -v c="${'$'}count" '{ for (i = 1; i <= NF; i++) a[++n] = ${'$'}i } END { if (n != c) exit 1; for (i = n; i >= 1; i--) printf "%s", a[i] }')" || return 1
              [ "${'$'}{#hex}" -eq "${'$'}((count * 2))" ] || return 1
              printf '%u' "0x${'$'}hex"
            }

            pe_entry_page_range() {
              local file="${'$'}1" mz pe_off sig opt magic ep_rva img_base ep_va page_start
              [ -f "${'$'}file" ] || return 1
              mz="${'$'}(pe_read_le "${'$'}file" 0 2)" || return 1
              [ "${'$'}mz" -eq 23117 ] || return 1
              pe_off="${'$'}(pe_read_le "${'$'}file" 60 4)" || return 1
              [ "${'$'}pe_off" -gt 0 ] || return 1
              sig="${'$'}(pe_read_le "${'$'}file" "${'$'}pe_off" 4)" || return 1
              [ "${'$'}sig" -eq 17744 ] || return 1
              opt=${'$'}((pe_off + 24))
              magic="${'$'}(pe_read_le "${'$'}file" "${'$'}opt" 2)" || return 1
              ep_rva="${'$'}(pe_read_le "${'$'}file" ${'$'}((opt + 16)) 4)" || return 1
              case "${'$'}magic" in
                267) img_base="${'$'}(pe_read_le "${'$'}file" ${'$'}((opt + 28)) 4)" || return 1 ;;
                523) img_base="${'$'}(pe_read_le "${'$'}file" ${'$'}((opt + 24)) 8)" || return 1 ;;
                *) return 1 ;;
              esac
              [ "${'$'}ep_rva" -gt 0 ] || return 1
              ep_va=${'$'}((img_base + ep_rva))
              page_start=${'$'}(( (ep_va / 4096) * 4096 ))
              printf '0x%x-0x%x' "${'$'}page_start" "${'$'}((page_start + 4096))"
            }

            in_chroot() {
              local script="${'$'}1" safeflags=1 strongmem=1 bigblock=0
              set -- \
                "HOME=/root" \
                "TERM=xterm-256color" \
                "PATH=${'$'}WINE_DIR/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin" \
                "DISPLAY=${'$'}DISPLAY_NUM" \
                "WINEPREFIX=${'$'}WINE_PREFIX" \
                "WINEARCH=win64" \
                "WINEDLLOVERRIDES=winemenubuilder.exe=d" \
                "VK_ICD_FILENAMES=/dev/null" \
                "VK_DRIVER_FILES=/dev/null" \
                "LIBGL_ALWAYS_SOFTWARE=1" \
                "BOX64_NOBANNER=1" \
                "BOX64_LOG=0" \
                "VCDS_WINE_DIR=${'$'}WINE_DIR" \
                "VCDS_TARGET_DIR=${'$'}TARGET_DIR_ARG" \
                "VCDS_TARGET_FILE=${'$'}TARGET_FILE_ARG" \
                "VCDS_GEOMETRY=${'$'}GEOMETRY"
              if [ "${'$'}FTDI_BROKER_PORT" -gt 0 ]; then
                set -- "${'$'}@" "VAGWINE_FTDI_PORT=${'$'}FTDI_BROKER_PORT" "VAGWINE_FTDI_DEBUG=${'$'}FTDI_DEBUG_FLAG"
              fi
              if [ "${'$'}SAFE_DYNAREC" -eq 1 ]; then
                safeflags=2
                strongmem=2
                set -- "${'$'}@" "BOX64_DYNAREC_WEAKBARRIER=0"
              fi
              if [ "${'$'}INTERPRETER" -eq 1 ]; then
                set -- "${'$'}@" "BOX64_DYNAREC=0"
              elif [ -n "${'$'}BOX64_NODYNAREC_RANGE" ]; then
                set -- "${'$'}@" "BOX64_NODYNAREC=${'$'}BOX64_NODYNAREC_RANGE"
              fi
              set -- "${'$'}@" "BOX64_DYNAREC_SAFEFLAGS=${'$'}safeflags" "BOX64_DYNAREC_STRONGMEM=${'$'}strongmem" "BOX64_DYNAREC_BIGBLOCK=${'$'}bigblock" "BOX64_DYNAREC_CALLRET=0"
              chroot "${'$'}ROOTFS" /usr/bin/env -i "${'$'}@" /bin/bash -c "${'$'}script"
            }

            release_session() {
              [ -d "${'$'}RUN_DIR" ] || return 0
              release_mount_lock
              acquire_mount_lock
              rm -f "${'$'}RUN_DIR/leases/${'$'}${'$'}"
              prune_dead_leases
              if [ "${'$'}(lease_count)" -eq 0 ]; then
                unmount_all_rootfs_mounts
                restore_phantom_guard_locked
                restore_hosts_guard_locked
              fi
              release_mount_lock
            }

            restore_ftdi_dll_swaps() {
              local base backup orig dst
              [ -n "${'$'}FTDI_SWAP_DIR" ] && [ -d "${'$'}FTDI_SWAP_DIR" ] || return 0
              for base in "RT-USB.dll" "RTUS64.dll"; do
                backup="${'$'}FTDI_SWAP_DIR/${'$'}{base}.vagwine-orig"
                orig="${'$'}(find_ci_in_rootfs "${'$'}{FTDI_SWAP_DIR#"${'$'}ROOTFS"}" "${'$'}base" 2>/dev/null || true)"
                if [ -f "${'$'}backup" ]; then
                  dst="${'$'}ROOTFS${'$'}orig"
                  [ -n "${'$'}orig" ] || dst="${'$'}FTDI_SWAP_DIR/${'$'}base"
                  cp -f "${'$'}backup" "${'$'}dst" 2>/dev/null || true
                  chmod 644 "${'$'}dst" 2>/dev/null || true
                  rm -f "${'$'}backup" 2>/dev/null || true
                elif [ -n "${'$'}orig" ]; then
                  # Created when no original existed: leave or remove only if created marker present
                  if [ -f "${'$'}FTDI_SWAP_DIR/${'$'}{base}.vagwine-created" ]; then
                    rm -f "${'$'}ROOTFS${'$'}orig" "${'$'}FTDI_SWAP_DIR/${'$'}{base}.vagwine-created" 2>/dev/null || true
                  fi
                fi
              done
            }

            cleanup() {
              restore_ftdi_dll_swaps || true
              [ -n "${'$'}TEMP_APP_LINK" ] && rm -f "${'$'}TEMP_APP_LINK" 2>/dev/null || true
              [ -n "${'$'}STAGE_DIR" ] && [ -d "${'$'}STAGE_DIR" ] && rm -rf "${'$'}STAGE_DIR" 2>/dev/null || true
              release_session || true
            }
            trap cleanup EXIT INT TERM

            mkdir -p "${'$'}RUN_DIR/leases" "${'$'}ROOTFS/proc" "${'$'}ROOTFS/sys" "${'$'}ROOTFS/dev" "${'$'}ROOTFS/dev/pts" "${'$'}ROOTFS/dev/shm" "${'$'}ROOTFS/tmp"
            chmod 1777 "${'$'}ROOTFS/tmp" 2>/dev/null || true
            acquire_mount_lock
            prune_dead_leases
            if [ "${'$'}(lease_count)" -eq 0 ]; then
              kill_rootfs_orphans
              unmount_all_rootfs_mounts
            fi
            : > "${'$'}RUN_DIR/leases/${'$'}${'$'}"
            is_mounted "${'$'}ROOTFS/proc"    || mount -t proc proc "${'$'}ROOTFS/proc"
            is_mounted "${'$'}ROOTFS/sys"     || mount -t sysfs sysfs "${'$'}ROOTFS/sys"
            is_mounted "${'$'}ROOTFS/dev"     || mount --bind /dev "${'$'}ROOTFS/dev"
            is_mounted "${'$'}ROOTFS/dev/pts" || mount --bind /dev/pts "${'$'}ROOTFS/dev/pts"
            if ! is_mounted "${'$'}ROOTFS/dev/shm"; then
              mkdir -p "${'$'}ROOTFS/dev/shm"
              mount -t tmpfs -o nosuid,nodev,mode=1777,size=256M tmpfs "${'$'}ROOTFS/dev/shm"
            fi
            if [ -d "${'$'}X11_DIR" ]; then
              if is_mounted "${'$'}ROOTFS/tmp/.X11-unix"; then
                src_id="${'$'}(stat -c '%d:%i' "${'$'}X11_DIR" 2>/dev/null || true)"
                dst_id="${'$'}(stat -c '%d:%i' "${'$'}ROOTFS/tmp/.X11-unix" 2>/dev/null || true)"
                if [ -z "${'$'}src_id" ] || [ "${'$'}src_id" != "${'$'}dst_id" ]; then
                  unmount_mountpoint_all "${'$'}ROOTFS/tmp/.X11-unix"
                fi
              fi
              if ! is_mounted "${'$'}ROOTFS/tmp/.X11-unix"; then
                mkdir -p "${'$'}ROOTFS/tmp/.X11-unix"
                chmod 1777 "${'$'}ROOTFS/tmp/.X11-unix" 2>/dev/null || true
                mount --bind "${'$'}X11_DIR" "${'$'}ROOTFS/tmp/.X11-unix"
              fi
            fi
            setup_phantom_guard_locked
            if [ "${'$'}ALLOW_NET" -eq 1 ]; then
              if [ -f "${'$'}ROOTFS/etc/hosts" ] && grep -qF "${'$'}HOSTS_BEGIN" "${'$'}ROOTFS/etc/hosts" 2>/dev/null; then
                : > "${'$'}RUN_DIR/hosts.restore"
                remove_hosts_block_file
              fi
            else
              if [ ! -f "${'$'}ROOTFS/etc/hosts" ] || ! grep -qF "${'$'}HOSTS_BEGIN" "${'$'}ROOTFS/etc/hosts" 2>/dev/null; then
                write_hosts_block_file
              fi
            fi
            release_mount_lock

            ${config.usbPrepareSnippet}

            chroot_x11_sock="${'$'}ROOTFS/tmp/.X11-unix/X${'$'}DISPLAY_ID"
            if [ ! -S "${'$'}chroot_x11_sock" ]; then
              printf '[vcds] ERROR: X11 socket missing at %s\n' "${'$'}chroot_x11_sock" >&2
              exit 1
            fi

            vcds_dir="${'$'}(detect_vcds_dir)"
            target_exe=""
            if [ -n "${'$'}INSTALLER_HOST" ] && [ -f "${'$'}INSTALLER_HOST" ]; then
              STAGE_DIR="${'$'}ROOTFS/tmp/vcds-stage-${'$'}${'$'}"
              mkdir -p "${'$'}STAGE_DIR"
              cp -f "${'$'}INSTALLER_HOST" "${'$'}STAGE_DIR/${'$'}{INSTALLER_HOST##*/}"
              target_exe="/tmp/vcds-stage-${'$'}${'$'}/${'$'}{INSTALLER_HOST##*/}"
            else
              case "${'$'}LAUNCH_MODE" in
                hid_helper|viiplus)
                  for d in "${'$'}WINE_PREFIX/drive_c/Program Files (x86)/VIIPlusLoader" "${'$'}WINE_PREFIX/drive_c/Program Files/VIIPlusLoader" "${'$'}WINE_PREFIX/drive_c/VIIPlusLoader" "${'$'}vcds_dir"; do
                    target_exe="${'$'}(find_ci_in_rootfs "${'$'}d" "VIIPlusLoader.exe" 2>/dev/null || true)"
                    [ -n "${'$'}target_exe" ] && break
                  done
                  [ -n "${'$'}target_exe" ] || target_exe="${'$'}(find_ci_in_rootfs "${'$'}vcds_dir" "VCDSLoader.exe" 2>/dev/null || true)"
                  ;;
                serial_helper|vcdsloader)
                  target_exe="${'$'}(find_ci_in_rootfs "${'$'}vcds_dir" "VCDSLoader.exe" 2>/dev/null || true)"
                  ;;
              esac
              [ -n "${'$'}target_exe" ] || target_exe="${'$'}(find_ci_in_rootfs "${'$'}vcds_dir" "VCDS.exe" 2>/dev/null || find_ci_in_rootfs "${'$'}vcds_dir" "VCDS.exeL" 2>/dev/null || true)"
            fi

            if [ -z "${'$'}target_exe" ]; then
              printf '[vagwine] ERROR: No target executable or helper found inside %s%s\n' "${'$'}ROOTFS" "${'$'}WINE_PREFIX" >&2
              exit 1
            fi

            target_dir="${'$'}{target_exe%/*}"
            target_file="${'$'}{target_exe##*/}"
            target_lower="${'$'}(printf '%s' "${'$'}target_file" | tr '[:upper:]' '[:lower:]')"

            if [ "${'$'}target_lower" = "vcds.exel" ]; then
              if [ ! -e "${'$'}ROOTFS${'$'}target_dir/VCDS.exe" ]; then
                ln "${'$'}ROOTFS${'$'}target_exe" "${'$'}ROOTFS${'$'}target_dir/VCDS.exe"
                TEMP_APP_LINK="${'$'}ROOTFS${'$'}target_dir/VCDS.exe"
              fi
              target_file="VCDS.exe"
              target_lower="vcds.exe"
            fi

            if { [ "${'$'}target_lower" = "vcdsloader.exe" ] || [ "${'$'}target_lower" = "viiplusloader.exe" ]; } && [ "${'$'}INTERPRETER" -eq 0 ]; then
              if [ -n "${'$'}PRE_NODYNAREC" ]; then
                BOX64_NODYNAREC_RANGE="${'$'}PRE_NODYNAREC"
              else
                vcds_bin="${'$'}(find_ci_in_rootfs "${'$'}target_dir" "VCDS.exe" 2>/dev/null || find_ci_in_rootfs "${'$'}target_dir" "VCDS.exeL" 2>/dev/null || find_ci_in_rootfs "${'$'}vcds_dir" "VCDS.exe" 2>/dev/null || find_ci_in_rootfs "${'$'}vcds_dir" "VCDS.exeL" 2>/dev/null || true)"
                [ -n "${'$'}vcds_bin" ] && BOX64_NODYNAREC_RANGE="${'$'}(pe_entry_page_range "${'$'}ROOTFS${'$'}vcds_bin" 2>/dev/null || true)"
              fi
              [ -n "${'$'}BOX64_NODYNAREC_RANGE" ] && printf '[vagwine] Applying BOX64_NODYNAREC=%s\n' "${'$'}BOX64_NODYNAREC_RANGE"
            fi

            swap_ftdi_dll() {
              local shim_src="${'$'}1" dll_name="${'$'}2" existing dst backup
              [ -n "${'$'}shim_src" ] && [ -f "${'$'}shim_src" ] || return 0
              existing="${'$'}(find_ci_in_rootfs "${'$'}target_dir" "${'$'}dll_name" 2>/dev/null || true)"
              if [ -n "${'$'}existing" ]; then
                dst="${'$'}ROOTFS${'$'}existing"
                backup="${'$'}ROOTFS${'$'}target_dir/${'$'}{dll_name}.vagwine-orig"
                if [ ! -e "${'$'}backup" ]; then
                  cp -f "${'$'}dst" "${'$'}backup"
                fi
              else
                dst="${'$'}ROOTFS${'$'}target_dir/${'$'}dll_name"
                : > "${'$'}ROOTFS${'$'}target_dir/${'$'}{dll_name}.vagwine-created"
              fi
              cp -f "${'$'}shim_src" "${'$'}dst"
              chmod 755 "${'$'}dst"
              chown 0:0 "${'$'}dst"
              printf '[usb] Active FTDI D2XX shim -> %s\n' "${'$'}{dst##*/}"
            }

            if [ "${'$'}FTDI_BROKER_PORT" -gt 0 ]; then
              FTDI_SWAP_DIR="${'$'}ROOTFS${'$'}target_dir"
              swap_ftdi_dll "${'$'}FTDI_SHIM_32" "RT-USB.dll"
              swap_ftdi_dll "${'$'}FTDI_SHIM_64" "RTUS64.dll"
            fi

            TARGET_DIR_ARG="${'$'}target_dir"
            TARGET_FILE_ARG="${'$'}target_file"
            printf '[vagwine] Launching %s (DISPLAY=%s)\n' "${'$'}target_exe" "${'$'}DISPLAY_NUM"
            set +e
            if [ -n "${'$'}GEOMETRY" ]; then
              in_chroot 'cd "${'$'}VCDS_TARGET_DIR" && box64 "${'$'}VCDS_WINE_DIR/bin/wine" explorer "/desktop=VagWine,${'$'}VCDS_GEOMETRY" "${'$'}VCDS_TARGET_FILE"'
            else
              in_chroot 'cd "${'$'}VCDS_TARGET_DIR" && box64 "${'$'}VCDS_WINE_DIR/bin/wine" "${'$'}VCDS_TARGET_FILE"'
            fi
            wine_rc=${'$'}?
            in_chroot 'box64 "${'$'}VCDS_WINE_DIR/bin/wineserver" -w >/dev/null 2>&1 || true'
            set -e
            [ "${'$'}wine_rc" -eq 137 ] && wine_rc=0
            exit "${'$'}wine_rc"
        """.trimIndent()
    }

    fun buildProbeScript(
        settings: AppSettings,
        x11SocketPath: String,
        usbPrepareSnippet: String,
    ): String {
        val rootfs = settings.normalizedRootfsPath
        return """
            ${commonMountHelpers(rootfs, settings.wineDir)}
            WINE_PREFIX=${q(settings.winePrefix)}
            X11_SOCK=${q(x11SocketPath)}
            [ -d "${'$'}ROOTFS/etc" ] && [ -x "${'$'}ROOTFS/usr/bin/env" ] || {
              printf '  [FAIL] Chroot not found at %s\n' "${'$'}ROOTFS"
              exit 1
            }

            release_session() {
              [ -d "${'$'}RUN_DIR" ] || return 0
              release_mount_lock
              acquire_mount_lock
              rm -f "${'$'}RUN_DIR/leases/${'$'}${'$'}"
              prune_dead_leases
              if [ "${'$'}(lease_count)" -eq 0 ]; then
                unmount_all_rootfs_mounts
                restore_phantom_guard_locked
                restore_hosts_guard_locked
              fi
              release_mount_lock
            }
            trap release_session EXIT INT TERM

            mkdir -p "${'$'}RUN_DIR/leases" "${'$'}ROOTFS/proc" "${'$'}ROOTFS/sys" "${'$'}ROOTFS/dev" "${'$'}ROOTFS/dev/pts" "${'$'}ROOTFS/dev/shm" "${'$'}ROOTFS/tmp"
            acquire_mount_lock
            prune_dead_leases
            if [ "${'$'}(lease_count)" -eq 0 ]; then
              kill_rootfs_orphans
              unmount_all_rootfs_mounts
            fi
            : > "${'$'}RUN_DIR/leases/${'$'}${'$'}"
            is_mounted "${'$'}ROOTFS/proc" || mount -t proc proc "${'$'}ROOTFS/proc"
            is_mounted "${'$'}ROOTFS/sys" || mount -t sysfs sysfs "${'$'}ROOTFS/sys"
            is_mounted "${'$'}ROOTFS/dev" || mount --bind /dev "${'$'}ROOTFS/dev"
            is_mounted "${'$'}ROOTFS/dev/pts" || mount --bind /dev/pts "${'$'}ROOTFS/dev/pts"
            is_mounted "${'$'}ROOTFS/dev/shm" || mount -t tmpfs -o nosuid,nodev,mode=1777,size=256M tmpfs "${'$'}ROOTFS/dev/shm"
            setup_phantom_guard_locked
            if [ ! -f "${'$'}ROOTFS/etc/hosts" ] || ! grep -qF "${'$'}HOSTS_BEGIN" "${'$'}ROOTFS/etc/hosts" 2>/dev/null; then
              write_hosts_block_file
            fi
            release_mount_lock

            ${usbPrepareSnippet}

            in_chroot() {
              chroot "${'$'}ROOTFS" /usr/bin/env -i \
                HOME=/root \
                PATH="${'$'}WINE_DIR/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin" \
                WINEPREFIX="${'$'}WINE_PREFIX" \
                WINEARCH=win64 \
                WINEDLLOVERRIDES=winemenubuilder.exe=d \
                VK_ICD_FILENAMES=/dev/null \
                VK_DRIVER_FILES=/dev/null \
                LIBGL_ALWAYS_SOFTWARE=1 \
                BOX64_NOBANNER=1 \
                BOX64_LOG=0 \
                VCDS_WINE_DIR="${'$'}WINE_DIR" \
                /bin/bash -c "${'$'}1"
            }

            failures=0
            pass() { printf '  [PASS] %s\n' "${'$'}*"; }
            fail() { printf '  [FAIL] %s\n' "${'$'}*"; failures=${'$'}((failures + 1)); }

            printf '[vagwine] Running VagWine-Android readiness probe (%s)\n' "${'$'}ROOTFS"
            [ "${'$'}(id -u)" -eq 0 ] && pass "Root access active (uid=0)" || fail "Not running as root"
            if is_mounted "${'$'}ROOTFS/proc" && is_mounted "${'$'}ROOTFS/sys" && is_mounted "${'$'}ROOTFS/dev" && is_mounted "${'$'}ROOTFS/dev/pts"; then
              pass "Chroot mounts active"
            else
              fail "Chroot mounts incomplete"
            fi

            box64_ver="${'$'}(in_chroot 'box64 -v 2>&1 || true')"
            if printf '%s\n' "${'$'}box64_ver" | grep -qi 'Dynarec'; then
              pass "Box64: ${'$'}(printf '%s\n' "${'$'}box64_ver" | head -n 1)"
            else
              fail "Box64 missing Dynarec: ${'$'}box64_ver"
            fi

            wine_ver="${'$'}(in_chroot 'box64 "${'$'}VCDS_WINE_DIR/bin/wine" --version 2>/dev/null || true' | head -n 1)"
            case "${'$'}wine_ver" in
              *11.18*) pass "Wine version: ${'$'}wine_ver" ;;
              *) fail "Expected Wine 11.18, got: ${'$'}{wine_ver:-missing}" ;;
            esac

            if [ -f "${'$'}ROOTFS${'$'}WINE_PREFIX/system.reg" ] && grep -q '^"DisableUdevd"=dword:00000001${'$'}' "${'$'}ROOTFS${'$'}WINE_PREFIX/system.reg" 2>/dev/null; then
              pass "Wine prefix ready (DisableUdevd=1)"
            else
              fail "Wine prefix missing DisableUdevd=1"
            fi

            wow64_out="${'$'}(in_chroot 'box64 "${'$'}VCDS_WINE_DIR/bin/wine" "C:\\windows\\system32\\cmd.exe" /c echo WOW64_OK 2>/dev/null || true' | tr -d '\r')"
            printf '%s\n' "${'$'}wow64_out" | grep -q 'WOW64_OK' && pass "64-bit Wine execution (system32/cmd.exe)" || fail "64-bit Wine execution failed"

            wow32_out="${'$'}(in_chroot 'box64 "${'$'}VCDS_WINE_DIR/bin/wine" "C:\\windows\\syswow64\\cmd.exe" /c echo WOW32_OK 2>/dev/null || true' | tr -d '\r')"
            printf '%s\n' "${'$'}wow32_out" | grep -q 'WOW32_OK' && pass "32-bit WoW64 execution (syswow64/cmd.exe)" || fail "32-bit WoW64 execution failed"

            chroot_ip="${'$'}(in_chroot "getent hosts update.ross-tech.com 2>/dev/null | awk '{print \${'$'}1}' | head -n 1" || true)"
            if [ "${'$'}chroot_ip" = "0.0.0.0" ] || [ "${'$'}chroot_ip" = "::" ]; then
              pass "Ross-Tech update blocking active inside chroot (${'$'}chroot_ip)"
            else
              fail "Ross-Tech block missing inside chroot (got ${'$'}{chroot_ip:-none})"
            fi
            in_chroot 'box64 "${'$'}VCDS_WINE_DIR/bin/wineserver" -w >/dev/null 2>&1 || true'

            if [ -S "${'$'}X11_SOCK" ]; then
              pass "X11 socket ready (${'$'}X11_SOCK)"
            else
              pass "X11 socket idle (${'$'}X11_SOCK; started automatically on Launch)"
            fi

            [ "${'$'}failures" -eq 0 ] && { printf '[vcds] ALL PROBE CHECKS PASSED\n'; exit 0; }
            printf '[vcds] ERROR: %s probe check(s) failed\n' "${'$'}failures"
            exit 1
        """.trimIndent()
    }

    fun buildImportTarballScript(rootfs: String, tarballPath: String): String = """
        ROOTFS=${q(rootfs.trimEnd('/'))}
        TAR=${q(tarballPath)}
        [ -f "${'$'}TAR" ] || { printf '[vcds] ERROR: Tarball missing: %s\n' "${'$'}TAR" >&2; exit 1; }
        mkdir -p "${'$'}ROOTFS"
        case "${'$'}TAR" in
          *.tar.xz|*.txz) tar -xJf "${'$'}TAR" -C "${'$'}ROOTFS" --numeric-owner ;;
          *) tar -xzf "${'$'}TAR" -C "${'$'}ROOTFS" --numeric-owner ;;
        esac
        rm -f "${'$'}TAR"
        printf '[vcds] Extracted rootfs archive into %s\n' "${'$'}ROOTFS"
    """.trimIndent()
}
