#!/usr/bin/env python3
"""Writes the APK's License & Credits text: every crate linked into the bridge for Android, with
the notice its license asks a binary copy to carry, then the fonts and icons. A crate that may also
be taken under a license that asks for none in a binary (0BSD, Unlicense, Zlib, CC0) is only named.
A license with no rule below stops the build, so nothing new ships uncredited.

Usage: credits.py OUT_FILE   (run from the repository root)
"""

import json
import os
import re
import subprocess
import sys

TARGET = "aarch64-linux-android"
NO_NOTICE = ("0BSD", "Unlicense", "Zlib", "CC0-1.0")
# Ship their license text as is (grouped when crates share one).
FULL_TEXT = ("ISC", "BSD-3-Clause", "Apache-2.0", "Unicode-3.0", "CDLA-Permissive-2.0")
OWN = {"bridge", "engine", "sqlcipher-fips"}

RULE = "\n" + "─" * 40 + "\n"


def shipped():
    """Packages linked into the bridge: cargo tree resolves features as the build does."""
    tree = subprocess.check_output(
        ["cargo", "tree", "--locked", "-p", "bridge", "--target", TARGET,
         "-e", "normal,no-proc-macro", "--prefix", "none", "--format", "{p}"], text=True)
    wanted = {tuple(line.split()[:2]) for line in tree.splitlines() if line.strip()}
    meta = json.loads(subprocess.check_output(
        ["cargo", "metadata", "--locked", "--format-version", "1"]))
    found = [p for p in meta["packages"] if (p["name"], "v" + p["version"]) in wanted]
    if len(found) != len(wanted):
        sys.exit("credits.py: cargo tree and cargo metadata disagree")
    return sorted(found, key=lambda p: (p["name"], p["version"]))


def read(path):
    with open(path, encoding="utf-8", errors="replace") as f:
        return f.read().strip()


def license_file(pkg, *names):
    root = os.path.dirname(pkg["manifest_path"])
    for name in names:
        path = os.path.join(root, name)
        if os.path.isfile(path):
            return path
    return None


def copyrights(pkg, path):
    lines = [l.strip() for l in read(path).splitlines()] if path else []
    found = [l for l in lines if re.match(r"(?i)^(copyright|\(c\)|©)", l)]
    if found:
        return found
    authors = ", ".join(re.sub(r"\s*<[^>]*>", "", a) for a in pkg.get("authors") or [])
    return [f"Copyright (c) {authors or 'the ' + pkg['name'] + ' authors'}"]


def main(out):
    mit, named = [], []
    # License text -> what it covers, so a text shared by many crates is printed once.
    texts = {}

    def notice(text, title):
        texts.setdefault(text, []).append(title)

    for pkg in shipped():
        if pkg["name"] in OWN:
            continue
        name, lic = f"{pkg['name']} {pkg['version']}", (pkg["license"] or "").replace("/", " OR ")
        options = re.findall(r"[A-Za-z0-9.\-]+", lic)
        if pkg["name"].startswith("aws-lc"):
            notice(read(license_file(pkg, "LICENSE")), f"AWS-LC, through {name}")
        elif "AND" not in lic and any(o in NO_NOTICE for o in options):
            named.append(name)
        elif "MIT" in options:
            path = license_file(pkg, "LICENSE-MIT", "LICENSE-MIT.md", "LICENSE.txt", "LICENSE.md", "LICENSE")
            mit.append((name, copyrights(pkg, path)))
        elif rule := next((o for o in options if o in FULL_TEXT), None):
            path = license_file(pkg, "LICENSE.md", "LICENSE.txt", "LICENSE")
            if not path:
                sys.exit(f"credits.py: {name} ships no {rule} license text")
            notice(read(path), name)
        else:
            sys.exit(f"credits.py: no rule for {name} ({lic})")
        if third_party := license_file(pkg, "LICENSE-THIRD-PARTY"):
            notice(read(third_party), f"Third-party code in {name}")
        if pkg["name"] == "libsqlite3-sys":
            sqlcipher = read(license_file(pkg, "sqlcipher/LICENSE"))

    rustc = subprocess.check_output(["rustc", "-V"], text=True).split()[1]
    mit.append((f"Rust standard library {rustc} (std, core, alloc)", ["Copyright (c) The Rust Project Contributors"]))
    mit.append(("OpenAI's tiktoken encodings, built in through tiktoken-rs", ["Copyright (c) 2022 OpenAI, Shantanu Jain"]))
    mit.sort(key=lambda m: m[0].lower())

    parts = ["LeanTavern is free software under the 0BSD license, below. It is built on the work that "
             "follows; each part is used under its own license, and the notices those licenses ask for "
             "are included.\n\n" + read("LICENSE")]
    parts.append("SQLCipher, built into the app through libsqlite3-sys\n\n" + sqlcipher)
    parts.append("SQLite, inside SQLCipher, is in the public domain. https://sqlite.org")
    for text, titles in texts.items():
        parts.append(", ".join(titles) + "\n\n" + text)

    listing = "\n\n".join(name + "\n" + "\n".join(lines) for name, lines in mit)
    parts.append("Under the MIT license:\n\n" + listing + "\n\n"
                 + read(os.path.join(os.path.dirname(__file__), "MIT.txt")))

    fonts = "app/assets/fonts/"
    parts.append("Noto Sans 2.015 (Regular, Bold, Italic, Bold Italic), © 2022 The Noto Project Authors. "
                 "SIL OFL 1.1.\n\n" + read(fonts + "OFL-NotoSans.txt"))
    parts.append("Font Awesome Free 6.5.2 (fa-solid-900.ttf), © Fonticons, Inc. https://fontawesome.com\n"
                 "Icons: CC BY 4.0 (https://creativecommons.org/licenses/by/4.0/). Font: SIL OFL 1.1.\n\n"
                 "The people icons (user, user-gear, face-smile, address-card, user-plus, user-check, "
                 "person-circle-question, address-book) are Font Awesome icons changed by Hacer: each round "
                 "head is replaced with an eared head, and face-smile's mouth is redrawn.\n\n"
                 + read(fonts + "LICENSE-FontAwesome.txt"))
    if named:
        parts.append("Also built in, under licenses that ask for no notice here: " + ", ".join(named) + ".")

    with open(out, "w", encoding="utf-8") as f:
        f.write(RULE.join(parts) + "\n")


if __name__ == "__main__":
    main(sys.argv[1])
