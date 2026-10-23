#!/usr/bin/env bash
# Builds build/leantavern.apk (arm64) with the bare Android SDK + NDK tools (no Gradle).
#   ANDROID_HOME          SDK with build-tools;$BUILD_TOOLS and platforms;android-$API
#   ANDROID_NDK_HOME      NDK for the Rust bridge
#   LEANTAVERN_KEYSTORE   signing keystore (created on first run), password in $LEANTAVERN_KEYSTORE.pass;
#                         keep it, updates must use the same key
# TLS runs on AWS-LC's FIPS module, whose build needs Go, CMake and Perl.
# Python 3 writes the License & Credits page (scripts/credits.py).
set -euo pipefail
cd "$(dirname "$0")"

API=35
BUILD_TOOLS=35.0.1
# 30: Keystore keys bound to biometric-or-credential auth per use.
MIN_SDK=30
JOBS=${JOBS:-2}

SDK=${ANDROID_HOME:-$HOME/opt/android-sdk}
NDK=${ANDROID_NDK_HOME:?set ANDROID_NDK_HOME}
BT=$SDK/build-tools/$BUILD_TOOLS
JAR=$SDK/platforms/android-$API/android.jar
LLVM=$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin
KS=${LEANTAVERN_KEYSTORE:-$HOME/.config/leantavern/release.jks}
APK=build/leantavern.apk
TARGET=${CARGO_TARGET_DIR:-target}/aarch64-linux-android/release

mkdir -p build
# Intermediates live here only while building.
OUT=$(mktemp -d build/.apk.XXXXXX)
trap 'rm -rf "$OUT"' EXIT
mkdir -p "$OUT/gen" "$OUT/classes" "$OUT/lib/arm64-v8a"

# SQLCipher and AWS-LC build their C code with the NDK's tools.
export PATH=$LLVM:$PATH
export ANDROID_NDK_ROOT=$NDK
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER=$LLVM/aarch64-linux-android$MIN_SDK-clang
export CC_aarch64_linux_android=$CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER
export CXX_aarch64_linux_android=$LLVM/aarch64-linux-android$MIN_SDK-clang++
export AR_aarch64_linux_android=$LLVM/llvm-ar
export RANLIB_aarch64_linux_android=$LLVM/llvm-ranlib
# aws-lc-fips-sys generates its bindings at build time, against the NDK's headers.
export BINDGEN_EXTRA_CLANG_ARGS_aarch64_linux_android="--target=aarch64-linux-android$MIN_SDK --sysroot=$LLVM/../sysroot"
# A configure without the env above pins AWS-LC's CMake cache to the host, and CMake never re-detects it.
for sys in "$TARGET"/build/aws-lc-fips-sys-*/out/build/CMakeFiles/*/CMakeSystem.cmake; do
    [[ -f $sys ]] && ! grep -q 'CMAKE_SYSTEM_NAME "Android"' "$sys" && rm -rf "${sys%/CMakeFiles/*}"
done
cargo build -q -p bridge --release --locked -j "$JOBS" --target aarch64-linux-android
cp "$TARGET/libbridge.so" "$OUT/lib/arm64-v8a/"
# AWS-LC's FIPS module is a shared library of its own (the module boundary), loaded by the bridge.
FIPS=$("$LLVM/llvm-readelf" -d "$OUT/lib/arm64-v8a/libbridge.so" | grep -o 'libaws_lc_fips[^]]*\.so')
cp "$(ls -t "$TARGET"/build/aws-lc-fips-sys-*/out/build/artifacts/"$FIPS" | head -1)" "$OUT/lib/arm64-v8a/"

# License & Credits: the notices of everything linked in, from the lockfile.
mkdir -p "$OUT/assets"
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
    mkdir -p "$(dirname "$KS")"
    (umask 077; head -c 32 /dev/urandom | base64 | tr -d '/+=' > "$KS.pass")
    keytool -genkeypair -keystore "$KS" -storepass:file "$KS.pass" -alias release \
        -keyalg EC -groupname secp256r1 -sigalg SHA256withECDSA -validity 10000 -dname "CN=leantavern"
    chmod 600 "$KS"
fi
# No v4 signature: its .idsig side file only serves adb's incremental install.
"$BT/apksigner" sign --ks "$KS" --ks-pass "file:$KS.pass" --v4-signing-enabled false --out "$APK" "$OUT/aligned.apk"
"$BT/apksigner" verify "$APK"
echo "built $APK ($(du -h "$APK" | cut -f1))"
