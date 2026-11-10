# LeanTavern

A native Android app for character chat: characters, personas, lorebooks and a prompt manager,
with no server and no browser. A Rust core handles storage, prompt building and the network. The
interface is drawn with plain Android views.

> **Status:** early (0.1.0). Chat, characters, personas, lorebooks, Chat Completion and image
> generation work. Some
> features aren't built yet; see [Not yet available](#not-yet-available).

- **Android 11+ (API 30), arm64**
- **Any OpenAI-compatible server**: hosted APIs, or a backend on the phone or your local network
- **Encrypted at rest**, with the key held by the Android Keystore
- **0BSD**: use it for anything, no conditions

## Building

The APK is built from the plain Android SDK and NDK tools, without Gradle:

```sh
export ANDROID_HOME=/path/to/android-sdk # build-tools;35.0.1 and platforms;android-35
export ANDROID_NDK_HOME=/path/to/ndk
./build.sh                               # → build/leantavern.apk (arm64)
```

- The signing key lives in `keys/release.jks`, its password in `keys/release.jks.pass` (both
  gitignored). **Back up both**: updates must be signed with the same key. The first build
  needs `NEW_KEY=1` to create it; after that, a missing key stops the build instead of making a new one.
- `JOBS` sets build parallelism (default 2).

### Previewing the UI without a device

`tools/preview/render.sh [screen ...]` draws the app's screens with Android Studio's layout
renderer (layoutlib, fetched once into `~/.cache` and pinned by SHA-256) to `build/render/app/`.

## License

Licensed under the [0BSD license](https://opensource.org/license/0bsd).

Unless you explicitly state otherwise, any contribution intentionally submitted for inclusion in
this project shall be licensed as above, without any additional terms or conditions.

Fonts, icons, libraries and data by others are credited in [NOTICE.md](NOTICE.md).

LeanTavern is an independent project, not affiliated with or endorsed by SillyTavern. It contains
no SillyTavern code: it reimplements SillyTavern's behavior and file formats for compatibility.
"SillyTavern" is used only to describe what LeanTavern is compatible with.
