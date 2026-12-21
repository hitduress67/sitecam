#!/usr/bin/env bash
# SiteCam APK build without Gradle:
#   cargo + aapt2/javac/R8 (in parallel) -> package -> zipalign -> apksigner
#
#   ./build.sh                     # arm64-v8a (phones), signed with the permanent
#                                  # release keystore when present (see README "Signing")
#   ABI=x86_64 ./build.sh          # emulator/CI ABI
#   VERSION=0.9.1 ./build.sh       # override the version taken from the manifest
#   SIGN=0 ./build.sh              # skip signing (CI smoke test)
#   R8=0 ./build.sh                # plain d8 dex instead of R8 shrink/obfuscate
#   BUILD_PARALLEL=0 ./build.sh    # build Rust before Java, not alongside it
#
# Packaging contract (manifest relies on it, check_apk.py asserts it):
# libsitecam.so and classes.dex are STORED uncompressed, the .so
# 16 KiB-aligned, so extractNativeLibs=false + useEmbeddedDex=true
# let Android mmap both from the APK with no extracted copies.
set -euo pipefail

export LC_ALL="${LC_ALL:-C.UTF-8}"
export PATH="$HOME/.cargo/bin:$PATH"
# Deterministic, cache-friendly release builds.
export CARGO_INCREMENTAL=0
export ZERO_AR_DATE=1

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
APP="$ROOT/app/src/main"
OUT="$ROOT/build"
DIST="$ROOT/dist"

# Highest versioned subdir of $1 matching glob $2, or empty.
highest_dir() {
  ls -d "$1"/$2 2>/dev/null | sort -V | tail -1 || true
}

SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/android-sdk}}"
BT="${BUILD_TOOLS:-$(highest_dir "$SDK/build-tools" '*')}"
NDK="${ANDROID_NDK_HOME:-$(highest_dir "$SDK/ndk" '*')}"

VERSION="${VERSION:-$(sed -n 's/.*android:versionName="\([^"]*\)".*/\1/p' "$APP/AndroidManifest.xml")}"
VERSION_CODE="${VERSION_CODE:-$(sed -n 's/.*android:versionCode="\([^"]*\)".*/\1/p' "$APP/AndroidManifest.xml")}"
TARGET_SDK="$(sed -n 's/.*android:targetSdkVersion="\([0-9]*\)".*/\1/p' "$APP/AndroidManifest.xml")"
MIN_SDK="$(sed -n 's/.*android:minSdkVersion="\([0-9]*\)".*/\1/p' "$APP/AndroidManifest.xml")"

# Compile against the targetSdk platform, NOT the newest installed:
# javac/aapt2 against android-36 would happily accept API 35/36
# calls that crash on the Android 14 devices targetSdk 34 promises
# to support, and nothing else in this pipeline lints for that.
if [ -n "${PLATFORM_JAR:-}" ]; then
  PLATFORM="$PLATFORM_JAR"
elif [ -f "$SDK/platforms/android-$TARGET_SDK/android.jar" ]; then
  PLATFORM="$SDK/platforms/android-$TARGET_SDK/android.jar"
else
  PLATFORM="$(highest_dir "$SDK/platforms" 'android-*')/android.jar"
  echo "==> WARNING: platforms/android-$TARGET_SDK not installed;" >&2
  echo "    compiling against $PLATFORM instead — API-level misuse" >&2
  echo "    above $TARGET_SDK will NOT be caught. Install it with:" >&2
  echo "    sdkmanager \"platforms;android-$TARGET_SDK\"" >&2
fi

ABI="${ABI:-arm64-v8a}"
case "$ABI" in
  arm64-v8a)   TRIPLE=aarch64-linux-android;    CLANG=aarch64-linux-android26-clang ;;
  x86_64)      TRIPLE=x86_64-linux-android;     CLANG=x86_64-linux-android26-clang ;;
  armeabi-v7a) TRIPLE=armv7-linux-androideabi;  CLANG=armv7a-linux-androideabi26-clang ;;
  *) echo "unknown ABI: $ABI" >&2; exit 1 ;;
esac

TOOLCHAIN="$(ls -d "$NDK"/toolchains/llvm/prebuilt/* 2>/dev/null | head -1 || true)/bin"
TRIPLE_ENV="$(echo "$TRIPLE" | tr 'a-z' 'A-Z' | tr '-' '_')"
export "CARGO_TARGET_${TRIPLE_ENV}_LINKER=$TOOLCHAIN/$CLANG"
export "CARGO_TARGET_${TRIPLE_ENV}_AR=$TOOLCHAIN/llvm-ar"

echo "==> SiteCam $VERSION (code $VERSION_CODE), ABI $ABI, triple $TRIPLE"
echo "    SDK=$SDK"
echo "    build-tools=$BT platform=$PLATFORM"
echo "    NDK=$NDK"

