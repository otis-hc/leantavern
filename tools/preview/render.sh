#!/usr/bin/env bash
# Renders the app's screens with layoutlib (see fetch.sh) to build/render/app/<screen>.png.
#   render.sh [screen ...]     (no names: every screen in PreviewScreens)
set -euo pipefail
cd "$(dirname "$0")/../.."
L=$(tools/preview/fetch.sh)

OUT=build/render
mkdir -p "$OUT/app"
CLASSES=$(mktemp -d)
GEN=$(mktemp -d)
trap 'rm -rf "$CLASSES" "$GEN"' EXIT
# App code reaches its drawables through R: one id per file in app/res/drawable, which Preview
# reads back from this class and resolves to the file.
{
    echo 'package org.leantavern; public final class R { private R() {}'
    echo '    public static final class drawable { private drawable() {}'
    id=$((0x7f080000))
    for f in app/res/drawable/*.xml; do
        echo "        public static final int $(basename "$f" .xml) = $id;"
        id=$((id + 1))
    done
    echo '} }'
} > "$GEN/R.java"
CP=$(ls "$L"/*.jar | grep -v -e runtime -e resources | paste -sd:)
# App code builds against layoutlib's framework classes here, instead of android.jar. The activity
# and the file picker use APIs layoutlib lacks, and the core is native: tools/preview/stubs stands in for them.
javac -nowarn -encoding UTF-8 -cp "$CP" -d "$CLASSES" \
    $(find app/src -maxdepth 5 -name '*.java' -not -name 'MainActivity.java' -not -name 'Vault.java' \
        -not -name 'Documents.java' -not -name 'Background.java' -not -name 'Session.java' \
        -not -name 'Core.java') \
    $(find tools/preview/src tools/preview/stubs -maxdepth 5 -name '*.java') "$GEN/R.java"
RUN=(java -Xmx2g -cp "$CLASSES:$CP" org.leantavern.preview.Preview)
SCREENS=("$@")
[ $# -gt 0 ] || mapfile -t SCREENS < <("${RUN[@]}" --list)
for screen in "${SCREENS[@]}"; do
    timeout 120 "${RUN[@]}" "$L/runtime" app/res app/assets:tools/preview/assets "$OUT/app" "$screen"
done
