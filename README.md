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

## Extensions

Built in, with no third-party code (the cubes icon):

- **Summarize**: every few messages, the older ones are folded into a running summary that the
  prompt carries in their place. The newest messages are always sent as they are.
- **D&D Dice**: *Roll dice* in the message box's menu rolls 1–4 dice from the app's cryptographic
  generator. Optionally, every request carries a fresh roll (`[Random roll: 7/20]`) for the AI to
  use when an outcome comes down to chance.
- **AI Memory**: short private notes the model keeps for itself (secrets, plans, what you haven't
  learned yet), each shown in every prompt until it's removed or its turns run out. A note belongs
  to the message that made it: delete or swipe that message, or branch the chat above it, and the
  note goes too. A reply's notes are in its thinking block, closed by default. By default a small separate request (the curator) edits them
  after replies, so its cost doesn't grow with the chat. Alternatively, the chat's own model gets
  the `memory` tool.

Summaries and the curator can use a cheaper connection (Extensions → Background Connection).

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