for t in cargo javac python3; do
  command -v "$t" >/dev/null || { echo "$t not found" >&2; exit 1; }
done
for t in aapt2 d8 zipalign apksigner; do
  [ -x "$BT/$t" ] || { echo "missing build-tool: $BT/$t" >&2; exit 1; }
done
[ -f "$PLATFORM" ] || { echo "missing platform jar: $PLATFORM" >&2; exit 1; }
[ -x "$TOOLCHAIN/$CLANG" ] || { echo "missing NDK clang: $TOOLCHAIN/$CLANG" >&2; exit 1; }
[ -x "$TOOLCHAIN/llvm-strip" ] || { echo "missing llvm-strip: $TOOLCHAIN/llvm-strip" >&2; exit 1; }

echo "==> cleaning"
rm -rf "$OUT"
mkdir -p "$OUT/compiled" "$OUT/classes" "$OUT/dex" "$OUT/gen" "$OUT/stage/lib/$ABI" "$DIST"

# Rust size/reproducibility flags, appended to any caller RUSTFLAGS:
# - remap build-machine paths out of panic messages (smaller .so,
#   no /home/<user> or runner paths baked in, reproducible);
# - force-unwind-tables=no: panic=abort already gives up unwinding
#   (see core/Cargo.toml), so most of .eh_frame is dead weight;
# - --icf=all folds identical functions in the linker;
# - max-page-size=16384 on 64-bit ABIs so the .so LOAD segments
#   stay loadable on 16 KiB-page devices whatever NDK is used.
RUSTFLAGS="${RUSTFLAGS:-} --remap-path-prefix=$ROOT=. --remap-path-prefix=$HOME=/build"
RUSTFLAGS="$RUSTFLAGS -C force-unwind-tables=no -C link-arg=-Wl,--icf=all"
case "$ABI" in
  arm64-v8a|x86_64) RUSTFLAGS="$RUSTFLAGS -C link-arg=-Wl,-z,max-page-size=16384" ;;
esac
export RUSTFLAGS

build_rust() {
  # --locked: a build must never silently rewrite Cargo.lock.
  ( cd "$ROOT/core" && CARGO_TARGET_DIR="$ROOT/core/target" \
      cargo build --release --locked --target "$TRIPLE" )
}

RUST_PID=""
if [ "${BUILD_PARALLEL:-1}" != "0" ]; then
  # Rust and Java pipelines are independent until packaging; run
  # them side by side (CI has the cores) and surface the Rust log
  # when it finishes. Kill it if the Java side fails first.
  echo "==> rust ($TRIPLE, background) + java pipeline"
  build_rust >"$OUT/rust.log" 2>&1 &
  RUST_PID=$!
  trap '[ -n "$RUST_PID" ] && kill "$RUST_PID" 2>/dev/null || true' EXIT
else
  echo "==> rust ($TRIPLE)"
  build_rust
fi

echo "==> aapt2 compile"
"$BT/aapt2" compile --dir "$APP/res" -o "$OUT/compiled/res.zip"

echo "==> aapt2 link"
# --no-version-vectors: minSdk 26 renders vector drawables
# natively; never generate the pre-24 rasterised copies.
"$BT/aapt2" link \
  -o "$OUT/base.apk" \
  -I "$PLATFORM" \
  --manifest "$APP/AndroidManifest.xml" \
  -R "$OUT/compiled/res.zip" \
  --java "$OUT/gen" \
  --no-version-vectors \
  --auto-add-overlay

echo "==> javac"
# Sorted inputs: find order is filesystem-dependent and would
# otherwise leak into the dex. -g:none drops line-number/source
# debug tables from the shipped dex (stack traces keep class and
# method names); -encoding pins source decoding (emoji literals).
find "$APP/java" "$OUT/gen" -name '*.java' | LC_ALL=C sort > "$OUT/sources.txt"
javac -source 11 -target 11 -nowarn -g:none -encoding UTF-8 \
  -classpath "$PLATFORM" \
  -d "$OUT/classes" \
  @"$OUT/sources.txt"

find "$OUT/classes" -name '*.class' | LC_ALL=C sort > "$OUT/classes.txt"
if [ "${R8:-1}" != "0" ] && [ -f "$BT/lib/d8.jar" ]; then
  # R8 shrink + obfuscate (keep rules: scripts/r8-keep.pro).
  # Mapping file stays in build/ for de-obfuscating stack traces;
  # it is never packaged.
  echo "==> r8 (shrink/obfuscate; R8=0 for plain d8)"
  java -cp "$BT/lib/d8.jar" com.android.tools.r8.R8 \
    --release --min-api "$MIN_SDK" --lib "$PLATFORM" \
    --pg-conf "$ROOT/scripts/r8-keep.pro" \
    --pg-map-output "$OUT/mapping.txt" \
    --output "$OUT/dex" @"$OUT/classes.txt"
