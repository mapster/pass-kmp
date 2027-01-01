#!/usr/bin/env bash
#
# Builds the release of the Android app, and signs it with your key. It installs nothing, and never makes a key.
#
# Usage: PASSKMP_SIGN=<piv, a file or none> scripts/build-apk.sh <output directory>
#
# The directory gets passkmp_<version>.apk, with the version in packaging/version. One that is there already is replaced.
#
# PASSKMP_SIGN=piv            signs with a key on a YubiKey, in its PIV application. docs/android-signing-key.md says how
#                             it gets there. Only one YubiKey may be plugged in, and it must stay until the end.
# PASSKMP_SIGN=<file>         signs with a key in a keystore, such as a PKCS#12 file. It must be outside of any git
#                             repository.
# PASSKMP_SIGN=none           signs nothing, and makes passkmp-<version>-unsigned.apk, which no phone takes. That is for
#                             GitHub, which has no key.
# PASSKMP_SIGN_ALIAS=<name>   which key it is, when there are several. Without it, the script then lists them and stops.
# PASSKMP_PKCS11=<library>    the PKCS#11 library for the YubiKey. By default, it is that of Debian's package ykcs11.
#
# The PIN, or the password of the file, is asked for by apksigner, which calls both a "keystore password". It is sent to
# the YubiKey once, so a wrong one costs one attempt.
#
# Android only takes an update that is signed with the same key. When packaging/android-certificate is there, it has the
# SHA-256 of the certificate. Then the PIN is only asked for when the YubiKey has that one. For a file, this is only known
# after signing, and an app that was signed with another one is thrown away.
#
# scripts/licences.py must find nothing wrong with packaging/licences, which names what the app contains.
#
# Needs ANDROID_SDK_ROOT, or ~/Android/Sdk, with build-tools, and a JDK and Python 3.11 or later on the PATH.

set -euo pipefail

fail() {
    echo "$1" >&2
    exit "${2:-1}"
}

[[ $# -eq 1 && -n "$1" && "$1" != -* ]] || fail "Usage: scripts/build-apk.sh <output directory>" 2
output="$(realpath -m -- "$1")"
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)"
sign="${PASSKMP_SIGN:-}"
[[ -n "$sign" ]] || fail "PASSKMP_SIGN must say what to sign the app with:
  PASSKMP_SIGN=piv      a key on a YubiKey
  PASSKMP_SIGN=<file>   a key in a keystore outside of any git repository
  PASSKMP_SIGN=none     nothing, which makes an app that no phone takes
docs/android-signing-key.md says how to make one." 2
version="$(< "$root/packaging/version")"
[[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || fail "packaging/version isn't like 1.2.3: $version"

. "$root/scripts/signing.sh"
find_tools
for command in java keytool python3; do
    command -v "$command" > /dev/null || fail "$command is missing"
done

[[ "$sign" == none ]] || read_wanted

work=
cleanup() {
    [[ -z "$work" ]] || rm -rf -- "$work"
}
trap cleanup EXIT
trap 'exit 129' HUP
trap 'exit 130' INT
trap 'exit 143' TERM
work="$(mktemp -d "${TMPDIR:-/tmp}/passkmp-apk.XXXXXXXXXX")"

# --- The key ---

if [[ "$sign" == piv ]]; then
    find_library
    look_at_token
    chosen="$(< "$work/token")"
    echo "The key is on: $token"
elif [[ "$sign" != none ]]; then
    [[ -f "$sign" ]] || fail "There is no file $sign. For a YubiKey, it is PASSKMP_SIGN=piv."
    file="$(realpath -- "$sign")"
    directory="$file"
    while [[ "$directory" != / ]]; do
        directory="$(dirname -- "$directory")"
        [[ ! -e "$directory/.git" ]] ||
            fail "$sign is inside the git repository in $directory, where it could be committed. Move it away."
    done
    store=(--ks "$file")
fi

# --- The app ---

cd "$root"
scripts/check-manifests.py
scripts/licences.py
./kotlin build -m androidApp -v release
unsigned="build/tasks/_androidApp_buildAndroidRelease/gradle-project-release-unsigned.apk"
[[ -f "$unsigned" ]] || fail "The toolchain made no $unsigned. Does something tell it to sign the app itself?"
scripts/check-manifests.py --apk "$unsigned" --aapt2 "$tools/aapt2"

# Puts a file in the output directory, all of it or nothing.
put() {
    mkdir -p -- "$output"
    cp -- "$1" "$output/$2.part"
    mv -f -- "$output/$2.part" "$output/$2"
    echo "Made $output/$2"
}

if [[ "$sign" == none ]]; then
    put "$unsigned" "passkmp-$version-unsigned.apk"
    exit
fi

if [[ "$sign" == piv ]]; then
    # The build took minutes. Whatever is plugged in now gets the PIN, so it must still be the same.
    look_at_token
    [[ "$(< "$work/token")" == "$chosen" ]] || fail "Another YubiKey is plugged in than before the build. Now it is
$token. No PIN was sent. Start again with the right one."
    use_token
    echo "Leave the YubiKey in, and type the PIN of its PIV application, which isn't that of OpenPGP. It goes to:
  $token
Then touch the YubiKey each time it blinks, which should be three times."
else
    echo "Type the password of $sign."
fi
sign_apk "$unsigned" "$work/signed.apk"

# --- What it is signed with ---

found="$(certificate_of "$work/signed.apk")"
echo "The SHA-256 of the certificate: $found"
if [[ -n "$wanted" && "$found" != "$wanted" ]]; then
    fail "packaging/android-certificate has $wanted. That is another key, so a phone with the app would refuse this one.
Nothing was made."
fi
[[ -n "$wanted" ]] || echo "packaging/android-certificate isn't there, so this wasn't compared with anything."

put "$work/signed.apk" "passkmp_$version.apk"
