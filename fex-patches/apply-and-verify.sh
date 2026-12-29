#!/usr/bin/env bash
set -euo pipefail

if [ "$#" -ne 1 ]; then
    echo "Usage: $0 <fex-source-dir>" >&2
    exit 1
fi

FEX_SRC="$1"
PATCH_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

if [ ! -d "$FEX_SRC/.git" ]; then
    echo "Expected git checkout at $FEX_SRC" >&2
    exit 1
fi

for patch in "$PATCH_DIR"/*.patch; do
    echo "Applying $(basename "$patch")..."
    git -C "$FEX_SRC" apply --check "$patch"
    git -C "$FEX_SRC" apply "$patch"
done

grep -q 'FAULT_SIGFPE' "$FEX_SRC/FEXCore/include/FEXCore/Core/SignalDelegator.h"
grep -q 'BreakIfZero' "$FEX_SRC/FEXCore/Source/Interface/IR/IR.json"
grep -q 'CheckDivisor' "$FEX_SRC/FEXCore/Source/Interface/Core/OpcodeDispatcher.cpp"
grep -q 'EXCEPTION_INT_DIVIDE_BY_ZERO' "$FEX_SRC/Source/Windows/Common/Exception.h"
grep -q 'invalid JSON format, ignoring it' "$FEX_SRC/Source/Common/Config.cpp"
grep -q 'CONFIG_SMC_MTRACK' "$FEX_SRC/Source/Windows/Common/InvalidationTracker.cpp"
grep -q 'HotSMCPages' "$FEX_SRC/Source/Windows/Common/InvalidationTracker.h"
grep -q 'ForceFullSMC' "$FEX_SRC/FEXCore/include/FEXCore/HLE/SyscallHandler.h"
grep -q 'InstForceFullSMC' "$FEX_SRC/FEXCore/Source/Interface/Core/Frontend.cpp"
echo "All FEXCore 5c82a4d3c patches applied and verified cleanly."
