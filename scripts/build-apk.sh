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

sdk="${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}"
tools="$(find "$sdk/build-tools" -mindepth 1 -maxdepth 1 -type d 2> /dev/null | sort -V | tail -n 1)" || true
signer="$tools/lib/apksigner.jar"
[[ -f "$signer" && -x "$tools/aapt2" ]] || fail "The Android SDK in $sdk has no build-tools"
for command in java keytool python3; do
    command -v "$command" > /dev/null || fail "$command is missing"
done

normalized() { tr -d ':[:space:]' | tr '[:upper:]' '[:lower:]'; }
wanted=
if [[ "$sign" != none && -e "$root/packaging/android-certificate" ]]; then
    wanted="$(normalized < "$root/packaging/android-certificate")"
    [[ "$wanted" =~ ^[0-9a-f]{64}$ ]] || fail "packaging/android-certificate has no SHA-256"
fi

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

# Looks at what is plugged in, which sends no PIN. Fails unless it is one token with one certificate to sign with, which
# must be the wanted one. Sets `place` and `token`, and leaves all that has to stay the same in $work/token.
look_at_token() {
    python3 "$root/scripts/list-tokens.py" "$library" > "$work/tokens" ||
        fail "Can't look for the YubiKey with $library. Is pcscd running?"
    local found names certificates
    mapfile -t found < <(sed -n 's/^token\t//p' "$work/tokens")
    [[ ${#found[@]} -gt 0 ]] || fail "No YubiKey is plugged in, or another program is holding it. No PIN was sent."
    if [[ ${#found[@]} -gt 1 ]]; then
        printf '%s\n' "Several are plugged in:" "${found[@]#*$'\t'}" >&2
        fail "Leave only the one with the signing key, so that no other gets its PIN."
    fi
    place="${found[0]%%$'\t'*}"
    token="${found[0]#*$'\t'}"

    # Java only finds a key by its certificate, and calls it as that is called.
    mapfile -t names < <(sed -n 's/^certificate\t[^\t]*\t[^\t]*\t//p' "$work/tokens")
    if [[ -z "${PASSKMP_SIGN_ALIAS:-}" && ${#names[@]} -gt 1 ]]; then
        printf '%s\n' "There are several certificates on $token:" "${names[@]}" >&2
        fail "Name that of the key in PASSKMP_SIGN_ALIAS. No PIN was sent."
    fi
    mapfile -t certificates < <(NAME="${PASSKMP_SIGN_ALIAS:-${names[0]:-}}" \
        awk -F '\t' '$1 == "certificate" && $4 == ENVIRON["NAME"] { print $3 }' "$work/tokens")
    [[ ${#certificates[@]} -eq 1 ]] ||
        fail "$token has no certificate${PASSKMP_SIGN_ALIAS:+ called $PASSKMP_SIGN_ALIAS} to sign with, or several. No PIN was sent."
    [[ -z "$wanted" || "${certificates[0]}" == "$wanted" ]] || fail "The key on $token has the certificate
${certificates[0]}, and packaging/android-certificate has
$wanted. A phone with the app would refuse this one. No PIN was sent."
    printf '%s\n' "$token" "${certificates[0]}" > "$work/token"
}

java=(--enable-native-access=ALL-UNNAMED)
if [[ "$sign" == piv ]]; then
    library="${PASSKMP_PKCS11:-}"
    if [[ -z "$library" ]]; then
        # Debian has the name without a number only in some versions of the package.
        for file in "/usr/lib/$(uname -m)-linux-gnu"/libykcs11.so{,.2}; do
            if [[ -f "$file" ]]; then library="$file"; break; fi
        done
        [[ -n "$library" ]] || fail "libykcs11.so is missing. Install the package ykcs11, or name another library in PASSKMP_PKCS11"
    fi
    library="$(realpath -- "$library")"
    [[ -f "$library" ]] || fail "There is no library $library"

    look_at_token
    chosen="$(< "$work/token")"
    echo "The key is on: $token"

    # Whatever the Java here has, and then this.
    home="$(java -XshowSettings:properties -version 2>&1 | sed -n 's/^ *java\.home = //p')"
    last="$(sed -n 's/^security\.provider\.\([0-9]*\)=.*/\1/p' "$home/conf/security/java.security" | sort -n | tail -n 1)"
    [[ -n "$last" ]] || fail "Can't read which providers the Java in $home has"
    echo "security.provider.$((last + 1))=SunPKCS11 $work/pkcs11.cfg" > "$work/java.security"
    java+=("-Djava.security.properties=$work/java.security")
    store=(--ks NONE --ks-type PKCS11)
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
[[ "$sign" == none || -z "${PASSKMP_SIGN_ALIAS:-}" ]] || store+=(--ks-key-alias "$PASSKMP_SIGN_ALIAS")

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
    # Not `slot`: Java then never asks for the list of slots, and ykcs11 has none before that.
    printf 'name = passkmp\nlibrary = "%s"\nslotListIndex = %s\n' "$library" "$place" > "$work/pkcs11.cfg"
    echo "Leave the YubiKey in, and type the PIN of its PIV application, which isn't that of OpenPGP. It goes to:
  $token
Then touch the YubiKey each time it blinks, which should be three times."
else
    echo "Type the password of $sign."
fi
# Without version 4, which is another file, and one more touch.
if ! java "${java[@]}" -jar "$signer" sign "${store[@]}" --ks-pass stdin --v4-signing-enabled false \
    --out "$work/signed.apk" "$unsigned" 2> "$work/errors"; then
    if grep -q CKR_PIN_INCORRECT "$work/errors"; then
        fail "The PIN is wrong, which cost one attempt. 'ykman piv info' says how many are left. The app wasn't signed."
    elif grep -q CKR_PIN_LOCKED "$work/errors"; then
        fail "The PIN is blocked. The app wasn't signed. docs/android-signing-key.md says what to do."
    elif grep -q "password was incorrect" "$work/errors"; then
        fail "The password is wrong. The app wasn't signed."
    fi
    cat -- "$work/errors" >&2
    if grep -q "multiple key entries" "$work/errors"; then
        # Listing them again would cost another PIN, and the certificates were seen without one.
        [[ "$sign" != piv ]] || fail "Java finds several keys on $token. Name the right one in PASSKMP_SIGN_ALIAS, as
its certificate is called: $(sed -n 's/^certificate\t[^\t]*\t[^\t]*\t//p' "$work/tokens"). The app wasn't signed."
        echo "There are several keys. To list them, type it once more." >&2
        keytool -list -keystore "$file" >&2 || true
        fail "Name one of them in PASSKMP_SIGN_ALIAS: all that is before the first comma of its line."
    fi
    fail "The app wasn't signed."
fi
cat -- "$work/errors" >&2

# --- What it is signed with ---

java "${java[0]}" -jar "$signer" verify --print-certs "$work/signed.apk" > "$work/certificates"
mapfile -t found < <(sed -n 's/^.*certificate SHA-256 digest: //p' "$work/certificates" | sort -u)
[[ ${#found[@]} -eq 1 ]] || fail "It can't be told who signed the app: $(< "$work/certificates")"
echo "The SHA-256 of the certificate: ${found[0]}"
if [[ -n "$wanted" && "${found[0]}" != "$wanted" ]]; then
    fail "packaging/android-certificate has $wanted. That is another key, so a phone with the app would refuse this one.
Nothing was made."
fi
[[ -n "$wanted" ]] || echo "packaging/android-certificate isn't there, so this wasn't compared with anything."

put "$work/signed.apk" "passkmp_$version.apk"
