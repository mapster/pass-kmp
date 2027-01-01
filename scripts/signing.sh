# What build-apk.sh and sign-release.sh have in common: the key on the YubiKey, and signing the Android app with it.
# It is only sourced, by a script that has `fail`, and the root of the project in `root`. All but find_tools and
# read_wanted need a temporary directory in `work`, and read the PIN or password from their input.

# Java needs the first one. use_token adds to them.
java=(--enable-native-access=ALL-UNNAMED)
wanted=
# Which key signs, when the store has several.
sign_alias="${PASSKMP_SIGN_ALIAS:-}"
# What look_at_token says at the end, when it fails. It is another thing once the PIN was sent.
unsent="No PIN was sent."

# Sets `tools` and `signer`, which are of the newest build-tools.
find_tools() {
    local sdk="${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}"
    tools="$(find "$sdk/build-tools" -mindepth 1 -maxdepth 1 -type d 2> /dev/null | sort -V | tail -n 1)" || true
    signer="$tools/lib/apksigner.jar"
    [[ -f "$signer" && -x "$tools/aapt2" ]] || fail "The Android SDK in $sdk has no build-tools"
}

# Sets `wanted` to the SHA-256 of the certificate that must sign, which a fork of the project may not have.
read_wanted() {
    [[ -e "$root/packaging/android-certificate" ]] || return 0
    wanted="$(tr -d ':[:space:]' < "$root/packaging/android-certificate" | tr '[:upper:]' '[:lower:]')"
    [[ "$wanted" =~ ^[0-9a-f]{64}$ ]] || fail "packaging/android-certificate has no SHA-256"
}

# Sets `library` to the PKCS#11 library for the YubiKey.
find_library() {
    local file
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
}

# Looks at what is plugged in, which sends no PIN. Fails unless it is one token with one certificate to sign with, which
# must be the wanted one, if there is one. Sets `place` and `token`, and leaves all that has to stay the same in $work/token.
look_at_token() {
    python3 "$root/scripts/list-tokens.py" "$library" > "$work/tokens" ||
        fail "Can't look for the YubiKey with $library. Is pcscd running?"
    local found names certificates
    mapfile -t found < <(sed -n 's/^token\t//p' "$work/tokens")
    [[ ${#found[@]} -gt 0 ]] || fail "No YubiKey is plugged in, or another program is holding it. $unsent"
    if [[ ${#found[@]} -gt 1 ]]; then
        printf '%s\n' "Several are plugged in:" "${found[@]#*$'\t'}" >&2
        fail "Leave only the one with the signing key, so that no other gets its PIN."
    fi
    place="${found[0]%%$'\t'*}"
    token="${found[0]#*$'\t'}"

    # Java only finds a key by its certificate, and calls it as that is called. A YubiKey may show others than that of the
    # key, such as the one for attestation.
    sign_alias="${PASSKMP_SIGN_ALIAS:-}"
    mapfile -t names < <(sed -n 's/^certificate\t[^\t]*\t[^\t]*\t//p' "$work/tokens")
    if [[ -z "$sign_alias" && ${#names[@]} -gt 1 ]]; then
        [[ -z "$wanted" ]] || sign_alias="$(WANTED="$wanted" \
            awk -F '\t' '$1 == "certificate" && $3 == ENVIRON["WANTED"] { print $4; exit }' "$work/tokens")"
        if [[ -z "$sign_alias" ]]; then
            printf '%s\n' "There are several certificates on $token:" "${names[@]}" >&2
            [[ -z "$wanted" ]] || fail "None of them is the one in packaging/android-certificate. $unsent"
            fail "Name that of the key in PASSKMP_SIGN_ALIAS. $unsent"
        fi
    fi
    mapfile -t certificates < <(NAME="${sign_alias:-${names[0]:-}}" \
        awk -F '\t' '$1 == "certificate" && $4 == ENVIRON["NAME"] { print $3 }' "$work/tokens")
    [[ ${#certificates[@]} -eq 1 ]] ||
        fail "$token has no certificate${sign_alias:+ called $sign_alias} to sign with, or several. $unsent"
    [[ -z "$wanted" || "${certificates[0]}" == "$wanted" ]] || fail "The key on $token has the certificate
${certificates[0]}, and packaging/android-certificate has
$wanted. A phone with the app would refuse this one. $unsent"
    printf '%s\n' "$token" "${certificates[0]}" > "$work/token"
}

# Makes sign_apk use the key on the token that look_at_token has found.
use_token() {
    # Whatever the Java here has, and then this.
    local home last
    home="$(java -XshowSettings:properties -version 2>&1 | sed -n 's/^ *java\.home = //p')" ||
        fail "The Java on the PATH doesn't run"
    last="$(sed -n 's/^security\.provider\.\([0-9]*\)=.*/\1/p' "$home/conf/security/java.security" | sort -n | tail -n 1)"
    [[ -n "$last" ]] || fail "Can't read which providers the Java in $home has"
    echo "security.provider.$((last + 1))=SunPKCS11 $work/pkcs11.cfg" > "$work/java.security"
    java=("${java[0]}" "-Djava.security.properties=$work/java.security")
    store=(--ks NONE --ks-type PKCS11)
    # Not `slot`: Java then never asks for the list of slots, and ykcs11 has none before that.
    printf 'name = passkmp\nlibrary = "%s"\nslotListIndex = %s\n' "$library" "$place" > "$work/pkcs11.cfg"
}

# Signs an Android app: sign_apk <unsigned> <signed>. `store` has the options that say with what, and `sign` is piv, or
# else `file` is a keystore. Without version 4, which is another file, and one more touch.
sign_apk() {
    [[ -z "$sign_alias" ]] || store+=(--ks-key-alias "$sign_alias")
    if ! java "${java[@]}" -jar "$signer" sign "${store[@]}" --ks-pass stdin --v4-signing-enabled false \
        --out "$2" "$1" 2> "$work/errors"; then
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
}

# Prints the SHA-256 of the one certificate that an Android app is signed with.
certificate_of() {
    local found
    java "${java[0]}" -jar "$signer" verify --print-certs "$1" > "$work/certificates" ||
        fail "The signature of the app is wrong"
    mapfile -t found < <(sed -n 's/^.*certificate SHA-256 digest: //p' "$work/certificates" | sort -u)
    [[ ${#found[@]} -eq 1 ]] || fail "It can't be told who signed the app: $(< "$work/certificates")"
    echo "${found[0]}"
}
