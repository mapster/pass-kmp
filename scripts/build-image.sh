#!/usr/bin/env bash
#
# Builds the desktop app as an image: a directory with the app and the part of Java that it needs. The scripts that
# install the app or package it start with this.
#
# Usage: scripts/build-image.sh <directory> [version]
#
# The directory must be empty or not there yet. It gets:
#   passkmp-app   the app. On macOS it is passkmp-app.app.
#   passkmp       the passkmp command, on Linux only
#   jdk           a link to the JDK that was used, for its other tools
# If this fails, the directory is as it was. The version is what the app is marked with, and may be left out.
#
# It leaves out Skiko's libraries for other systems, and refuses a jar that packaging/licences doesn't name.
#
# It uses the JDK 25 in JAVA_HOME, or else the one that the Kotlin Toolchain has downloaded for the build.
#
# The part for macOS has never been tried.

set -euo pipefail

fail() {
    echo "$1" >&2
    exit "${2:-1}"
}

[[ $# -ge 1 && $# -le 2 && -n "$1" && "$1" != -* && "${2-x}" != "" ]] ||
    fail "Usage: scripts/build-image.sh <directory> [version]" 2
target="$1"
[[ "$target" == /* ]] || target="$PWD/$target"
version="${2-}"
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

os="$(uname -s)"
case "$os" in
    Linux)
        [[ "$(uname -m)" == x86_64 ]] || fail "On Linux, the passkmp command is only built for x86_64"
        caches="${XDG_CACHE_HOME:-$HOME/.cache}"
        ;;
    Darwin) caches="$HOME/Library/Caches" ;;
    *) fail "This is only for Linux and macOS" ;;
esac

check_target() {
    if [[ -e "$target" || -L "$target" ]]; then
        [[ -d "$target" && -z "$(ls -A -- "$target")" ]] || fail "$target is there, and isn't an empty directory"
    fi
}
check_target

# --- Build ---

cache="$caches/JetBrains/Kotlin"
toolchain() {
    # With the cache given, it is certain where the JDK is.
    (cd "$root" && ./kotlin --shared-cache-dir="$cache" "$@")
}
toolchain package -m desktopApp -f executable-jar
jar="$root/build/tasks/_desktopApp_executableJarJvm/desktopApp-jvm-executable.jar"
[[ -f "$jar" ]] || fail "The build didn't make $jar"
if [[ "$os" == Linux ]]; then
    # Not `build`, which would link the tests too, and that takes longer than all the rest.
    toolchain task :quick:linkLinuxX64Release
    client="$root/build/tasks/_quick_linkLinuxX64Release/quick.kexe"
    [[ -f "$client" ]] || fail "The build didn't make $client"
fi

is_jdk_25() {
    [[ -x "$1/bin/jpackage" && -f "$1/release" ]] && grep -Eq '^JAVA_VERSION="25[".]' "$1/release"
}

find_jdk() {
    local home
    if [[ -n "${JAVA_HOME:-}" ]] && is_jdk_25 "$JAVA_HOME"; then
        echo "$JAVA_HOME"
        return
    fi
    # The build above has downloaded it, if it wasn't there. The newest one, with its version in front to sort by.
    home="$(
        for home in "$cache"/extract.cache/*/* "$cache"/extract.cache/*/*/Contents/Home; do
            # The one from JetBrains is for hot reload.
            if is_jdk_25 "$home" && ! grep -q '^IMPLEMENTOR="JetBrains' "$home/release"; then
                echo "$(sed -n 's/^JAVA_VERSION="\(.*\)"$/\1/p' "$home/release") $home"
            fi
        done | sort -V | tail -n 1
    )"
    [[ -n "$home" ]] || return 1
    echo "${home#* }"
}
jdk="$(find_jdk)" || fail "Found no JDK 25 with jpackage, neither in JAVA_HOME nor in $cache/extract.cache.
Set JAVA_HOME to one."

# --- Put it together ---

work=
cleanup() {
    [[ -z "$work" ]] || rm -rf -- "$work"
}
trap cleanup EXIT
trap 'exit 129' HUP
trap 'exit 130' INT
trap 'exit 143' TERM

work="$(mktemp -d "$root/build/image-work.XXXXXXXXXX")"
mkdir -- "$work/unpacked" "$work/image"
# The executable jar has the classes and resources of desktopApp twice: as they are, and in its own jar among the
# libraries. Logback complains about its configuration then. So this takes the libraries, which are all of the app.
(cd "$work/unpacked" && "$jdk/bin/jar" --extract --file "$jar" BOOT-INF/lib)
jars="$work/unpacked/BOOT-INF/lib"

# This runs on macOS too, whose bash is too old for mapfile.
named="$(sed -n 's|^.*usr/lib/passkmp/lib/app/\([^ ]*\).*$|\1|p' "$root/packaging/copyright")"
for file in "$jars"/*.jar; do
    found=
    while IFS= read -r pattern; do
        # Without quotes, as it is a pattern.
        if [[ -n "$pattern" && "${file##*/}" == $pattern ]]; then found=yes; fi
    done <<< "$named"
    [[ -n "$found" ]] || fail "Nothing in packaging/licences/components.toml names ${file##*/}. Add it there, with its
licence, and run scripts/licences.py --write."
done

case "$os $(uname -m)" in
    Linux*) system=linux-x64 ;;
    "Darwin arm64") system=macos-arm64 ;;
    *) system=macos-x64 ;;
esac
"$root/scripts/only-own-skiko.py" "$jars" "$system"

# What jdeps finds for the app and its libraries, and what they only look up by name. Without java.rmi, there is no SSH.
modules=java.base,java.desktop,java.smartcardio,java.naming,java.logging,java.management,java.xml,java.rmi
modules+=,jdk.unsupported,jdk.crypto.ec,jdk.security.auth
# package-windows.ps1 has the same modules and options: change them together.
"$jdk/bin/jpackage" --type app-image --name passkmp-app ${version:+--app-version "$version"} \
    --input "$jars" --main-jar desktopApp-jvm.jar --main-class no.rosbach.pass.MainKt \
    --dest "$work/image" --temp "$work/temp" \
    --add-modules "$modules" --java-options --enable-native-access=ALL-UNNAMED

if [[ "$os" == Linux ]]; then
    cp -- "$client" "$work/image/passkmp"
    chmod 755 "$work/image/passkmp"
fi
ln -s -- "$jdk" "$work/image/jdk"

# Again, as the build took a while.
check_target
mkdir -p -- "$target"
mv -- "$work/image"/* "$target/"
