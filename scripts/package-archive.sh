#!/usr/bin/env bash
#
# Builds an archive of the desktop app for Linux on x64, which can be unpacked anywhere. It installs nothing.
#
# Usage: scripts/package-archive.sh <output directory>
#
# The directory gets passkmp-<version>-linux-x64.tar.gz, with the version in packaging/version. One that is there already
# is replaced. In it is one directory, passkmp-<version>, with bin, lib and share as they belong in ~/.local.
#
# The app works with the C library of the system that this runs on, and with later ones.
#
# scripts/licences.py must find nothing wrong with packaging/licences, which names what the archive contains.
#
# PASSKMP_IMAGE=<directory>   takes what scripts/build-image.sh has made there, in place of building it. It must be of
#                             this version, and with the Java of packaging/java.
#
# Needs GNU tar, and Python 3.11.4 or later. scripts/java.py gets the JDK that packaging/java names, whatever JAVA_HOME is.

set -euo pipefail

fail() {
    echo "$1" >&2
    exit "${2:-1}"
}

[[ $# -eq 1 && -n "$1" && "$1" != -* ]] || fail "Usage: scripts/package-archive.sh <output directory>" 2
output="$1"
[[ "$output" == /* ]] || output="$PWD/$output"
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
command -v python3 > /dev/null || fail "python3 is missing"
version="$(< "$root/packaging/version")"
[[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || fail "packaging/version isn't like 1.2.3: $version"
"$root/scripts/licences.py"

work=
cleanup() {
    [[ -z "$work" ]] || rm -rf -- "$work"
}
trap cleanup EXIT
trap 'exit 129' HUP
trap 'exit 130' INT
trap 'exit 143' TERM

mkdir -p -- "$root/build" "$output"
work="$(mktemp -d "$root/build/package-archive.XXXXXXXXXX")"
if [[ -n "${PASSKMP_IMAGE:-}" ]]; then
    cp -a -- "$PASSKMP_IMAGE" "$work/image"
else
    JAVA_HOME="$("$root/scripts/java.py" home)"
    export JAVA_HOME
    "$root/scripts/build-image.sh" "$work/image" "$version"
fi

name="passkmp-$version"
app="$work/$name"
mkdir -p -- "$app/lib"
mv -- "$work/image/passkmp-app" "$app/lib/passkmp"
# The command finds the app in ../lib/passkmp, seen from itself.
install -D -m 755 -- "$work/image/passkmp" "$app/bin/passkmp"
install -D -m 644 -t "$app/share/applications" -- "$root/packaging/passkmp.desktop"
install -D -m 644 -t "$app/share/icons/hicolor/scalable/apps" -- "$root/packaging/passkmp.svg"
install -D -m 644 -t "$app/share/doc/passkmp" -- "$root/packaging/copyright"
# Whatever the umask was here.
chmod -R u=rwX,go=rX -- "$app"

time="${SOURCE_DATE_EPOCH:-$(git -C "$root" log -1 --format=%ct)}"
archive="$name-linux-x64.tar.gz"
tar --create --directory "$work" --sort=name --mtime="@$time" --owner=0 --group=0 --numeric-owner "$name" |
    gzip --no-name > "$work/$archive"
mv -f -- "$work/$archive" "$output/$archive"
echo "Made $output/$archive"
