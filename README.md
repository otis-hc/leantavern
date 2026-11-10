# LeanTavern

A native Android rewrite of [SillyTavern](https://github.com/SillyTavern/SillyTavern): the same
characters, personas, lorebooks and prompt manager, without a Node server or a browser. A Rust core
handles storage, prompt building and the network. The interface is drawn with plain Android views
and looks like SillyTavern's.

> **Status:** early (0.1.0). Chat, characters, personas, lorebooks, Chat Completion and image
> generation work. Some
> SillyTavern features aren't built yet; see [Not yet available](#not-yet-available).

- **Android 11+ (API 30), arm64**
- **Any OpenAI-compatible server**: hosted APIs, or a backend on the phone or your local network
- **Encrypted at rest**, with the key held by the Android Keystore
- **0BSD**: use it for anything, no conditions

## How it differs from SillyTavern

LeanTavern follows SillyTavern's behavior wherever it can: field names, card and lorebook formats,
prompt order, World Info activation. It differs in the ways listed below. Click a section to expand it.

<details>
<summary><b>Architecture</b>: one app, no server, no browser</summary>

| | SillyTavern | LeanTavern |
|---|---|---|
| Runtime | Node.js server + web UI in a browser | One Android app |
| UI | HTML/CSS/JS | Native Android views, styled like SillyTavern |
| Core logic | JavaScript, split between server and browser | Rust (`rust/engine`), called from Java through JNI (`rust/bridge`) |
| Storage | JSON/JSONL/PNG files in a data folder | One encrypted tachyon-db database |
| Loading | Lazy | Lazy: lists hold summaries, a chat loads its latest page, and generation reads only what one request needs |
| Plugins | Server plugins and third-party extensions | None (see [Won't be added](#wont-be-added)) |

</details>

<details>
<summary><b>Privacy: no message timestamps</b></summary>

SillyTavern stores and shows a date and time for every message. **LeanTavern doesn't, by design.**

Knowing when you sent a message is of little to no use in a chat with a character. What timestamps
*do* create is a detailed record of when you were active, which can be used to fingerprint you if
the data ever leaves the device, and they cost storage on every message.

- No clock time is stored anywhere in the database. "Recent chats" are ordered by a counter, not by
  dates.
- The *Chat Timestamps* and *Message Timer* options are left out of User Settings.
- The debug log (off by default) records milliseconds since it was turned on, which gives an order
  to read it in but not a time of day.

</details>

<details>
<summary><b>Privacy &amp; security</b>: encrypted at rest, nothing leaks out</summary>

**Data at rest**
- Everything (characters, chats, personas, lorebooks, images, avatars, settings, API keys) lives in
  one tachyon-db file, every byte of it encrypted by glomar (AES-256-GCM-SIV, a key per commit, a
  Merkle tree of page tags against swapped-in old pages). Images are never written anywhere else.
  Nothing else is written, not even temporary data.
- The database key is 32 random bytes, sealed with AES-256-GCM by a non-exportable Android Keystore
  key that only works while the phone is unlocked. On phones that have StrongBox, the key is kept
  there.
- Optional: **Require fingerprint, face or screen lock** (User Settings → Security). This binds the
  key to authentication, so the data can't be read without it.
- Optional on top: **Biometrics only**. The screen lock can't open the data, only a strong
  fingerprint or face. Adding a fingerprint or face (which takes only the screen lock), or removing
  them all, makes the data unreadable for good, so turn it off before changing them.
- **Lock after leaving** closes the database and drops its key from memory on time, even in deep
  sleep. Without authentication the app reopens on its own when you come back; with it, it asks.
  *Erase all data* is on a page of its own behind *Can't unlock?*, and needs `ERASE` typed out.
- The app can only write an API key or check that one is set. It never reads the key back into the UI.

**On the device**
- Screenshots, screen recording and the Recents preview are blocked (`FLAG_SECURE`).
- Android backup and device-to-device transfer are turned off.
- Text fields ask the keyboard not to learn what you type, are excluded from autofill, and don't go
  to the system's text classifier.
- Copied messages are marked sensitive, so Android 13+ hides them in the clipboard preview.
- Out of sight, a foreground service (with a notification that stays off the lock screen and shows
  no chat content) runs only while a reply or an image is on its way or a lock is due, so it
  finishes and the lock comes on time. It has a *Lock now* button.
- Crashes end the app silently. No crash reports are made, and nothing goes to logcat, because stack
  traces can contain chat text.
- Memory that Rust frees is wiped first, and the database wipes its keys and cached pages.

**Debug log**
- Off by default, kept in memory only, size-limited, and wiped when it's turned off.

</details>

<details>
<summary><b>Networking</b>: only the API you choose, and only what it needs</summary>

- The only network traffic is to the API you connect to. There's no telemetry, no update check, and
  no content from third-party servers.
- Requests carry no User-Agent, Origin, Referer, cookies or client identifiers.
- Only the sampler values you've moved off their neutral defaults are sent.
- Each operation uses a fresh HTTP client, so connections and TLS sessions can't link one request to
  the next.
- TLS runs on rustls with glomar's constant-time pure-Rust crypto.
- **Streaming can be turned off** (AI Response Configuration → Response). Streamed replies leak
  through encryption: each piece's size and timing follow the tokens, which is enough to guess what
  a reply says or is about (token-length and "Whisper Leak" side channels). Off, the reply comes as
  one JSON response once it's complete, so an observer sees only its total size and how long it
  took. Nothing shows until it's done.
- **Plain `http` is refused** except to this device, the local network (`localhost`, private IPs,
  `.local`, `.lan`), or `.onion` / `.i2p` addresses.
- **Proxies:** HTTP or SOCKS5, picked by the address's prefix (`http://`, `socks5://`, `socks5h://`)
  or, without one, by the port (9050 and 9150: Tor, 4444: I2P). SOCKS5 always looks names up at the
  proxy (`socks5://` is used as `socks5h://`). Local servers can skip the proxy (off by default).
  `.onion` and `.i2p` addresses are only reachable through a proxy (Tor: `socks5://127.0.0.1:9050`,
  I2P: `http://127.0.0.1:4444`).
- Credentials in a URL are rejected. The API key goes in its own field.

</details>

<details>
<summary><b>APIs</b>: Chat Completion, OpenAI-compatible</summary>

- Supported: any server with OpenAI-style `GET /models` and `POST /chat/completions`, streamed
  or not. This covers OpenAI and most hosted and self-hosted backends (llama.cpp, KoboldCpp,
  vLLM, Ollama, LM Studio, etc.) in their OpenAI-compatible mode.
- Not supported: SillyTavern's Text Completion APIs and provider-specific modes. Text Completion
  presets and the samplers order list are left out, along with other settings that only apply there.
- **Connection profiles**: save each server as a connection (endpoint, model, extra parameters)
  with as many named keys as you like, and switch connections from *API Connections* or the chat's
  ☰ menu. Connections and AI Response Configuration presets are independent, so either can change
  without the other.
- Samplers beyond Temperature and Top P are under *API Connections → Additional Parameters*, per
  connection.
- **Image generation**: OpenAI-style `POST /images/generations` on any connection. See
  [Images](#images).

</details>

<details>
<summary><b>Images</b>: generated, browsed and kept inside the encrypted database</summary>

The top bar's panorama button (SillyTavern's Backgrounds) opens **Image Generation**:

- **Generate** with any connection profile and model: prompt, size, quality, 1 to 4 images, and
  extra request parameters. **From chat** has the chat's model write the prompt about the
  character, you, the last message or the whole scene (instructions editable), without touching
  the chat.
- **Gallery**: newest first, search by prompt, favorites, multi-select delete, and a full-screen
  viewer (pinch or double-tap to zoom, swipe for the next) to reuse or copy a prompt, set an image
  as an avatar, download or delete it.
- **Avatars** for characters and personas: upload one or take it from the gallery, then crop it in
  a 2:3 box to SillyTavern's 512×768.

How images are kept safe:

- **Only images in the reply.** Requests ask for `b64_json`. A server that answers with a link is
  refused, so no second host is ever contacted.
- **Never shown from the original file.** Every image from outside (a server's reply, an upload, a
  card's avatar) is decoded by memory-safe Rust decoders (`image`: `png`, `zune-jpeg`, `image-webp`)
  and re-encoded as a plain PNG holding only its pixels. That's all that's stored. The app is handed
  raw pixels, so Android's own image decoders, the usual target of image exploits, never read stored
  images. JPEG decoding uses SIMD code marked `unsafe` inside `zune-jpeg`. PNG and WebP decoding has
  none.
- **No metadata survives**: no EXIF or GPS, no text chunks (prompts, generation settings), no color
  profiles, no C2PA content credentials. A downloaded image is that same clean PNG. Watermarks hidden
  in the pixels themselves can't be removed this way, and wide-gamut images show as sRGB.
- **Limits** against hostile files: 16 MiB per image, 8192 pixels a side and 24 megapixels (checked
  from the header before decoding), a bounded decoder allocation, a 48 MiB reply, 1 to 4 images per
  request, a 5-minute timeout, and one generation at a time. Images over 4096 pixels are scaled down
  before they're stored.
- **Download** saves to *Pictures/LeanTavern* under a random name. Android notes when a file was
  added there. That's outside the app's control.
- Shown images are blanked in memory when the viewer closes and when the app locks.

</details>

<details>
<summary><b>Supported</b>: what works the way it does in SillyTavern</summary>

- **Chat**: send, stream, stop, regenerate, continue, swipes, edit in place, move and delete
  messages, rename, branches (and back to the parent chat), multiple chats per character, a
  recent-chats list with pinning. Replies stream (unless turned off), and are saved as they
  arrive, so a broken stream or a crash keeps what came. Reasoning shows under "Thinking..." while it streams, then
  how long it took
- **Characters**: create and edit V2 card fields, Advanced Definitions (prompt overrides, Character's
  Note at depth), tags, favorites, Tags as Folders, sorting and search, avatars (tap the avatar)
- **Personas**: multiple personas, description positions, connections (default, per character,
  per chat), locking a persona to a chat, avatars
- **World Info / Lorebooks**: keyword activation, recursion, the token budget, inclusion groups and
  scoring, timed effects (sticky, cooldown, delay), character and tag filters, generation-trigger
  filters, additional matching sources, all insertion positions, and entry editing like
  SillyTavern's
- **Prompt Manager**: Chat Completion prompts in your order, with chat history and at-depth
  insertions where SillyTavern puts them
- **Advanced Formatting**: system prompt, stop strings, reasoning formatting
- **User Settings**: theme options, chat and message handling, auto-swipe, auto-continue

</details>

<details>
<summary><b>Not yet available</b></summary>

These are planned. In the app they're either missing or say so when you try them.

- Importing character cards (PNG/JSON) and lorebooks
- Group chats
- Chat backgrounds (the chat uses the theme's color)
- Author's Note, CFG Scale, token probabilities and checkpoints
- Extensions' features (TTS, summarize, …), as built-in features

</details>

<details>
<summary><b>Won't be added</b></summary>

| Feature | Why |
|---|---|
| Message timestamps, Message Timer | See [Privacy: no message timestamps](#how-it-differs-from-sillytavern) |
| Third-party extensions and server plugins | Running other people's code inside the app breaks the privacy and security model. Useful extension features will come as built-in ones. |
| Accounts, admin panel, multi-user | It's a single-user app on your phone |
| Cloud sync and Android backup | Data stays on the device, encrypted |
| Plain `http` to the internet | API keys and chats would travel in clear text |

</details>

<details>
<summary><b>Removed or changed settings</b></summary>

Compared with SillyTavern's User Settings:

- **Removed:** *Chat Timestamps*, *Message Timer* (privacy), *Model Icons*, *Avatar Hover
  Magnification* (there's no hover on a touchscreen), and the *Account*, *Admin Panel* and
  *Logout* buttons
- **Added:** *Security*: require fingerprint, face or screen lock (or biometrics only) to open your
  data, and when to lock
- **Different defaults:** *No Blur Effect* and *No Text Shadows* are on, for readability and battery
  life on phones

</details>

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
