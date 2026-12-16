#!/usr/bin/env bash
set -euo pipefail

if [ "$#" -ne 1 ]; then
    echo "Usage: $0 <wine-source-dir>" >&2
    exit 1
fi

WINE_SRC="$1"
PATCH_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

if [ ! -d "$WINE_SRC/.git" ]; then
    echo "Expected git checkout at $WINE_SRC" >&2
    exit 1
fi

for patch in "$PATCH_DIR"/*.patch; do
    echo "Applying $(basename "$patch")..."
    git -C "$WINE_SRC" apply --check "$patch"
    git -C "$WINE_SRC" apply "$patch"
done
echo "All Bionic Wine 11.18 patches applied cleanly."
