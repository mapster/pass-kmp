#!/usr/bin/env python3
"""Gets the Java that goes into the packages, which packaging/java names: its version, and the SHA-256 of each archive.

Usage: scripts/java.py home               prints where the JDK for this system is, and downloads it first if it must
       scripts/java.py source <directory>  puts the archive with the source of that Java there
       scripts/java.py newest              ends with 1 if there is a newer Java 25, and with 2 if it can't tell

Whoever passes on a package with Java in it must offer the source of exactly that Java, under the GPL. So all packages
have this one, and neither that of the computer nor that of the toolchain.

It is Eclipse Temurin, by Adoptium. The JDK stays in build/java. To take a newer one, change the version and all
checksums in packaging/java. Adoptium has them beside each archive, in a file whose name ends in .sha256.txt.

Needs Python 3.11.4 or later.
"""
import argparse
import hashlib
import json
import platform
import re
import shutil
import sys
import tarfile
import urllib.request
import zipfile
from http.client import HTTPException
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
DOWNLOADS = "https://github.com/adoptium/temurin25-binaries/releases/download"
NEWEST = "https://api.adoptium.net/v3/assets/latest/25/hotspot?image_type=jdk&os=linux&architecture=x64"
ARCHIVES = {
    "linux-x64": "jdk_x64_linux_hotspot_{}.tar.gz",
    "macos-arm64": "jdk_aarch64_mac_hotspot_{}.tar.gz",
    "windows-x64": "jdk_x64_windows_hotspot_{}.zip",
    "source": "jdk-sources_{}.tar.gz",
}
SYSTEMS = {("Linux", "x86_64"): "linux-x64", ("Darwin", "arm64"): "macos-arm64", ("Windows", "AMD64"): "windows-x64"}


def read(root):
    """The version, and the checksum of each archive, by what it is."""
    return dict(line.split() for line in (root / "packaging/java").read_text().splitlines())


def archive_name(version, kind):
    return "OpenJDK25U-" + ARCHIVES[kind].format(version.replace("+", "_"))


def source_name(version):
    return archive_name(version, "source")


def url(version, kind):
    return f"{DOWNLOADS}/jdk-{version.replace('+', '%2B')}/{archive_name(version, kind)}"


def fetch(address, sha256, target):
    """Downloads a file, which is only there when it is the right one."""
    part = target.with_name(target.name + ".part")
    try:
        with urllib.request.urlopen(address, timeout=60) as source, part.open("wb") as file:
            shutil.copyfileobj(source, file)
        with part.open("rb") as file:
            found = hashlib.file_digest(file, "sha256").hexdigest()
        if found != sha256:
            sys.exit(f"{address} has the checksum {found}, and packaging/java has {sha256}")
        part.replace(target)
    finally:
        part.unlink(missing_ok=True)


def home(root, cache, kind):
    """Where the JDK for a system is."""
    pinned = read(root)
    version = pinned["version"]
    directory = cache / f"{kind}-{version}"
    if not directory.is_dir():
        unpacked = directory.with_name(directory.name + ".part")
        shutil.rmtree(unpacked, ignore_errors=True)
        unpacked.mkdir(parents=True)
        archive = cache / archive_name(version, kind)
        fetch(url(version, kind), pinned[kind], archive)
        if archive.suffix == ".zip":
            with zipfile.ZipFile(archive) as content:
                content.extractall(unpacked)
        else:
            with tarfile.open(archive) as content:
                content.extractall(unpacked, filter="data")
        archive.unlink()
        # Only now, so that what was cut off is never taken for a whole one.
        unpacked.rename(directory)
    [only] = directory.iterdir()
    return only / "Contents/Home" if kind.startswith("macos") else only


def is_newer(found, pinned):
    def numbers(version):
        [name, build] = re.match(r"([\d.]+)\+(\d+)", version).groups()
        parts = [int(part) for part in name.split(".")]
        return parts + [0] * (5 - len(parts)) + [int(build)]
    return numbers(found) > numbers(pinned)


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("home", help="print where the JDK for this system is")
    commands.add_parser("source", help="get the source").add_argument("directory", type=Path)
    commands.add_parser("newest", help="whether there is no newer one")
    options = parser.parse_args()
    pinned = read(ROOT)
    version = pinned["version"]
    if options.command == "home":
        system = platform.system(), platform.machine()
        if system not in SYSTEMS:
            sys.exit(f"There is no package for {' on '.join(system)}, so packaging/java has no JDK for it")
        print(home(ROOT, ROOT / "build/java", SYSTEMS[system]))
    elif options.command == "source":
        options.directory.mkdir(parents=True, exist_ok=True)
        fetch(url(version, "source"), pinned["source"], options.directory / source_name(version))
    else:
        # Adoptium refuses a program that doesn't say what it is.
        request = urllib.request.Request(NEWEST, headers={"User-Agent": "java-version-check"})
        try:
            with urllib.request.urlopen(request, timeout=60) as answer:
                [newest] = json.load(answer)
            found = newest["version"]["openjdk_version"]
            is_newer(found, version)
        # Also an answer that is cut off, or that isn't what it was: it says nothing of a newer one.
        except (OSError, HTTPException, ValueError, LookupError, TypeError, AttributeError) as error:
            print(f"Can't ask Adoptium for the newest Java: {error}", file=sys.stderr)
            sys.exit(2)
        if is_newer(found, version):
            sys.exit(f"There is Java {found}, and packaging/java has {version}. The newer one may close security holes.")


if __name__ == "__main__":
    main()
