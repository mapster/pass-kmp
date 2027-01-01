#!/usr/bin/env python3
"""What a release is made of, for its workflow and for sign-release.sh.

Usage: scripts/release.py files [--signed]   the names of the files that GitHub builds, or of those once it is signed
       scripts/release.py notes              what docs/changes.md says of the version
       scripts/release.py sums <directory>   the SHA-256 of all files there, as `sha256sum --check` reads them

The version is the one in packaging/version.
"""
import argparse
import hashlib
import re
import sys
from pathlib import Path

import java

ROOT = Path(__file__).resolve().parent.parent
CHANGES = "docs/changes.md"


def files(root, signed):
    version = (root / "packaging/version").read_text().strip()
    names = [
        f"passkmp_{version}_amd64.deb",
        f"passkmp-{version}-linux-x64.tar.gz",
        f"passkmp-{version}-macos-arm64-preview.dmg",
        f"passkmp-{version}-windows-x64-preview.msi",
        java.source_name(java.read(root)["version"]),
    ]
    names += [f"passkmp_{version}.apk", "SHA256SUMS", "SHA256SUMS.sig"] if signed else [f"passkmp-{version}-unsigned.apk"]
    return sorted(names)


def notes(root):
    version = (root / "packaging/version").read_text().strip()
    [_, *sections] = re.split(r"^## +(\S+) *$", (root / CHANGES).read_text(), flags=re.MULTILINE)
    text = dict(zip(sections[::2], sections[1::2])).get(version, "").strip()
    if not text:
        sys.exit(f"{CHANGES} says nothing of {version}. Write it under a line with: ## {version}")
    return text


def sums(directory):
    lines = []
    for file in sorted(directory.iterdir()):
        with file.open("rb") as content:
            lines.append(f"{hashlib.file_digest(content, 'sha256').hexdigest()}  {file.name}")
    return "\n".join(lines)


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("files").add_argument("--signed", action="store_true")
    commands.add_parser("notes")
    commands.add_parser("sums").add_argument("directory", type=Path)
    options = parser.parse_args()
    if options.command == "files":
        print("\n".join(files(ROOT, options.signed)))
    elif options.command == "notes":
        print(notes(ROOT))
    else:
        print(sums(options.directory))


if __name__ == "__main__":
    main()
