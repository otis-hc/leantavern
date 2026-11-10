#!/usr/bin/env bash
# Builds build/$APP.apk (arm64) with the bare Android SDK + NDK tools (no Gradle).
#   ANDROID_HOME       SDK with build-tools;$BUILD_TOOLS and platforms;android-$API
#   ANDROID_NDK_HOME   NDK for the Rust bridge
#   NEW_KEY=1          create the signing key if it's missing (first build only)
#   JOBS               parallel cargo jobs, default 2
# Signing key: keys/release.jks + keys/release.jks.pass (gitignored; override below). Back up both:
# updates to installed apps must be signed with the same key.
# Needs a JDK (17+), Python 3 (scripts/credits.py), zip.
set -euo pipefail
cd "$(dirname "$0")"

APP=leantavern
# 30: Keystore keys bound to biometric-or-credential auth per use.
MIN_SDK=30
API=35
BUILD_TOOLS=35.0.1
KS=keys/release.jks

JOBS=${JOBS:-2}
SDK=${ANDROID_HOME:?set ANDROID_HOME to the Android SDK}
NDK=${ANDROID_NDK_HOME:?set ANDROID_NDK_HOME to the Android NDK}
BT=$SDK/build-tools/$BUILD_TOOLS
JAR=$SDK/platforms/android-$API/android.jar
LLVM=$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin
APK=build/$APP.apk
# Its own target/, whatever the environment says: apps sharing one would collide on `bridge`.
export CARGO_TARGET_DIR=$PWD/target
TARGET=$CARGO_TARGET_DIR/aarch64-linux-android/release

die() { echo "$*" >&2; exit 1; }
[[ -d $BT ]] || die "missing $BT: install build-tools;$BUILD_TOOLS"
[[ -f $JAR ]] || die "missing $JAR: install platforms;android-$API"
[[ -d $LLVM ]] || die "missing $LLVM: ANDROID_NDK_HOME isn't an NDK"
if [[ ! -f $KS || ! -f $KS.pass ]] && [[ ${NEW_KEY:-} != 1 ]]; then
    die "no signing key at $KS (+ .pass): restore your backup there, or run with NEW_KEY=1"
fi

mkdir -p build
# Intermediates live here only while building.
OUT=$(mktemp -d build/.apk.XXXXXX)
trap 'rm -rf "$OUT"' EXIT
mkdir -p "$OUT/gen" "$OUT/classes" "$OUT/lib/arm64-v8a" "$OUT/assets"

# No C is compiled: the NDK only links.
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER=$LLVM/aarch64-linux-android$MIN_SDK-clang
cargo build -q -p bridge --release --locked -j "$JOBS" --target aarch64-linux-android
cp "$TARGET/libbridge.so" "$OUT/lib/arm64-v8a/"

# License & Credits: the notices of everything linked in, from the lockfile.
python3 -I scripts/credits.py "$OUT/assets/credits.txt"

"$BT/aapt2" compile --dir app/res -o "$OUT/res.zip"
"$BT/aapt2" link -o "$OUT/unsigned.apk" -I "$JAR" -A app/assets -A "$OUT/assets" \
    --manifest app/AndroidManifest.xml \
    --min-sdk-version $MIN_SDK --target-sdk-version $API \
    --java "$OUT/gen" "$OUT/res.zip"

javac --release 17 -Xlint:all -Werror -encoding UTF-8 -cp "$JAR" \
    -d "$OUT/classes" $(find app/src "$OUT/gen" -maxdepth 4 -name '*.java')
"$BT/d8" --release --min-api $MIN_SDK --lib "$JAR" --output "$OUT" $(find "$OUT/classes" -maxdepth 4 -name '*.class')
zip -qj "$OUT/unsigned.apk" "$OUT/classes.dex"
(cd "$OUT" && zip -q -0 unsigned.apk lib/arm64-v8a/*.so)
"$BT/zipalign" -f -P 16 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

if [[ ! -f $KS ]]; then
    (umask 077; mkdir -p "$(dirname "$KS")"; head -c 32 /dev/urandom | base64 | tr -d '/+=' > "$KS.pass")
    keytool -genkeypair -keystore "$KS" -storepass:file "$KS.pass" -alias release \
        -keyalg EC -groupname secp256r1 -sigalg SHA256withECDSA -validity 10000 -dname "CN=$APP"
    chmod 600 "$KS"
    echo "created signing key $KS: back it up together with $KS.pass" >&2
fi
# No v4 signature: its .idsig side file only serves adb's incremental install.
"$BT/apksigner" sign --ks "$KS" --ks-pass "file:$KS.pass" --v4-signing-enabled false --out "$APK" "$OUT/aligned.apk"
"$BT/apksigner" verify "$APK"
echo "built $APK ($(du -h "$APK" | cut -f1))"
