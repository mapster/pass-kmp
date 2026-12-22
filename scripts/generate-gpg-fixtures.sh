#!/usr/bin/env bash
#
# Generates the gpg compatibility fixtures in crypto/testResources/gpg/: two throwaway keys, and entry.txt encrypted
# by gpg with its default settings.
#
# Run this only when the fixtures must change. The output is committed, and every run creates new keys, so all
# generated files change together.
#
# Works in a temporary GNUPGHOME. It never uses ~/.gnupg.

set -euo pipefail

out="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)/crypto/testResources/gpg"

GNUPGHOME="$(mktemp -d)"
export GNUPGHOME

cleanup() {
    # Both act on the temporary GNUPGHOME only: its own agent, and the socket directory made for it.
    gpgconf --kill gpg-agent || true
    gpgconf --remove-socketdir || true
    rm -rf -- "$GNUPGHOME"
}
trap cleanup EXIT

generate_key() {
    local name="$1" email="$2"
    gpg --batch --generate-key <<PARAMETERS
%no-protection
Key-Type: RSA
Key-Length: 2048
Key-Usage: sign
Subkey-Type: RSA
Subkey-Length: 2048
Subkey-Usage: encrypt
Name-Real: $name
Name-Email: $email
Expire-Date: 0
%commit
PARAMETERS
}

generate_key 'pass-kmp test' 'test@example.invalid'
generate_key 'other' 'other@example.invalid'

mkdir -p "$out"
cd "$out"

printf 'pässwörd-123\nlogin: alice\nurl: https://example.com\notpauth://totp/Example:alice?secret=JBSWY3DPEHPK3PXP\n' \
    > entry.txt

encrypt() {
    local output="$1"
    shift
    gpg --batch --yes --output "$output" "$@" entry.txt
}

encrypt entry-binary.gpg --encrypt -r test
encrypt entry-armored.asc --armor --encrypt -r test
encrypt entry-hidden-recipient.gpg --throw-keyids --encrypt -r test
encrypt entry-two-recipients.gpg --encrypt -r other -r test

gpg --batch --yes --armor --output test-secret-key.asc --export-secret-keys test
gpg --batch --yes --armor --output test-public-key.asc --export test
gpg --batch --yes --armor --output other-public-key.asc --export other

for message in entry-*; do
    echo "== $message"
    gpg --batch --list-packets "$message" 2>/dev/null
done
