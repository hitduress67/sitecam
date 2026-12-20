#!/usr/bin/env bash
# SiteCam APK build without Gradle: cargo -> aapt2 -> javac -> d8 -> zipalign -> apksigner
#
#   ./build.sh                     # arm64-v8a (phones), signed with the permanent
#                                  # release keystore when present (see README "Signing")
#   ABI=x86_64 ./build.sh          # emulator/CI ABI
#   VERSION=0.9.1 ./build.sh       # override the version taken from the manifest
#   SIGN=0 ./build.sh              # skip signing (CI smoke test)
set -euo pipefail

export LC_ALL="${LC_ALL:-C.UTF-8}"
export PATH="$HOME/.cargo/bin:$PATH"

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
APP="$ROOT/app/src/main"
OUT="$ROOT/build"
DIST="$ROOT/dist"

SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/android-sdk}}"
BT="${BUILD_TOOLS:-$(ls -d "$SDK"/build-tools/* 2>/dev/null | sort -V | tail -1)}"
PLATFORM="${PLATFORM_JAR:-$(ls -d "$SDK"/platforms/android-* 2>/dev/null | sort -V | tail -1)/android.jar}"
NDK="${ANDROID_NDK_HOME:-$(ls -d "$SDK"/ndk/* 2>/dev/null | sort -V | tail -1)}"

ABI="${ABI:-arm64-v8a}"
case "$ABI" in
  arm64-v8a)   TRIPLE=aarch64-linux-android;    CLANG=aarch64-linux-android26-clang ;;
  x86_64)      TRIPLE=x86_64-linux-android;     CLANG=x86_64-linux-android26-clang ;;
  armeabi-v7a) TRIPLE=armv7-linux-androideabi;  CLANG=armv7a-linux-androideabi26-clang ;;
  *) echo "unknown ABI: $ABI" >&2; exit 1 ;;
esac

