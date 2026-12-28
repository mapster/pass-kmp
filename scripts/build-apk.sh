#!/usr/bin/env bash
#
# Builds the release of the Android app, and signs it with your key. It installs nothing, and never makes a key.
#
# Usage: PASSKMP_SIGN=<piv or a file> scripts/build-apk.sh <output directory>
#
# The directory gets passkmp_<version>.apk, with the version in packaging/version. One that is there already is replaced.
#
# PASSKMP_SIGN=piv            signs with a key on a YubiKey, in its PIV application. docs/android-signing-key.md says how
#                             it gets there. Only one YubiKey may be plugged in.
# PASSKMP_SIGN=<file>         signs with a key in a keystore, such as a PKCS#12 file. It must be outside the repository.
# PASSKMP_SIGN_ALIAS=<name>   which key it is, when there are several. Without it, the script then lists them and stops.
# PASSKMP_PKCS11=<library>    the PKCS#11 library for the YubiKey. By default, it is that of Debian's package ykcs11.
#
# The PIN, or the password of the file, is asked for by apksigner, which calls both a "keystore password". It is sent to
# the YubiKey once, so a wrong one costs one attempt.
#
# Android only takes an update that is signed with the same key. When packaging/android-certificate is there, it has the
# SHA-256 of the certificate, and an app that was signed with another one is thrown away.
#
# Needs ANDROID_SDK_ROOT, or ~/Android/Sdk, with build-tools, and a JDK on the PATH.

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
  PASSKMP_SIGN=<file>   a key in a keystore outside this repository
docs/android-signing-key.md says how to make one." 2
version="$(< "$root/packaging/version")"
[[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || fail "packaging/version isn't like 1.2.3: $version"

sdk="${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}"
tools="$(find "$sdk/build-tools" -mindepth 1 -maxdepth 1 -type d 2> /dev/null | sort -V | tail -n 1)" || true
signer="$tools/lib/apksigner.jar"
[[ -f "$signer" && -x "$tools/aapt2" ]] || fail "The Android SDK in $sdk has no build-tools"
for command in java keytool; do
    command -v "$command" > /dev/null || fail "$command is missing"
done

normalized() { tr -d ':[:space:]' | tr '[:upper:]' '[:lower:]'; }
wanted=
if [[ -e "$root/packaging/android-certificate" ]]; then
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

java=(--enable-native-access=ALL-UNNAMED)
listing=()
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

    # Java tells what is plugged in without a PIN.
    cat > "$work/Tokens.java" <<'JAVA'
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.ProviderException;
import java.security.Security;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Prints a line for each token that is set up: the number of its slot, and its name and serial number. */
class Tokens {
    static String described(String library, String slot) throws Exception {
        Path config = Files.createTempFile(Path.of(System.getProperty("work")), "slot", ".cfg");
        Files.writeString(config, "name = look" + (slot == null ? "0" : slot) + "\nlibrary = \"" + library + "\"\n"
            + (slot == null ? "" : "slot = " + slot + "\n") + "showInfo = true\n");
        PrintStream before = System.out;
        ByteArrayOutputStream text = new ByteArrayOutputStream();
        System.setOut(new PrintStream(text, true));
        try {
            Security.getProvider("SunPKCS11").configure(config.toString());
        } catch (ProviderException e) {
            // It is about one slot, such as an empty one, when the library has told what it has.
            if (!text.toString().contains("Slots with tokens: ")) throw e;
        } finally {
            System.setOut(before);
        }
        return text.toString();
    }

    static String find(String text, String regex) {
        Matcher matcher = Pattern.compile(regex, Pattern.MULTILINE).matcher(text);
        return matcher.find() ? matcher.group(1).strip() : "";
    }

    public static void main(String[] args) throws Exception {
        String all;
        try {
            all = described(args[0], null);
        } catch (ProviderException | UnsatisfiedLinkError e) {
            System.err.println(e.getCause() == null ? e : e.getCause());
            System.exit(1);
            return;
        }
        for (String slot : find(all, "^Slots with tokens: (.*)$").split(",")) {
            if (slot.isBlank()) continue;
            String text = described(args[0], slot.strip());
            if (!text.contains("Token info")) continue;
            String token = text.substring(text.indexOf("Token info"));
            if (!find(token, "^ *flags: *(.*)$").contains("CKF_TOKEN_INITIALIZED")) continue;
            System.out.println(slot.strip() + "\t" + find(token, "^ *label: *(.*)$") + ", serial number "
                + find(token, "^ *serialNumber: *(.*)$"));
        }
    }
}
JAVA
    java "-Dwork=$work" "$work/Tokens.java" "$library" > "$work/tokens" || fail "Can't look for the YubiKey with $library. Is pcscd running?"
    mapfile -t tokens < "$work/tokens"
    [[ ${#tokens[@]} -gt 0 ]] || fail "No YubiKey is plugged in, or another program is holding it"
    if [[ ${#tokens[@]} -gt 1 ]]; then
        printf '%s\n' "Several are plugged in:" "${tokens[@]#*$'\t'}" >&2
        fail "Leave only the one with the signing key, so that no other gets its PIN."
    fi

    # Whatever the Java here has, and then this.
    home="$(java -XshowSettings:properties -version 2>&1 | sed -n 's/^ *java\.home = //p')"
    last="$(sed -n 's/^security\.provider\.\([0-9]*\)=.*/\1/p' "$home/conf/security/java.security" | sort -n | tail -n 1)"
    [[ -n "$last" ]] || fail "Can't read which providers the Java in $home has"
    printf 'name = passkmp\nlibrary = "%s"\nslot = %s\n' "$library" "${tokens[0]%%$'\t'*}" > "$work/pkcs11.cfg"
    echo "security.provider.$((last + 1))=SunPKCS11 $work/pkcs11.cfg" > "$work/java.security"
    java+=("-Djava.security.properties=$work/java.security")
    store=(--ks NONE --ks-type PKCS11)
    listing=("-J${java[-1]}" -keystore NONE -storetype PKCS11)
    echo "The key is on: ${tokens[0]#*$'\t'}"
else
    [[ -f "$sign" ]] || fail "There is no file $sign. For a YubiKey, it is PASSKMP_SIGN=piv."
    file="$(realpath -- "$sign")"
    [[ "$file" != "$root"/* ]] || fail "$sign is inside the repository, where it could be committed. Move it away."
    store=(--ks "$file")
    listing=(-keystore "$file")
fi
[[ -z "${PASSKMP_SIGN_ALIAS:-}" ]] || store+=(--ks-key-alias "$PASSKMP_SIGN_ALIAS")

# --- The app ---

cd "$root"
scripts/check-manifests.py
./kotlin build -m androidApp -v release
unsigned="build/tasks/_androidApp_buildAndroidRelease/gradle-project-release-unsigned.apk"
[[ -f "$unsigned" ]] || fail "The toolchain made no $unsigned. Does something tell it to sign the app itself?"
scripts/check-manifests.py --apk "$unsigned" --aapt2 "$tools/aapt2"

if [[ "$sign" == piv ]]; then
    echo "Type the PIN of the PIV application, which isn't that of OpenPGP. Then touch the YubiKey each time it
blinks, which should be three times."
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
        echo "There are several keys. To list them, type it once more." >&2
        keytool -list "${listing[@]}" >&2 || true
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

mkdir -p -- "$output"
apk="passkmp_$version.apk"
cp -- "$work/signed.apk" "$output/$apk.part"
mv -f -- "$output/$apk.part" "$output/$apk"
echo "Made $output/$apk"
