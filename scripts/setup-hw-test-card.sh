#!/usr/bin/env bash
#
# Turns a spare YubiKey into the hardware-test card for PcscHardwareTest:
#   1. resets its OpenPGP application (this ERASES the OpenPGP keys on that YubiKey),
#   2. generates a throwaway RSA-4096 key "pass-kmp test <test@example.invalid>" with [S], [E] and [A] subkeys,
#   3. moves the three subkeys onto the card,
#   4. writes the public key and an env file for the test to OUT_DIR (default ~/pass-kmp-hw-test).
#
# Usage: scripts/setup-hw-test-card.sh [OUT_DIR]
#
# Plug in ONLY the test YubiKey. Works in a temporary GNUPGHOME; it never reads or changes ~/.gnupg.
# The private key exists only on the card afterwards (no backup), which is what a test key wants.

set -euo pipefail

out="${1:-$HOME/pass-kmp-hw-test}"
uid="pass-kmp test <test@example.invalid>"

GNUPGHOME="$(mktemp -d)"
export GNUPGHOME
chmod 700 "$GNUPGHOME"
# Reach the card through pcscd (as ykman and the app do), not scdaemon's own CCID driver, which can't open a
# YubiKey that pcscd already owns. Shared mode lets ykman and gpg take turns.
printf 'disable-ccid\npcsc-shared\n' > "$GNUPGHOME/scdaemon.conf"

cleanup() {
    # Both act on the temporary GNUPGHOME only: its own agent and scdaemon, and their socket directory.
    gpgconf --kill all || true
    gpgconf --remove-socketdir || true
    rm -rf -- "$GNUPGHOME"
}
trap cleanup EXIT

confirm() {
    local answer
    read -r -p "$1 [type yes] " answer
    [[ "$answer" == "yes" ]] || { echo "Stopped."; exit 1; }
}

echo "== YubiKeys connected:"
ykman list
if [[ "$(ykman list | grep -c .)" -ne 1 ]]; then
    echo "Connect exactly one YubiKey (the test one) and run again."
    exit 1
fi

echo
echo "== Card as gpg sees it (temporary GNUPGHOME):"
if ! gpg --card-status; then
    echo
    echo "gpg can't open the card. If your normal gpg-agent's scdaemon holds it, free it yourself"
    echo "(for example: gpgconf --kill scdaemon) and run again."
    exit 1
fi

echo
echo "The OpenPGP keys on THIS YubiKey will be erased. Your production YubiKey must not be connected."
confirm "Reset the OpenPGP application on the YubiKey listed above?"
# The temporary scdaemon must let go of the card before ykman resets it.
gpgconf --kill scdaemon || true
ykman openpgp reset --force
echo "PINs are now the defaults: user 123456, admin 12345678."

read -r -p "Optional: number of PIN retries to set (empty keeps 3): " retries
if [[ -n "$retries" ]]; then
    ykman openpgp access set-retries "$retries" "$retries" "$retries" --admin-pin 12345678 --force
fi

echo
echo "== Generating the throwaway test key (no passphrase; it only lives here until it is moved to the card)"
gpg --batch --pinentry-mode loopback --passphrase '' --quick-generate-key "$uid" rsa4096 cert 2y
fpr="$(gpg --with-colons --list-keys "$uid" | awk -F: '/^fpr:/ { print $10; exit }')"
gpg --batch --pinentry-mode loopback --passphrase '' --quick-add-key "$fpr" rsa4096 sign 2y
gpg --batch --pinentry-mode loopback --passphrase '' --quick-add-key "$fpr" rsa4096 encr 2y
gpg --batch --pinentry-mode loopback --passphrase '' --quick-add-key "$fpr" rsa4096 auth 2y
gpg --list-keys "$fpr"

mkdir -p -- "$out"
gpg --armor --export "$fpr" > "$out/test.asc"

echo
echo "== Moving the subkeys to the card. gpg asks for the ADMIN PIN (12345678), possibly more than once."
# Subkeys 1, 2 and 3 are [S], [E] and [A], in the order they were added. The card slots are 1, 2 and 3.
if ! printf 'key 1\nkeytocard\n1\nkey 1\nkey 2\nkeytocard\n2\nkey 2\nkey 3\nkeytocard\n3\nsave\n' \
        | gpg --command-fd 0 --edit-key "$fpr"; then
    echo
    echo "The scripted keytocard failed. Do it by hand in this shell's GNUPGHOME:"
    echo "  GNUPGHOME=$GNUPGHOME gpg --edit-key $fpr"
    echo "  key 1, keytocard, 1 (Signature); key 1; key 2, keytocard, 2 (Encryption); key 2;"
    echo "  key 3, keytocard, 3 (Authentication); save"
    read -r -p "Press ECardUnavailableReasonnter when done (the temporary GNUPGHOME is deleted afterwards). "
fi

echo
echo "== Card after the move:"
gpg --card-status
serial="$(gpg --card-status | awk -F': *' '/^Serial number/ { print $2; exit }')"

cat > "$out/hw-test.env" <<EOF
# Source this, then set PASSKMP_HW_PIN yourself (do not store the PIN here).
export PASSKMP_HW_TEST=1
export PASSKMP_HW_CARD_SERIAL=$serial
export PASSKMP_HW_PUBKEY=$out/test.asc
EOF

echo
echo "Done. Test key fingerprint: $fpr"
echo "Wrote $out/test.asc and $out/hw-test.env (card serial $serial)."
echo "Consider changing the PINs: ykman openpgp access change-pin / change-admin-pin"
