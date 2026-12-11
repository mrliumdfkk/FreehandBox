#!/bin/bash
# Stage the proot runtime into the APK asset tree.
#
# What goes in:
#   assets/proot/proot              the Termux proot binary (aarch64, bionic)
#   assets/proot/loader             proot's loader, used to re-exec guest
#                                   binaries whose ELF interpreter lives in
#                                   the guest rootfs (musl here)
#   assets/proot/lib/*.so           the private shared objects proot needs
#
# proot's ELF NEEDED list is libtalloc.so.2, libandroid-shmem.so, libc.so.
# libc.so is Android's own bionic and is never shipped; the other two are
# Termux packages and must travel with the binary. LD_LIBRARY_PATH points at
# this lib dir at launch time, which is what makes the loader find them.
set -euo pipefail

ROOT=$(cd "$(dirname "$0")" && pwd)
EXTRACT=$ROOT/proot-extract/data/data/com.termux/files
ASSETS=$(cd "$ROOT/.." && pwd)/apksrc/assets/proot
LIBDIR=$ROOT/proot-deps/lib

mkdir -p "$ASSETS/lib"

echo "=== copy proot + loader ==="
cp "$EXTRACT/usr/bin/proot" "$ASSETS/proot"
cp "$EXTRACT/usr/libexec/proot/loader" "$ASSETS/loader"
chmod 755 "$ASSETS/proot" "$ASSETS/loader"
ls -l "$ASSETS/proot" "$ASSETS/loader"

echo ""
echo "=== copy private shared objects ==="
if [ -d "$LIBDIR" ]; then
  for so in "$LIBDIR"/*.so*; do
    [ -e "$so" ] || continue
    cp "$so" "$ASSETS/lib/"
    chmod 644 "$ASSETS/lib/$(basename "$so")"
    echo "  + $(basename "$so")"
  done
else
  echo "  !! $LIBDIR does not exist -- libtalloc/libandroid-shmem still missing"
fi

echo ""
echo "=== resolve every NEEDED entry ==="
# Android system libraries we may rely on; anything else must be in assets.
SYSTEM_LIBS="libc.so libdl.so libm.so liblog.so libandroid.so libz.so libstdc++.so"
missing=0
for bin in "$ASSETS/proot" "$ASSETS/loader"; do
  echo "  $(basename "$bin"):"
  for need in $(readelf -d "$bin" | sed -n 's/.*Shared library: \[\(.*\)\]/\1/p'); do
    if [ -e "$ASSETS/lib/$need" ]; then
      echo "    $need -> bundled"
    elif echo " $SYSTEM_LIBS " | grep -q " $need "; then
      echo "    $need -> Android system"
    else
      echo "    $need -> !! NOT RESOLVED"
      missing=$((missing + 1))
    fi
  done
done

echo ""
if [ "$missing" -eq 0 ]; then
  echo "  all dependencies resolved"
else
  echo "  $missing unresolved dependency(ies)"
fi
exit "$missing"