VERSION="${VERSION:-$(sed -n 's/.*android:versionName="\([^"]*\)".*/\1/p' "$APP/AndroidManifest.xml")}"
VERSION_CODE="${VERSION_CODE:-$(sed -n 's/.*android:versionCode="\([^"]*\)".*/\1/p' "$APP/AndroidManifest.xml")}"

TOOLCHAIN="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
TRIPLE_ENV="$(echo "$TRIPLE" | tr 'a-z' 'A-Z' | tr '-' '_')"
export "CARGO_TARGET_${TRIPLE_ENV}_LINKER=$TOOLCHAIN/$CLANG"
export "CARGO_TARGET_${TRIPLE_ENV}_AR=$TOOLCHAIN/llvm-ar"

echo "==> SiteCam $VERSION (code $VERSION_CODE), ABI $ABI, triple $TRIPLE"
echo "    SDK=$SDK"
echo "    NDK=$NDK"

command -v cargo >/dev/null || { echo "cargo not found" >&2; exit 1; }
for t in aapt2 d8 zipalign apksigner; do
  [ -x "$BT/$t" ] || { echo "missing build-tool: $BT/$t" >&2; exit 1; }
done
[ -f "$PLATFORM" ] || { echo "missing platform jar: $PLATFORM" >&2; exit 1; }

echo "==> cleaning"
rm -rf "$OUT"
mkdir -p "$OUT/compiled" "$OUT/classes" "$OUT/dex" "$OUT/gen" "$OUT/stage/lib/$ABI" "$DIST"

echo "==> rust ($TRIPLE)"
cd "$ROOT/core"
CARGO_TARGET_DIR="$ROOT/core/target" cargo build --release --target "$TRIPLE"
cp "$ROOT/core/target/$TRIPLE/release/libsitecam.so" "$OUT/stage/lib/$ABI/"
ls -lh "$OUT/stage/lib/$ABI/libsitecam.so"

echo "==> aapt2 compile"
"$BT/aapt2" compile --dir "$APP/res" -o "$OUT/compiled/res.zip"

echo "==> aapt2 link"
"$BT/aapt2" link \
  -o "$OUT/base.apk" \
  -I "$PLATFORM" \
  --manifest "$APP/AndroidManifest.xml" \
  -R "$OUT/compiled/res.zip" \
  --java "$OUT/gen" \
  --auto-add-overlay

echo "==> javac"
find "$APP/java" "$OUT/gen" -name '*.java' > "$OUT/sources.txt"
javac -source 11 -target 11 -nowarn \
  -classpath "$PLATFORM" \
  -d "$OUT/classes" \
  @"$OUT/sources.txt"

echo "==> d8"
find "$OUT/classes" -name '*.class' > "$OUT/classes.txt"
"$BT/d8" --release --min-api 26 --lib "$PLATFORM" --output "$OUT/dex" @"$OUT/classes.txt"

echo "==> package"
cp "$OUT/base.apk" "$OUT/unsigned.apk"
( cd "$OUT/stage" && zip -q -r -0 "$OUT/unsigned.apk" lib )
( cd "$OUT/dex" && zip -q -0 "$OUT/unsigned.apk" classes.dex )

echo "==> zipalign"
"$BT/zipalign" -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

APK="$DIST/SiteCam-$VERSION-$ABI.apk"

if [ "${SIGN:-1}" = "0" ]; then
  cp "$OUT/aligned.apk" "$APK"
  echo "==> unsigned APK: $APK"
else
  # Permanent release keystore lives OUTSIDE the repo. Env overrides:
  # KEYSTORE, KS_PASS (or KS_PASS_FILE), KS_ALIAS.
  PRIVATE_KS="$HOME/workspace/private/sitecam-signing/sitecam-release.keystore"
  if [ -z "${KEYSTORE:-}" ] && [ -f "$PRIVATE_KS" ]; then KEYSTORE="$PRIVATE_KS"; fi
  KEYSTORE="${KEYSTORE:-$ROOT/release.keystore}"
  if [ -z "${KS_PASS:-}" ] && [ -n "${KS_PASS_FILE:-}" ] && [ -f "$KS_PASS_FILE" ]; then
    KS_PASS="$(cat "$KS_PASS_FILE")"
  fi
  if [ -z "${KS_PASS:-}" ] && [ "$KEYSTORE" = "$PRIVATE_KS" ] && \
     [ -f "$HOME/workspace/private/sitecam-signing/keystore-password.txt" ]; then
    KS_PASS="$(cat "$HOME/workspace/private/sitecam-signing/keystore-password.txt")"
  fi
  # Default password is ONLY for the throwaway CI keystore generated below.
  KS_PASS="${KS_PASS:-sitecam-ci-throwaway}"
  KS_ALIAS="${KS_ALIAS:-sitecam}"
  if [ ! -f "$KEYSTORE" ]; then
    echo "==> WARNING: no release keystore at $KEYSTORE — generating a THROWAWAY one."
    echo "    WARNING: throwaway-signed APKs cannot update over permanent-signed installs. Do not publish."
    KEYSTORE="$OUT/ci.keystore"
    keytool -genkeypair -keystore "$KEYSTORE" -alias "$KS_ALIAS" \
      -keyalg RSA -keysize 2048 -validity 365 \
      -storepass "$KS_PASS" -keypass "$KS_PASS" \
      -dname "CN=SiteCam CI, OU=Build, O=SiteCam, C=US" 2>&1 | tail -1
  fi
  echo "==> apksigner"
  "$BT/apksigner" sign \
    --ks "$KEYSTORE" --ks-pass "pass:$KS_PASS" --ks-key-alias "$KS_ALIAS" \
    --key-pass "pass:$KS_PASS" \
    --out "$APK" \
    "$OUT/aligned.apk"
  "$BT/apksigner" verify --verbose "$APK" | head -6
fi

echo "==> verify manifest"
"$BT/aapt2" dump badging "$APK" | grep -E "^package|launchable-activity" | head -3
"$BT/zipalign" -c -v 4 "$APK" >/dev/null && echo "    zipalign: ok"

echo "==> done: $APK"
ls -lh "$APK"
