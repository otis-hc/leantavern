# Notices

LeanTavern's own code, the launcher icon and logo, and the furry head on the avatar and people icons are by Hacer;
see [LICENSE](LICENSE). Everything listed below is someone else's work, included under its own
license. The APK carries the font licenses next to the fonts (`app/assets/fonts/`).

## Fonts

| Work | Author | License | Source |
|---|---|---|---|
| **Noto Sans** 2.015 (Regular, Bold, Italic, Bold Italic; unhinted TTF) | Copyright 2022 The Noto Project Authors | [SIL OFL 1.1](app/assets/fonts/OFL-NotoSans.txt) | [notofonts/latin-greek-cyrillic, release NotoSans-v2.015](https://github.com/notofonts/latin-greek-cyrillic/releases/tag/NotoSans-v2.015) |
| **Font Awesome Free** 6.5.2, Solid (`fa-solid-900.ttf`), unmodified | Copyright (c) Font Awesome (Fonticons, Inc.) | Font: [SIL OFL 1.1](app/assets/fonts/LICENSE-FontAwesome.txt), Reserved Font Name "Font Awesome". Icon designs: [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/) | [FortAwesome/Font-Awesome, release 6.5.2](https://github.com/FortAwesome/Font-Awesome/releases/tag/6.5.2) |

The app's icons are glyphs of this Font Awesome font, except the people (below). The font files
carry their own copyright and license notices, as Font Awesome's attribution terms require.

## Images

| Work | Author | License |
|---|---|---|
| Furry people icons (`Furry.java`): user (the default avatar), user-gear, face-smile, address-card, user-plus, user-check, person-circle-question, address-book | Hacer, based on those Font Awesome Free 6.5.2 icons by Fonticons, Inc. | The icons: [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/). Changed: each round head replaced with an eared head, drawn as a path instead of the font's glyph; face-smile's mouth redrawn. |
| Launcher icon and logo (tavern mug) | Hacer | [LICENSE](LICENSE) |
| `tools/preview/assets/img/sample-avatar.png` (preview tool only, not in the APK) | Generated for this project | [LICENSE](LICENSE) |

## Native libraries compiled into the app

| Work | Author | License | Included through |
|---|---|---|---|
| **SQLCipher** | Copyright (c) 2008-2020 Zetetic LLC | BSD-3-Clause | `libsqlite3-sys`(bundled) |
| **SQLite** | D. Richard Hipp and contributors | Public domain | inside SQLCipher |
| **AWS-LC** | Amazon.com, Inc. or its affiliates; the BoringSSL and OpenSSL authors | ISC AND (Apache-2.0 OR ISC) | `aws-lc-rs` |

The app's License & Credits page (User Settings → About LeanTavern) carries this and every other
notice the licenses of the built-in code ask for; `scripts/credits.py` writes it from the lockfile
at build time, and stops the build on a license it has no rule for.
