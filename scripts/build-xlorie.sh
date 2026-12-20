#!/usr/bin/env bash
set -euo pipefail

TERMUX_X11_COMMIT="${TERMUX_X11_COMMIT:-707567901d8412f68eacef384b918fcb609d7dc8}"
APPLICATION_ID="${APPLICATION_ID:-io.github.trespssr.vagwine}"

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
BUILD_DIR="${1:-/tmp/xlorie-build}"
SRC_DIR="${BUILD_DIR}/termux-x11"
AIDL_HEADERS="${BUILD_DIR}/aidl_headers"
CMAKE_DIR="${BUILD_DIR}/cmake"

OUT_JNI_DIR="${REPO_ROOT}/android-app/app/src/main/jniLibs/arm64-v8a"
OUT_XKB_DIR="${REPO_ROOT}/android-app/app/src/main/assets/xkb"

resolve_ndk_dir() {
    local candidate
    for candidate in "${ANDROID_NDK_HOME:-}" "${ANDROID_NDK_ROOT:-}" "${NDK_DIR:-}"; do
        if [[ -n "$candidate" && -f "$candidate/build/cmake/android.toolchain.cmake" ]]; then
            echo "$candidate"
            return 0
        fi
    done
    local sdk_root="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/usr/local/lib/android/sdk}}"
    if [[ -d "${sdk_root}/ndk" ]]; then
        candidate="$(find "${sdk_root}/ndk" -maxdepth 1 -mindepth 1 -type d | sort -V | tail -n 1 || true)"
        if [[ -n "$candidate" && -f "$candidate/build/cmake/android.toolchain.cmake" ]]; then
            echo "$candidate"
            return 0
        fi
    fi
    return 1
}

resolve_aidl_bin() {
    local sdk_root="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/usr/local/lib/android/sdk}}"
    if command -v aidl >/dev/null 2>&1; then
        command -v aidl
        return 0
    fi
    if [[ -d "${sdk_root}/build-tools" ]]; then
        local found
        found="$(find "${sdk_root}/build-tools" -maxdepth 2 -type f -name aidl | sort -V | tail -n 1 || true)"
        if [[ -n "$found" ]]; then
            echo "$found"
            return 0
        fi
    fi
    return 1
}

resolve_framework_aidl() {
    local sdk_root="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/usr/local/lib/android/sdk}}"
    if [[ -d "${sdk_root}/platforms" ]]; then
        local found
        found="$(find "${sdk_root}/platforms" -maxdepth 2 -type f -name framework.aidl | sort -V | tail -n 1 || true)"
        if [[ -n "$found" ]]; then
            echo "$found"
            return 0
        fi
    fi
    return 1
}

NDK_HOME="$(resolve_ndk_dir || true)"
if [[ -z "$NDK_HOME" ]]; then
    echo "ERROR: Android NDK not found (set ANDROID_NDK_HOME or install via sdkmanager)" >&2
    exit 1
fi

AIDL_BIN="$(resolve_aidl_bin || true)"
if [[ -z "$AIDL_BIN" ]]; then
    echo "ERROR: Android build-tools aidl binary not found" >&2
    exit 1
fi

FRAMEWORK_AIDL="$(resolve_framework_aidl || true)"
if [[ -z "$FRAMEWORK_AIDL" ]]; then
    echo "ERROR: Android platform framework.aidl not found" >&2
    exit 1
fi

echo "[xlorie] Using NDK: ${NDK_HOME}"
echo "[xlorie] Using aidl: ${AIDL_BIN} (framework: ${FRAMEWORK_AIDL})"

mkdir -p "${BUILD_DIR}" "${AIDL_HEADERS}" "${OUT_JNI_DIR}"

if [[ ! -d "${SRC_DIR}/.git" ]]; then
    mkdir -p "${SRC_DIR}"
    git -C "${SRC_DIR}" init
    git -C "${SRC_DIR}" remote add origin https://github.com/termux/termux-x11.git
fi
git -C "${SRC_DIR}" fetch --depth 1 origin "${TERMUX_X11_COMMIT}"
git -C "${SRC_DIR}" checkout -f FETCH_HEAD
git -C "${SRC_DIR}" submodule update --init --recursive --jobs 8

AIDL_JAVA_OUT="${BUILD_DIR}/aidl_java"
rm -rf "${AIDL_JAVA_OUT}"
mkdir -p "${AIDL_JAVA_OUT}"

for aidl_file in "${SRC_DIR}/lorie/src/main/aidl/com/termux/x11/"*.aidl; do
    "${AIDL_BIN}" -p"${FRAMEWORK_AIDL}" -I"${SRC_DIR}/lorie/src/main/aidl" -o"${AIDL_JAVA_OUT}" "${aidl_file}"
done

python3 - "${AIDL_JAVA_OUT}" "${AIDL_HEADERS}" << 'PYEOF'
import os, re, sys

