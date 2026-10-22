#!/usr/bin/env bash
# Renders the app's screens with layoutlib (see fetch.sh) to build/render/app/<screen>.png, and puts
# each next to SillyTavern's (build/render/st, from tools/st-capture/capture.py) in build/render/compare.
#   render.sh [screen ...]     (no names: every screen in PreviewScreens)
set -euo pipefail
cd "$(dirname "$0")/../.."
L=$(tools/preview/fetch.sh)

OUT=build/render
mkdir -p "$OUT/app" "$OUT/compare"
CLASSES=$(mktemp -d)
trap 'rm -rf "$CLASSES"' EXIT
CP=$(ls "$L"/*.jar | grep -v -e runtime -e resources | paste -sd:)
# App code builds against layoutlib's framework classes here, instead of android.jar. The activity
# and the file picker use APIs layoutlib lacks: tools/preview/stubs stands in for them.
javac -nowarn -encoding UTF-8 -cp "$CP" -d "$CLASSES" \
    $(find app/src -maxdepth 5 -name '*.java' -not -name 'MainActivity.java' -not -name 'Vault.java' \
        -not -name 'Documents.java' -not -name 'Background.java' -not -name 'Session.java') \
    $(find tools/preview/src tools/preview/stubs -maxdepth 5 -name '*.java')
RUN=(java -Xmx2g -cp "$CLASSES:$CP" org.leantavern.preview.Preview)
SCREENS=("$@")
[ $# -gt 0 ] || mapfile -t SCREENS < <("${RUN[@]}" --list)
for screen in "${SCREENS[@]}"; do
    timeout 120 "${RUN[@]}" "$L/runtime" app/assets:tools/preview/assets "$OUT/app" "$screen"
    if [[ -f $OUT/st/$screen.png ]]; then
        python3 tools/st-capture/montage.py "$OUT/compare/$screen.png" "$OUT/st/$screen.png" "$OUT/app/$screen.png"
    fi
done
