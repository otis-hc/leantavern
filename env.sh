#!/usr/bin/env bash
# Local Android build environment.  Source this file before building LeanTavern.
# Everything downloaded for the project lives on the VeraCrypt volume.
export LEANTAVERN_TOOLS="/media/veracrypt10/leantavern-tooling"
export JAVA_HOME="$LEANTAVERN_TOOLS/jdk-17"
export ANDROID_HOME="$LEANTAVERN_TOOLS/android-sdk"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
_leantavern_ndk_version=$(find "$ANDROID_HOME/ndk" -mindepth 1 -maxdepth 1 -type d -printf '%f\n' | sort -V | tail -n 1)
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/${_leantavern_ndk_version:?run /media/veracrypt10/setup-leantavern-tools.sh first}"
export ANDROID_NDK_ROOT="$ANDROID_NDK_HOME"
export CARGO_HOME="$LEANTAVERN_TOOLS/cargo"
export RUSTUP_HOME="$LEANTAVERN_TOOLS/rustup"
export CARGO_TARGET_DIR="$LEANTAVERN_TOOLS/cargo-target"
export LEANTAVERN_KEYSTORE="$LEANTAVERN_TOOLS/keys/release.jks"
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$CARGO_HOME/bin:$PATH"
unset _leantavern_ndk_version
