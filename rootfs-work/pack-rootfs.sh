#!/bin/bash
# Pack the Alpine userspace into the APK asset tree.
#
# Output: apksrc/assets/rootfs/rootfs.tar.gz
#
# Why gzip and not xz: Android's toybox ships no xz applet, so a .tar.xz could
# not be unpacked on the device. gzip we can undo in Java (GZIPInputStream), and
# the device only ever needs plain "tar -xf".
#
# --numeric-owner/--owner=0/--group=0 normalise ownership to root: the APK is
# extracted by an unprivileged app user, so nothing can chown anyway.
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd)
WORK=$ROOT/rootfs-work
ASSETS=$ROOT/apksrc/assets

mkdir -p "$ASSETS/rootfs" "$ASSETS/proot/lib"

echo "=== packing rootfs -> rootfs.tar.gz ==="
tar --numeric-owner --owner=0 --group=0 -cf - -C "$WORK/alpine-rootfs" . \
  | gzip -6 > "$ASSETS/rootfs/rootfs.tar.gz"

ls -l "$ASSETS/rootfs/rootfs.tar.gz"

echo ""
echo "=== verify the archive round-trips (list a few entries) ==="
# 2>/dev/null: when stdout is a pipe that the reader (head) closes early, tar
# gets SIGPIPE; without discarding stderr that shows as a spurious error line.
# The `|| true` keeps `set -o pipefail` from turning that into a hard failure
# -- listing a few names is informational, not a correctness gate.
tar -tzf "$ASSETS/rootfs/rootfs.tar.gz" 2>/dev/null | head -8 || true
echo "  ..."
total=$(tar -tzf "$ASSETS/rootfs/rootfs.tar.gz" 2>/dev/null | wc -l)
echo "  total entries: $total"
LIST=$(tar -tzf "$ASSETS/rootfs/rootfs.tar.gz" 2>/dev/null)

echo ""
echo "=== sanity: factory data must be absent ==="
# Freehand creates ~/.freehand (config.json with connections, auth.json with keys,
# workbench.sqlite3) at runtime. None of it may ship in the APK: a config.json left
# over from testing would distribute our Magpie-gateway model as the built-in default.
# First boot then starts with an empty model list, as stock Freehand does.
LEAK=0
for want in ./root/.freehand/config.json ./root/.freehand/auth.json \
            ./root/.freehand/workbench.sqlite3 ./root/.freehand; do
  if printf '%s\n' "$LIST" | grep -Fxq "$want"; then
    echo "  LEAK $want  <-- test/user data must not ship"
    LEAK=1
  fi
done
[ "$LEAK" -eq 0 ] && echo "  ok   no user data in the payload"

echo ""
echo "=== stamp the payload ==="
# The app compares this with the stamp of the extracted copy, so a new rootfs
# is swapped in on the next launch (in place -- no uninstall, config preserved).
sha256sum "$ASSETS/rootfs/rootfs.tar.gz" | awk '{print $1}' > "$ASSETS/rootfs/version.txt"
echo "  version: $(cat "$ASSETS/rootfs/version.txt")"

echo ""
echo "=== sanity: does it contain the pieces we need? ==="
# tar -t lists directories with a trailing slash, so match a directory entry
# by prefix (either "want" exactly for files, or "want/" for directories).
for want in ./bin/sh ./lib/ld-musl-aarch64.so.1 ./usr/bin/python3 \
            ./usr/lib/python3.12/site-packages/freehand; do
  if printf '%s\n' "$LIST" | grep -qx "$want" || printf '%s\n' "$LIST" | grep -qx "$want/"; then
    echo "  ok   $want"
  else
    echo "  MISS $want"
  fi
done