java_root, out_dir = sys.argv[1], sys.argv[2]
for dirpath, _, files in os.walk(java_root):
    for fn in sorted(files):
        if not fn.endswith(".java"):
            continue
        p = os.path.join(dirpath, fn)
        text = open(p, "r", encoding="utf-8").read()
        desc = re.search(r'DESCRIPTOR\s*=\s*"([^"]+)"', text)
        if not desc:
            continue
        name = fn[:-5]
        codes = re.findall(
            r'TRANSACTION_(\w+)\s*=\s*\(android\.os\.IBinder\.FIRST_CALL_TRANSACTION\s*\+\s*(\d+)\)',
            text,
        )
        lines = [f"#pragma once", f'#define {name}_DESCRIPTOR "{desc.group(1)}"', "enum {"]
        for method, offset in codes:
            lines.append(f"    {name}_{method} = {1 + int(offset)},")
        lines.append("};")
        with open(os.path.join(out_dir, f"{name}.h"), "w", encoding="utf-8") as out:
            out.write("\n".join(lines) + "\n")
        print(f"[xlorie] Generated {name}.h ({len(codes)} transactions)")
PYEOF

cmake -S "${SRC_DIR}/lorie/src/main/cpp" -B "${CMAKE_DIR}" -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE="${NDK_HOME}/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI=arm64-v8a \
    -DANDROID_PLATFORM=android-28 \
    -DANDROID_STL=c++_static \
    -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON \
    -DCMAKE_SHARED_LINKER_FLAGS="-Wl,-z,max-page-size=16384" \
    -DCMAKE_BUILD_TYPE=RelWithDebInfo \
    -DLOADER="${SRC_DIR}/shell-loader/src/main/c/loader.cpp" \
    -DAIDL_HEADERS="${AIDL_HEADERS}" \
    -DAPPLICATION_ID="${APPLICATION_ID}"

cmake --build "${CMAKE_DIR}" --target Xlorie -j"$(nproc)"

BUILT_SO="$(find "${CMAKE_DIR}" -name 'libXlorie.so' | head -n 1 || true)"
if [[ -z "${BUILT_SO}" || ! -f "${BUILT_SO}" ]]; then
    echo "ERROR: libXlorie.so was not produced under ${CMAKE_DIR}" >&2
    exit 1
fi

LLVM_STRIP="${NDK_HOME}/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip"
if [[ -x "${LLVM_STRIP}" ]]; then
    "${LLVM_STRIP}" --strip-unneeded "${BUILT_SO}" || true
fi

cp -f "${BUILT_SO}" "${OUT_JNI_DIR}/libXlorie.so"
chmod 755 "${OUT_JNI_DIR}/libXlorie.so"

LLVM_READELF="${NDK_HOME}/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf"
READELF_BIN="$(command -v readelf || true)"
if [[ -x "${LLVM_READELF}" ]]; then
    READELF_BIN="${LLVM_READELF}"
fi
if [[ -n "${READELF_BIN}" ]]; then
    if "${READELF_BIN}" -d "${OUT_JNI_DIR}/libXlorie.so" | grep -q 'libc++_shared\.so'; then
        echo "ERROR: libXlorie.so unexpectedly links against libc++_shared.so" >&2
        exit 1
    fi
fi

python3 - "${OUT_JNI_DIR}/libXlorie.so" << 'PYEOF'
import struct, sys

path = sys.argv[1]
elf = open(path, "rb").read()
if elf[:4] != b"\x7fELF" or elf[4] != 2:
    raise SystemExit(f"{path}: invalid ELF64")
e_phoff = struct.unpack_from("<Q", elf, 32)[0]
e_phentsize, e_phnum = struct.unpack_from("<HH", elf, 54)
for i in range(e_phnum):
    off = e_phoff + i * e_phentsize
    p_type, _flags, _p_off, _p_va, _p_pa, _p_fsz, _p_msz, p_align = struct.unpack_from("<IIQQQQQQ", elf, off)
    if p_type == 1 and p_align < 16384:
        raise SystemExit(f"{path}: PT_LOAD alignment {hex(p_align)} < 0x4000")
print(f"[xlorie] Verified 16 KB ELF alignment on {path}")
PYEOF

rm -rf "${OUT_XKB_DIR}"
mkdir -p "${OUT_XKB_DIR}/rules" "${OUT_XKB_DIR}/geometry" "${OUT_XKB_DIR}/symbols"
SRC_XKB="/usr/share/X11/xkb"
if [[ -d "${SRC_XKB}" ]]; then
    cp -f "${SRC_XKB}/rules/evdev" "${OUT_XKB_DIR}/rules/"
    cp -f "${SRC_XKB}/rules/evdev.lst" "${OUT_XKB_DIR}/rules/" 2>/dev/null || true
    cp -a "${SRC_XKB}/keycodes" "${OUT_XKB_DIR}/"
    cp -a "${SRC_XKB}/compat" "${OUT_XKB_DIR}/"
    cp -a "${SRC_XKB}/types" "${OUT_XKB_DIR}/"
    cp -f "${SRC_XKB}/geometry/pc" "${OUT_XKB_DIR}/geometry/"
    for sym in pc us ru fr inet latin ctrl altwin capslock kpdl level3 level5 group nbsp eurosign shift compose srvr_ctrl keypad terminate; do
        if [[ -e "${SRC_XKB}/symbols/${sym}" ]]; then
            cp -a "${SRC_XKB}/symbols/${sym}" "${OUT_XKB_DIR}/symbols/"
        fi
    done
    du -sh "${OUT_XKB_DIR}"
fi
