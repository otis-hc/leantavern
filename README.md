# LeanTavern

A native Android app for character chat: characters, personas, lorebooks and a prompt manager,
with no server and no browser. A Rust core handles storage, prompt building and the network. The
interface is drawn with plain Android views.

- **Android 11+ (API 30), arm64**
- **Any OpenAI-compatible server**: hosted APIs, or a backend on the phone or your local network
- **Saved models**: star the models you use on each connection (API Connection → Model), then
  switch between them with a tap, there or from the chat menu
- **Encrypted at rest**, with the key held by the Android Keystore
- **Encrypted Client Hello** wherever the server publishes it, found over DNSCrypt, so the network
  doesn't see which server you talk to
- **Search** every chat by its name or the words in it
- **Your own look**: text, italics, quote and background colors, chat text size, flat or bubble
  messages, and avatar shape (User Settings → Theme)
- **Backup and restore** as one file (User Settings → Backup), everything but your API keys. The
  file isn't encrypted. Restore keeps local API keys only when the key ID and server URL
  match exactly. Other keys are deleted.
- **0BSD**: use it for anything, no conditions

## Extensions

Built in, with no third-party code (the cubes icon):

- **Summarize**: every few messages (or words), a running summary is rewritten to cover what
  came since, and the prompt carries it: after the main prompt, before it, or in the chat at a
  depth. It's written from only the new messages, or from the chat's whole prompt. Pause it, edit
  it, or step back to the previous one.
- **D&D Dice**: *Roll dice* in the message box's menu rolls 1–4 dice from the app's cryptographic
  generator. Optionally, every request carries a fresh roll (`[Random roll: 7/20]`) for the AI to
  use when an outcome comes down to chance.

Summaries can use a cheaper connection (Extensions → Background Connection).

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

## License

Licensed under the [0BSD license](https://opensource.org/license/0bsd).

Unless you explicitly state otherwise, any contribution intentionally submitted for inclusion in
this project shall be licensed as above, without any additional terms or conditions.

LeanTavern is an independent project, not affiliated with or endorsed by SillyTavern. It contains
no SillyTavern code: it reimplements SillyTavern's behavior and file formats for compatibility.
"SillyTavern" is used only to describe what LeanTavern is compatible with.
