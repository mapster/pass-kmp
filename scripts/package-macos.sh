#!/usr/bin/env bash
#
# THIS HAS NEVER RUN. It was written on Linux, and nobody has tried it on a Mac. The package isn't signed.
# It needs a Mac, with the tools that come with macOS. The first time it needs the network, for what the build needs.
# scripts/java.py gets the JDK that packaging/java names, whatever JAVA_HOME is. It has one for Apple's own processors
# only, and so is the package.
#
# Builds a disk image (.dmg) with the desktop app for macOS.
#
# Usage: scripts/package-macos.sh <output directory>
#
# The directory gets passkmp-<version>-macos-arm64-preview.dmg, with the version in packaging/version. jpackage on macOS
# wants a version that starts with at least 1, so macOS is told 1.4.0 for 0.4.0. The app has the icon that jpackage gives it.
#
# The app has the licences of what it contains, in licences.json, which scripts/licences.py makes. packaging/copyright
# is only in the Debian package.
#
# As it isn't signed, macOS refuses to open the app from a download until its user allows it, in System Settings under
# Privacy & Security.

set -euo pipefail

fail() {
    echo "$1" >&2
    exit "${2:-1}"
}

[[ $# -eq 1 && -n "$1" && "$1" != -* ]] || fail "Usage: scripts/package-macos.sh <output directory>" 2
[[ "$(uname -s)" == Darwin ]] || fail "This is only for macOS"
output="$1"
[[ "$output" == /* ]] || output="$PWD/$output"
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
version="$(< "$root/packaging/version")"
[[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || fail "packaging/version isn't like 1.2.3: $version"
told="$version"
if [[ "$version" == 0.* ]]; then told="1.${version#0.}"; fi

work=
cleanup() {
    [[ -z "$work" ]] || rm -rf -- "$work"
}
trap cleanup EXIT
trap 'exit 129' HUP
trap 'exit 130' INT
trap 'exit 143' TERM

mkdir -p -- "$root/build" "$output"
work="$(mktemp -d "$root/build/package-macos.XXXXXXXXXX")"
JAVA_HOME="$("$root/scripts/java.py" home)"
export JAVA_HOME
"$root/scripts/build-image.sh" "$work/image" "$told"

mkdir -- "$work/dmg"
"$work/image/jdk/bin/jpackage" --type dmg --name passkmp --app-version "$told" \
    --app-image "$work/image/passkmp-app.app" --dest "$work/dmg" --temp "$work/temp"
made="$work/dmg/passkmp-$told.dmg"
[[ -f "$made" ]] || fail "jpackage didn't make passkmp-$told.dmg"
dmg="passkmp-$version-macos-arm64-preview.dmg"
mv -f -- "$made" "$output/$dmg"
echo "Made $output/$dmg"
