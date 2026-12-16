#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
APP_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
OUT_X64="${APP_DIR}/app/src/main/assets/shims/x86_64"
OUT_ARM64="${APP_DIR}/app/src/main/assets/shims/aarch64"
OUT_WIN32="${APP_DIR}/app/src/main/assets/shims/win32"
OUT_WIN64="${APP_DIR}/app/src/main/assets/shims/win64"
OUT_LOCALES="${APP_DIR}/app/src/main/assets/shims/locales"

mkdir -p "${OUT_X64}" "${OUT_ARM64}" "${OUT_WIN32}" "${OUT_WIN64}" "${OUT_LOCALES}"

CC_X64="${CC_X64:-gcc}"
CC_ARM64="${CC_ARM64:-aarch64-linux-gnu-gcc}"
CC_WIN32="${CC_WIN32:-i686-w64-mingw32-gcc}"
CC_WIN64="${CC_WIN64:-x86_64-w64-mingw32-gcc}"

echo "[shims] Building x86_64 shims + hidraw_probe with ${CC_X64}"
"${CC_X64}" -O2 -shared -fPIC -Wall -Wextra -Werror \
  -o "${OUT_X64}/libvagwine_net_filter.so" \
  "${SCRIPT_DIR}/vagwine_net_filter.c" -ldl

"${CC_X64}" -O2 -shared -fPIC -Wall -Wextra -Werror \
  -o "${OUT_X64}/libandroid_hidraw_shim.so" \
  "${SCRIPT_DIR}/android_hidraw_shim.c" -ldl -lpthread

"${CC_X64}" -O2 -Wall -Wextra -Werror \
  -o "${OUT_X64}/hidraw_probe" \
  "${SCRIPT_DIR}/hidraw_probe.c"

echo "[shims] Building aarch64 glibc compat shim with ${CC_ARM64}"
"${CC_ARM64}" -O2 -shared -fPIC -Wall -Wextra -Werror \
  -o "${OUT_ARM64}/libvagwine_arm64_compat.so" \
  "${SCRIPT_DIR}/vagwine_arm64_compat.c" -ldl

chmod 755 "${OUT_X64}/libvagwine_net_filter.so" \
  "${OUT_X64}/libandroid_hidraw_shim.so" \
  "${OUT_X64}/hidraw_probe" \
  "${OUT_ARM64}/libvagwine_arm64_compat.so"

echo "[shims] Building Win32/Win64 FTDI D2XX PE shims with ${CC_WIN32} / ${CC_WIN64}"
"${CC_WIN32}" -O2 -shared -Wall -Wextra -Werror \
  -Wl,--enable-stdcall-fixup -Wl,--kill-at \
  -o "${OUT_WIN32}/rt-usb.dll" \
  "${SCRIPT_DIR}/vagwine_ftd2xx.c" "${SCRIPT_DIR}/vagwine_ftd2xx.def" -lws2_32

"${CC_WIN64}" -O2 -shared -Wall -Wextra -Werror \
  -o "${OUT_WIN64}/rtus64.dll" \
  "${SCRIPT_DIR}/vagwine_ftd2xx.c" "${SCRIPT_DIR}/vagwine_ftd2xx.def" -lws2_32

chmod 755 "${OUT_WIN32}/rt-usb.dll" "${OUT_WIN64}/rtus64.dll"

echo "[shims] Verifying PE exports and ordinals for rt-usb.dll and rtus64.dll:"
python3 - "${SCRIPT_DIR}/vagwine_ftd2xx.def" "${OUT_WIN32}/rt-usb.dll" "${OUT_WIN64}/rtus64.dll" <<'PY'
import re, struct, sys

def_path = sys.argv[1]
expected = {}
with open(def_path, "r", encoding="utf-8") as f:
    for line in f:
        m = re.match(r"^\s*([A-Za-z0-9_]+)\s+@(\d+)\s*$", line)
        if m:
            expected[int(m.group(2))] = m.group(1)

def read_exports(pe_path):
    with open(pe_path, "rb") as f:
        data = f.read()
    e_lfanew = struct.unpack_from("<I", data, 0x3C)[0]
    nsec = struct.unpack_from("<H", data, e_lfanew + 6)[0]
    opt_size = struct.unpack_from("<H", data, e_lfanew + 20)[0]
    opt_off = e_lfanew + 24
    magic = struct.unpack_from("<H", data, opt_off)[0]
    dd_off = opt_off + (96 if magic == 0x10B else 112)
    exp_rva, _ = struct.unpack_from("<II", data, dd_off)
    sec_off = opt_off + opt_size
    secs = [struct.unpack_from("<IIII", data, sec_off + i * 40 + 8) for i in range(nsec)]
    def rva_to_off(rva):
        for vsz, va, rsz, rptr in secs:
            if va <= rva < va + max(vsz, rsz):
                return rptr + (rva - va)
        return None
    eo = rva_to_off(exp_rva)
    base = struct.unpack_from("<I", data, eo + 16)[0]
    _n_funcs, n_names, _addr_rva, name_rva, ord_rva = struct.unpack_from("<IIIII", data, eo + 20)
    no, oo = rva_to_off(name_rva), rva_to_off(ord_rva)
    got = {}
    for i in range(n_names):
        nrva = struct.unpack_from("<I", data, no + i * 4)[0]
        ordv = struct.unpack_from("<H", data, oo + i * 2)[0] + base
        noff = rva_to_off(nrva)
        name = data[noff:data.find(b"\x00", noff)].decode("ascii")
        got[ordv] = name
    return got

for dll in sys.argv[2:]:
    got = read_exports(dll)
    for ordv, name in expected.items():
        if got.get(ordv) != name:
            raise SystemExit(f"{dll}: ordinal @{ordv} expected {name!r}, got {got.get(ordv)!r}")
    print(f"OK {dll}: verified {len(got)} exports matching exact ordinals (@1..@88)")
PY

echo "[shims] Verifying glibc symbol versions (<= 2.36 for Debian Bookworm):"
for bin in \
  "${OUT_X64}/libvagwine_net_filter.so" \
  "${OUT_X64}/libandroid_hidraw_shim.so" \
  "${OUT_X64}/hidraw_probe" \
  "${OUT_ARM64}/libvagwine_arm64_compat.so"; do
  if readelf --version-info "$bin" | grep -E 'GLIBC_2\.(3[7-9]|4[0-9])' >/dev/null; then
    echo "ERROR: $bin requires glibc > 2.36:" >&2
    readelf --version-info "$bin" | grep -E 'GLIBC_2\.(3[7-9]|4[0-9])' >&2
    exit 1
  fi
done

echo "[shims] Compiling glibc ru_RU.utf8 locale (little-endian, non-archive)"
rm -rf "${OUT_LOCALES}/ru_RU.utf8"
localedef --no-archive --little-endian -i ru_RU -f UTF-8 "${OUT_LOCALES}/ru_RU.utf8"
test -f "${OUT_LOCALES}/ru_RU.utf8/LC_CTYPE"
test -f "${OUT_LOCALES}/ru_RU.utf8/LC_MESSAGES/SYS_LC_MESSAGES"

echo "[shims] Built assets:"
ls -lh "${OUT_X64}" "${OUT_ARM64}" "${OUT_WIN32}" "${OUT_WIN64}" "${OUT_LOCALES}/ru_RU.utf8"