else
  echo "==> d8 (no R8: larger, unobfuscated dex)"
  "$BT/d8" --release --min-api "$MIN_SDK" --lib "$PLATFORM" \
    --output "$OUT/dex" @"$OUT/classes.txt"
fi

if [ -n "$RUST_PID" ]; then
  if ! wait "$RUST_PID"; then
    cat "$OUT/rust.log" >&2
    echo "rust build failed (log above)" >&2
    exit 1
  fi
  trap - EXIT
  cat "$OUT/rust.log"
fi

cp "$ROOT/core/target/$TRIPLE/release/libsitecam.so" "$OUT/stage/lib/$ABI/"
# Cargo strip="symbols" already ran; also drop the .comment
# section (compiler banner) from the staged copy.
"$TOOLCHAIN/llvm-strip" --strip-all -R .comment "$OUT/stage/lib/$ABI/libsitecam.so"
ls -lh "$OUT/stage/lib/$ABI/libsitecam.so" "$OUT/dex/classes.dex"

echo "==> package"
cp "$OUT/base.apk" "$OUT/unsigned.apk"
# Append dex + .so STORED (see packaging contract above) with
# fixed timestamps and no directory entries: byte-reproducible
# for identical inputs, and no zip(1) dependency. Dex first so
# the .so lands last for zipalign page alignment.
python3 - "$OUT/unsigned.apk" "$OUT/dex/classes.dex" \
  "$OUT/stage/lib/$ABI/libsitecam.so" "lib/$ABI/libsitecam.so" <<'PY'
import sys
import zipfile

apk, dex, so, so_name = sys.argv[1:5]
with zipfile.ZipFile(apk, "a", compression=zipfile.ZIP_STORED) as z:
    for path, name in ((dex, "classes.dex"), (so, so_name)):
        info = zipfile.ZipInfo(name, date_time=(1980, 1, 1, 0, 0, 0))
        info.compress_type = zipfile.ZIP_STORED
        info.external_attr = 0o644 << 16
        with open(path, "rb") as fh:
            z.writestr(info, fh.read())
PY

echo "==> zipalign"
# -P 16 page-aligns the stored .so for 16 KiB-page devices
# (build-tools 35+); older zipalign only knows 4 KiB -p.
if { "$BT/zipalign" 2>&1 || true; } | grep -q -- '-P <pagesize'; then
  ZIPALIGN_PAGE="-P 16"
else
  echo "    WARNING: zipalign has no -P (build-tools < 35);" >&2
  echo "    .so will be 4 KiB-aligned only — may not load on" >&2
  echo "    16 KiB-page devices with extractNativeLibs=false." >&2
  ZIPALIGN_PAGE="-p"
fi
# shellcheck disable=SC2086 # ZIPALIGN_PAGE is a fixed flag pair
"$BT/zipalign" -f $ZIPALIGN_PAGE 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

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
    command -v keytool >/dev/null || { echo "keytool not found" >&2; exit 1; }
    keytool -genkeypair -keystore "$KEYSTORE" -alias "$KS_ALIAS" \
      -keyalg RSA -keysize 2048 -validity 365 \
      -storepass "$KS_PASS" -keypass "$KS_PASS" \
      -dname "CN=SiteCam CI, OU=Build, O=SiteCam, C=US" 2>&1 | tail -1
  fi
  echo "==> apksigner"
  # minSdk 26 verifies v2 signatures (API 24+), so v1 JAR signing
  # is dead weight (META-INF/*.SF|RSA|MF, slower install verify);
  # v4/idsig only serves Play incremental delivery, which
  # re-signs anyway — both off.
  "$BT/apksigner" sign \
    --ks "$KEYSTORE" --ks-pass "pass:$KS_PASS" --ks-key-alias "$KS_ALIAS" \
    --key-pass "pass:$KS_PASS" \
    --v1-signing-enabled false --v4-signing-enabled false \
    --out "$APK" \
    "$OUT/aligned.apk"
  "$BT/apksigner" verify --verbose "$APK" | head -6
fi

echo "==> verify manifest"
"$BT/aapt2" dump badging "$APK" | grep -E "^package|launchable-activity" | head -3
# shellcheck disable=SC2086 # ZIPALIGN_PAGE is a fixed flag pair
"$BT/zipalign" -c $ZIPALIGN_PAGE 4 "$APK" >/dev/null && echo "    zipalign: ok"

echo "==> done: $APK ($(wc -c <"$APK" | tr -d ' ') bytes)"
ls -lh "$APK"
if command -v sha256sum >/dev/null; then sha256sum "$APK"; fi
