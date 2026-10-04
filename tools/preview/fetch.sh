#!/usr/bin/env bash
# Fetches Google's layoutlib (the renderer behind Android Studio's layout preview) into the user's
# cache (~/.cache/leantavern/layoutlib, ~400 MB unpacked), kept between runs and out of the project.
# Development only: used by tools/preview to draw screens without an emulator, never part of the APK.
# Every file is pinned by SHA-256; a mismatch aborts. Prints the directory it used.
set -euo pipefail
cd "$(dirname "$0")/../.."

GOOGLE=https://dl.google.com/android/maven2/com/android/tools/layoutlib
CENTRAL=https://repo1.maven.org/maven2
DEST=${XDG_CACHE_HOME:-$HOME/.cache}/leantavern/layoutlib
mkdir -p "$DEST"

# url, sha256. layoutlib expects its host to provide org.xmlpull (kxml2), ninepatch and Guava.
FILES=(
    "$GOOGLE/layoutlib/15.1.4/layoutlib-15.1.4.jar 706f0d3eced06d080a50007608e6f84a777bcc43140aaf47ea0543f9acf87f9f"
    "$GOOGLE/layoutlib-runtime/15.1.4/layoutlib-runtime-15.1.4-linux.jar 3ff016e3cabd7baec9ea67cf63e76b6b715ea69eac3b0250847cdf014afa7331"
    "$GOOGLE/layoutlib-resources/15.1.4/layoutlib-resources-15.1.4.jar b8fdfb2adc72e524418dc401e2e6bdf110982b6f61d5e987ce92e9418749f833"
    "$GOOGLE/layoutlib-api/31.7.3/layoutlib-api-31.7.3.jar 98bae36ff051e114dd4eef5effa80fbe5e552944f4233ce892160da2cd9eeaed"
    "https://dl.google.com/android/maven2/com/android/tools/ninepatch/31.7.3/ninepatch-31.7.3.jar 12cbb4cb936157728076660320c7e1bc7ea14eb925421e4f7029a9a5a350a2c0"
    "$CENTRAL/net/sf/kxml/kxml2/2.3.0/kxml2-2.3.0.jar f264dd9f79a1fde10ce5ecc53221eff24be4c9331c830b7d52f2f08a7b633de2"
    "$CENTRAL/com/google/guava/guava/32.0.1-jre/guava-32.0.1-jre.jar bd7fa227591fb8509677d0d1122cf95158f3b8a9f45653f58281d879f6dc48c5"
    "$CENTRAL/com/google/guava/failureaccess/1.0.1/failureaccess-1.0.1.jar a171ee4c734dd2da837e4b16be9df4661afab72a41adaf31eb84dfdaf936ca26"
)

for entry in "${FILES[@]}"; do
    read -r url sha <<<"$entry"
    out=$DEST/$(basename "$url")
    if [[ -f $out ]] && echo "$sha  $out" | sha256sum -c --quiet 2>/dev/null; then
        continue
    fi
    # Both hosts intermittently refuse some networks (Tor, VPNs), so retry and resume.
    for _ in $(seq 1 30); do
        curl -sfL --proto '=https' -C - -o "$out.part" "$url" && break || sleep 2
    done
    echo "$sha  $out.part" | sha256sum -c --quiet || { rm -f "$out.part"; echo "checksum mismatch: $url" >&2; exit 1; }
    mv "$out.part" "$out"
    echo "fetched $(basename "$url")" >&2
done

# The runtime jar carries native code, fonts, ICU data and framework resources; unpack once.
if [[ ! -d $DEST/runtime ]]; then
    mkdir -p "$DEST/runtime.tmp"
    (cd "$DEST/runtime.tmp" && unzip -q ../layoutlib-runtime-15.1.4-linux.jar && unzip -q -o ../layoutlib-resources-15.1.4.jar)
    mv "$DEST/runtime.tmp" "$DEST/runtime"
fi
echo "$DEST"
