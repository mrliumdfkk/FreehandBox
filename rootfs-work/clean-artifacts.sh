#!/bin/bash
# Remove verification artifacts from the rootfs.
#
# The earlier "does freehand actually run" check extracted the Alpine
# terminfo database inside the proot, and apk's libfetch left behind symlinks
# pointing at absolute paths under /workspace plus the .l2s..apk.* staging
# files. None of that belongs in the shipped userspace: the links dangle once
# the workspace path is gone, and apk's "hardlink" trick turns some of them
# into self-referential loops that make tar abort.
#
# Rule: any symlink inside the rootfs whose target is an absolute path under
# /workspace is an artifact -> unlink it. Real Alpine symlinks point at /bin,
# /usr, /lib or relative names, never at a build directory.
set -euo pipefail

ROOT=${1:-$(cd "$(dirname "$0")" && pwd)/alpine-rootfs}

echo "=== scanning $ROOT for workspace-pointing symlinks ==="
found=0
while IFS= read -r link; do
  tgt=$(readlink "$link")
  case "$tgt" in
    /workspace/*)
      echo "  artifact: $link -> $tgt"
      # unlink() works on dangling links; os.path.lexists does not under
      # proot's stat emulation, so check for existence with os.stat's errno.
      python3 -c "
import os, sys
try:
    os.unlink(sys.argv[1]); print('    removed')
except FileNotFoundError:
    print('    already gone')
except OSError as e:
    print('    FAILED:', e); sys.exit(1)
" "$link"
      found=$((found + 1))
      ;;
  esac
done < <(find "$ROOT" -type l)

echo "  total artifacts removed: $found"

echo ""
echo "=== re-scan for any remaining dangling symlinks ==="
remaining=0
while IFS= read -r link; do
  tgt=$(readlink "$link")
  case "$tgt" in
    /workspace/*) echo "  STILL THERE: $link -> $tgt"; remaining=$((remaining + 1)) ;;
  esac
done < <(find "$ROOT" -type l)
echo "  remaining: $remaining"
[ "$remaining" -eq 0 ]
