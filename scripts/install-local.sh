#!/usr/bin/env bash
#
# Builds the desktop app and installs it for the user who runs this. It needs no other Java to run.
#
# Usage: scripts/install-local.sh [prefix]
#
# The app goes to <prefix>/lib/passkmp, and the passkmp command to <prefix>/bin/passkmp. The prefix is ~/.local if none
# is given. An installation that this script made is replaced, once the new one is complete. If anything else is there,
# nothing is changed.
#
# It uses the JDK 25 in JAVA_HOME, or else the one that the Kotlin Toolchain has downloaded for the build.
#
# On macOS it installs the app without the command, which is for Linux only. That part has never been tried.

set -euo pipefail

fail() {
    echo "$1" >&2
    exit "${2:-1}"
}

[[ $# -le 1 && "${1-x}" != "" && "${1-}" != -* ]] || fail "Usage: scripts/install-local.sh [prefix]" 2
prefix="${1-${HOME:?}/.local}"
[[ "$prefix" == /* ]] || prefix="$PWD/$prefix"
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
lib="$prefix/lib/passkmp"
bin="$prefix/bin/passkmp"

os="$(uname -s)"
case "$os" in
    Linux)
        [[ "$(uname -m)" == x86_64 ]] || fail "On Linux, the passkmp command is only built for x86_64"
        caches="${XDG_CACHE_HOME:-$HOME/.cache}"
        launcher="$lib/bin/passkmp-app"
        ;;
    Darwin)
        caches="$HOME/Library/Caches"
        launcher="$lib/passkmp-app.app/Contents/MacOS/passkmp-app"
        ;;
    *) fail "This is only for Linux and macOS" ;;
esac

# --- What is there already ---

# In the directory of an installation. It has the checksums of the commands that belong to it: the one that came with
# it, and the one before, which is still there if the installation was cut off just before the end.
marker=.made-by-install-local

checksum() {
    cksum < "$1"
}

is_there() {
    [[ -e "$1" || -L "$1" ]]
}

check_target() {
    local cut_off
    if ! is_there "$lib"; then
        for cut_off in "$prefix"/lib/.passkmp.*/old; do
            [[ ! -f "$cut_off/$marker" ]] ||
                fail "An update was cut off, or is still going on. Nothing was changed.
If none is going on, run this first:
mv '$cut_off' '$lib'"
        done
    fi
    if is_there "$lib" && [[ -L "$lib" || ! -f "$lib/$marker" ]]; then
        fail "$lib is there, and this script didn't make it. Nothing was changed."
    fi
    if [[ "$os" == Linux ]] && is_there "$bin"; then
        if [[ -L "$bin" || ! -f "$bin" || ! -f "$lib/$marker" ]] ||
            ! grep -qxF -- "$(checksum "$bin")" "$lib/$marker"; then
            fail "$bin is there, and this script didn't make it. Nothing was changed."
        fi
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

staging=
new_bin=
cleanup() {
    [[ -z "$new_bin" ]] || rm -f -- "$new_bin"
    [[ -z "$staging" ]] || rm -rf -- "$staging"
}
trap cleanup EXIT
trap 'exit 129' HUP
trap 'exit 130' INT
trap 'exit 143' TERM

mkdir -p -- "$prefix/lib" "$prefix/bin"
# Next to where it goes, so that moving it there only changes its name.
staging="$(mktemp -d "$prefix/lib/.passkmp.XXXXXXXXXX")"
mkdir -- "$staging/unpacked" "$staging/image"
# The executable jar has the classes and resources of desktopApp twice: as they are, and in its own jar among the
# libraries. Logback complains about its configuration then. So this takes the libraries, which are all of the app.
(cd "$staging/unpacked" && "$jdk/bin/jar" --extract --file "$jar" BOOT-INF/lib)

# What jdeps finds for the app and its libraries, and what they only look up by name. Without java.rmi, there is no SSH.
modules=java.base,java.desktop,java.smartcardio,java.naming,java.logging,java.management,java.xml,java.rmi
modules+=,jdk.unsupported,jdk.crypto.ec,jdk.security.auth
"$jdk/bin/jpackage" --type app-image --name passkmp-app \
    --input "$staging/unpacked/BOOT-INF/lib" --main-jar desktopApp-jvm.jar --main-class no.rosbach.pass.MainKt \
    --dest "$staging/image" --temp "$staging/temp" \
    --add-modules "$modules" --java-options --enable-native-access=ALL-UNNAMED

if [[ "$os" == Linux ]]; then
    new="$staging/image/passkmp-app"
    new_bin="$(mktemp "$prefix/bin/.passkmp.XXXXXXXXXX")"
    cp -- "$client" "$new_bin"
    chmod 755 "$new_bin"
    checksum "$new_bin" > "$new/$marker"
    if is_there "$bin"; then checksum "$bin" >> "$new/$marker"; fi
else
    new="$staging/image"
    : > "$new/$marker"
fi

# --- Replace what is there ---

# Again, as the build took a while.
check_target

# Also from an installation that was replaced before, whose files have been moved and are gone.
is_running() {
    local process program libs
    libs="$(cd -P "$prefix/lib" && pwd)"
    for process in /proc/[0-9]*/exe; do
        program="$(readlink -- "$process" 2> /dev/null)" || continue
        program="${program% (deleted)}"
        [[ "$program" != "$libs"/passkmp/bin/passkmp-app && "$program" != "$libs"/.passkmp.*/old/bin/passkmp-app ]] ||
            return 0
    done
    return 1
}
restart=
if [[ "$os" == Linux ]] && is_running; then restart=yes; fi

undo() {
    # Only here if something below failed. The command is moved last, so it is still the old one.
    rm -rf -- "$lib"
    if ! is_there "$staging/old"; then
        fail "It could not be installed"
    elif mv -- "$staging/old" "$lib"; then
        fail "It could not be installed. The old installation is back in place."
    fi
    local kept="$staging/old"
    staging=
    fail "It could not be installed. The old installation is in $kept, and belongs in $lib."
}

# It takes a moment, and must not end halfway.
trap '' HUP INT TERM
if is_there "$lib"; then mv -- "$lib" "$staging/old"; fi
mv -- "$new" "$lib" || undo
if [[ "$os" == Linux ]]; then mv -f -- "$new_bin" "$bin" || undo; fi

# --- What to do now ---

if [[ "$os" == Linux ]]; then
    cat <<EOF

Installed $bin

To open the search popup with a key in Sway, put this in its config:
    bindsym \$mod+p exec passkmp --quick
and this to have the app ready from the start:
    exec passkmp --background
EOF
    if [[ "$(command -v passkmp || true)" != "$bin" ]]; then
        echo "If Sway doesn't find passkmp, write $bin instead."
    fi
    if [[ -n "$restart" ]]; then
        echo
        echo "The app is still running from an old installation. Quit it with Ctrl+Q, and start it again."
    fi
else
    echo
    echo "Installed the app: $launcher"
    echo "There is no passkmp command for macOS yet. The app takes the same arguments."
fi
