#!/bin/bash
# Build FreehandBox.apk on aarch64 host (this phone).
#
# Toolchain:
#   aapt2       -> x86_64 under qemu-x86_64-static (official build-tools;34.0.0)
#   javac       -> native aarch64 OpenJDK 21
#   d8          -> pure-java jar, runs on any arch
#   apksigner   -> pure-java jar, runs on any arch
#   zipalign    -> aarch64 binary from termux-ndk 37.0.0 build-tools
#
# Prerequisites:
#   ANDROID_SDK=/path/to/android-sdk (or edit the default below)
#   Alpine rootfs in rootfs-work/alpine-rootfs/
#   Python3 + FreeHand installed into rootfs before this script runs
#
# Usage:
#   ./build-apk.sh

set -euo pipefail

ROOT=$(cd "$(dirname "$0")" && pwd)
SDK=${ANDROID_SDK:-$ROOT/android-sdk}
BT=$SDK/build-tools/34.0.0
BT37=$SDK/build-tools/37.0.0
PLATFORM=$SDK/platforms/android-34
SRC=$ROOT/apksrc
OUT=$ROOT/build
APK_UNSIGNED=$OUT/freehandbox-unsigned.apk
APK_ALIGNED=$OUT/freehandbox-aligned.apk
APK_SIGNED=$OUT/FreehandBox.apk

# Build-tools wrappers
AAPT2=$ROOT/bin/aapt2
# zipalign official is x86_64 -> under qemu (bionic aarch64 one won't load here)
ZIPALIGN="/usr/bin/qemu-x86_64-static $BT/zipalign"
D8="java -cp $BT/lib/d8.jar com.android.tools.r8.D8"
APKSIGNER="java -jar $BT/lib/apksigner.jar"

# Signing credentials come from signing.properties (local, gitignored).
# Copy signing.properties.example to signing.properties and fill in your own.
if [ ! -f "$ROOT/signing.properties" ]; then
  echo "  missing $ROOT/signing.properties (see signing.properties.example)" >&2
  exit 1
fi
KEYSTORE=$(awk -F= '/^FREEHAND_KEYSTORE=/{print $2}' "$ROOT/signing.properties")
KEY_ALIAS=$(awk -F= '/^FREEHAND_KEY_ALIAS=/{print $2}' "$ROOT/signing.properties")
KEY_PASS=$(awk -F= '/^FREEHAND_KEY_PASS=/{print $2}' "$ROOT/signing.properties")
[ -n "$KEYSTORE" ] && [ -n "$KEY_ALIAS" ] && [ -n "$KEY_PASS" ] || {
  echo "  signing.properties is incomplete" >&2; exit 1;
}

mkdir -p $OUT

echo "=== [1/7] Compile resources with aapt2 ==="
$AAPT2 compile \
  --dir $SRC/res \
  -o $OUT/res.zip
echo "  resources: $OUT/res.zip ($(stat -c %s $OUT/res.zip) bytes)"

echo "=== [2/7] Link resources + manifest into base APK ==="
# -A packs the payload (assets/) into the APK: the Alpine rootfs and proot.
$AAPT2 link \
  -o $APK_UNSIGNED \
  --manifest $SRC/AndroidManifest.xml \
  -I $PLATFORM/android.jar \
  --java $OUT/gen \
  -A $SRC/assets \
  --min-sdk-version 24 \
  --target-sdk-version 28 \
  --auto-add-overlay \
  $OUT/res.zip
echo "  base APK: $APK_UNSIGNED ($(stat -c %s $APK_UNSIGNED) bytes)"

echo "=== [3/7] Compile Java sources ==="
rm -rf $OUT/classes
mkdir -p $OUT/classes
# Shizuku client stack: four small jars (api + provider + aidl + shared).
# The aidl jar holds the AIDL stubs (moe.shizuku.server.*) the api jar needs
# to compile; shared holds ShizukuApiConstants. All are pure Java, no
# androidx/kotlin runtime deps, which keeps this manual build simple.
SHIZUKU_CP="$SRC/libs/shizuku-api.jar:$SRC/libs/shizuku-provider.jar:$SRC/libs/shizuku-aidl.jar:$SRC/libs/shizuku-shared.jar"
javac \
  --release 11 \
  -classpath "$PLATFORM/android.jar:$SHIZUKU_CP" \
  -d $OUT/classes \
  $OUT/gen/com/msr/freehandbox/R.java \
  $SRC/src/com/msr/freehandbox/*.java
echo "  classes: $(find $OUT/classes -name '*.class' | wc -l) files"

echo "=== [4/7] Convert to DEX ==="
# D8 also gets the Shizuku jars so their classes land in classes.dex; otherwise
# the app would NPE at runtime on the first Shizuku.* call.
$D8 \
  --output $OUT/ \
  --min-api 24 \
  $SRC/libs/shizuku-api.jar \
  $SRC/libs/shizuku-provider.jar \
  $SRC/libs/shizuku-aidl.jar \
  $SRC/libs/shizuku-shared.jar \
  $(find $OUT/classes -name '*.class')
echo "  dex: $OUT/classes.dex ($(stat -c %s $OUT/classes.dex) bytes)"

echo "=== [5/7] Add DEX to APK ==="
# aapt2 link doesn't include dex; add it at the APK root via python (no zip binary here)
cp $APK_UNSIGNED $OUT/with-dex.apk
python3 - "$OUT/with-dex.apk" "$OUT/classes.dex" <<'PY'
import sys, zipfile
apk, dex = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(apk, 'a', zipfile.ZIP_DEFLATED) as z:
    z.write(dex, 'classes.dex')
print("  added classes.dex to APK")
PY
echo "  with-dex APK: $(stat -c %s $OUT/with-dex.apk) bytes"

echo "=== [6/7] Zipalign ==="
$ZIPALIGN -f -p 4 $OUT/with-dex.apk $APK_ALIGNED
echo "  aligned APK: $APK_ALIGNED ($(stat -c %s $APK_ALIGNED) bytes)"

echo "=== [7/7] Sign APK ==="
# Generate keystore if it doesn't exist
if [ ! -f "$KEYSTORE" ]; then
  echo "  generating signing keystore..."
  keytool -genkeypair \
    -keystore "$KEYSTORE" \
    -alias "$KEY_ALIAS" \
    -keyalg RSA \
    -keysize 2048 \
    -validity 10000 \
    -storepass "$KEY_PASS" \
    -keypass "$KEY_PASS" \
    -dname "CN=FreehandBox,O=MSR,C=US"
fi

$APKSIGNER sign \
  --ks "$KEYSTORE" \
  --ks-key-alias "$KEY_ALIAS" \
  --ks-pass "pass:$KEY_PASS" \
  --key-pass "pass:$KEY_PASS" \
  --out $APK_SIGNED \
  $APK_ALIGNED

echo ""
echo "=== APK SIGNED: $APK_SIGNED ($(stat -c %s $APK_SIGNED) bytes) ==="
echo ""
echo "=== verify ==="
$APKSIGNER verify --print-certs $APK_SIGNED 2>&1 | head -5
