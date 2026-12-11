#!/bin/bash
# Apply the FreehandBox patches to an installed FreeHand 0.1.3 tree.
#
# Usage:
#   bash rootfs-work/apply-patches.sh [path/to/site-packages/freehand]
#
# Default target: rootfs-work/alpine-rootfs/usr/lib/python3.12/site-packages/freehand
#
# Patches are relative to the FreeHand 0.1.3 source tree. The script refuses to
# apply anything unless every patch passes a dry run first.
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd)
TARGET=${1:-"$ROOT/rootfs-work/alpine-rootfs/usr/lib/python3.12/site-packages/freehand"}
PATCHES=$ROOT/rootfs-work/patches

if [ ! -d "$TARGET" ]; then
  echo "target not found: $TARGET" >&2
  exit 1
fi
if ! command -v patch >/dev/null 2>&1; then
  echo "patch(1) is required" >&2
  exit 1
fi

mapfile -t files < <(find "$PATCHES" -maxdepth 1 -name '*.patch' -type f | sort)
if [ ${#files[@]} -eq 0 ]; then
  echo "no patches in $PATCHES" >&2
  exit 1
fi

echo "=== dry run ==="
for p in "${files[@]}"; do
  if ! patch -p1 --dry-run -s -d "$TARGET" < "$p"; then
    echo "FAIL $(basename "$p")" >&2
    echo "The target is not pristine FreeHand 0.1.3, or patches are already applied." >&2
    exit 1
  fi
  echo "  ok $(basename "$p")"
done

echo "=== apply ==="
for p in "${files[@]}"; do
  patch -p1 -s -d "$TARGET" < "$p"
  echo "  applied $(basename "$p")"
done

echo ""
echo "=== install MCP bridge ==="
GUEST=$(cd "$TARGET/../../../../.." && pwd)
install -D -m 755 "$ROOT/rootfs-work/mcp/freehandbox-mcp" "$GUEST/usr/local/bin/freehandbox-mcp"
echo "  installed usr/local/bin/freehandbox-mcp"
