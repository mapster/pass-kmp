#!/usr/bin/env python3
"""Takes the native libraries for other systems out of Skiko's jar, for build-image.sh and package-windows.ps1.

Usage: scripts/only-own-skiko.py <directory with the jars of the app> <system>

The system is one of linux-x64, macos-arm64, macos-x64 and windows-x64. The jar that the app gets has the libraries for
all of them, each of which has over 10 MB. If the jar isn't as expected, nothing is changed.
"""
import re
import sys
import zipfile
from pathlib import Path

# The libraries, each with its checksum beside it.
LIBRARY = re.compile(r"(?:lib)?skiko-((?:linux|macos|windows)-(?:x64|arm64))\.(?:so|dylib|dll)(?:\.sha256)?")
# What all systems need.
SHARED = re.compile(r"META-INF/.*|icudtl\.dat")


def main():
    if len(sys.argv) != 3:
        sys.exit("Usage: scripts/only-own-skiko.py <directory with the jars of the app> <system>")
    [directory, system] = sys.argv[1:]
    jars = list(Path(directory).glob("skiko-awt-runtime-*.jar"))
    if len(jars) != 1:
        sys.exit(f"Skiko's libraries must be in one jar, and there are {len(jars)} in {directory}")
    [jar] = jars
    smaller = jar.with_name(jar.name + ".part")
    with zipfile.ZipFile(jar) as source:
        kept, systems = [], set()
        for entry in source.infolist():
            library = LIBRARY.fullmatch(entry.filename)
            if library:
                systems.add(library[1])
            elif not SHARED.fullmatch(entry.filename):
                sys.exit(f"{jar.name} has {entry.filename}, which this script doesn't know")
            if not library or library[1] == system:
                kept.append(entry)
        if system not in systems:
            sys.exit(f"{jar.name} has no library for {system}, only for {', '.join(sorted(systems)) or 'none'}")
        with zipfile.ZipFile(smaller, "w") as target:
            for entry in kept:
                target.writestr(entry, source.read(entry))
    smaller.replace(jar)


if __name__ == "__main__":
    main()
