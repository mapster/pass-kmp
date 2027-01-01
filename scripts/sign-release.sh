#!/usr/bin/env bash
#
# Checks the draft of a release on GitHub, and signs it with the key that signs the Android app. It never publishes: you
# do that on GitHub, when you have looked at it.
#
# Usage: scripts/sign-release.sh               signs the draft of the version in packaging/version
#        scripts/sign-release.sh --write-key   writes packaging/release-certificate.pem and packaging/release-key.pem,
#                                              with the certificate on the YubiKey and its public key. It needs no PIN.
#
# The draft must be built by release.yml, on GitHub, from main, and from the very commit that is checked out here. What
# proves that are GitHub's attestations. So look at that commit first: this can't tell whether its code is good.
#
# The YubiKey signs the Android app, and the list of the SHA-256 of all files, SHA256SUMS. Both are checked, and then
# uploaded. When it is cut off before the end, run it again, and it begins anew.
#
# PASSKMP_SIGN_ALIAS=<name> and PASSKMP_PKCS11=<library> are as for build-apk.sh. Only one YubiKey may be plugged in. Its
# PIN is asked for once, and sent to it twice, for the app and for the list. A wrong one costs one attempt.
#
# Needs gh, which must be logged in with an account that may write to the repository, openssl, git, Python 3.11 or later, a
# JDK, and ANDROID_SDK_ROOT, or ~/Android/Sdk, with build-tools.

set -euo pipefail

repository=mapster/pass-kmp

fail() {
    echo "$1" >&2
    exit "${2:-1}"
}

[[ $# -eq 0 || ( $# -eq 1 && "$1" == --write-key ) ]] || fail "Usage: scripts/sign-release.sh [--write-key]" 2
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)"
cd "$root"
. scripts/signing.sh
for command in java python3 openssl git gh; do
    command -v "$command" > /dev/null || fail "$command is missing"
done

work=
cleanup() {
    [[ -z "$work" ]] || rm -rf -- "$work"
}
trap cleanup EXIT
trap 'exit 129' HUP
trap 'exit 130' INT
trap 'exit 143' TERM
work="$(mktemp -d "${TMPDIR:-/tmp}/passkmp-release.XXXXXXXXXX")"

read_wanted
[[ -n "$wanted" ]] || fail "packaging/android-certificate isn't there, which says what key must sign"
sign=piv
find_library

if [[ "${1:-}" == --write-key ]]; then
    look_at_token
    scripts/list-tokens.py --certificate "$wanted" "$library" > "$work/certificate.pem"
    openssl x509 -in "$work/certificate.pem" -pubkey -noout > "$work/key.pem"
    cp -- "$work/certificate.pem" packaging/release-certificate.pem
    cp -- "$work/key.pem" packaging/release-key.pem
    scripts/check-manifests.py
    echo "Wrote packaging/release-certificate.pem and packaging/release-key.pem, from $token. Commit both."
    exit
fi

find_tools
[[ -f packaging/release-certificate.pem && -f packaging/release-key.pem ]] ||
    fail "The public key isn't in packaging yet. Get it with: scripts/sign-release.sh --write-key"
scripts/check-manifests.py

# --- The draft ---

# Prints what a Python expression makes of the JSON in a file, which is `it`. A list gets a line for each.
json() {
    python3 -I -c 'import json, sys
it = json.load(open(sys.argv[1]))
found = eval(sys.argv[2])
print(*(found if isinstance(found, list) else [found]), sep="\n")' "$1" "$2"
}

gh api user > "$work/user" || fail "Log in to GitHub first: gh auth login"
gh api "repos/$repository" > "$work/repository" || fail "Can't ask GitHub for $repository"
[[ "$(json "$work/repository" 'it.get("permissions", {}).get("push")')" == True ]] ||
    fail "gh is logged in as $(json "$work/user" 'it["login"]'), who may not write to $repository, and so sees no draft.
Log in with another account, or change to it with: gh auth switch"

[[ -z "$(git status --porcelain)" ]] || fail "Something here isn't committed, so this isn't what GitHub has built:
$(git status --short)"
commit="$(git rev-parse HEAD)"
version="$(< packaging/version)"
tag="v$version"

view() {
    gh release view "$tag" --repo "$repository" --json isDraft,targetCommitish,url,assets
}
view > "$work/draft" || fail "GitHub has no draft of $version, or doesn't show it. The button of release.yml makes one."
[[ "$(json "$work/draft" 'it["isDraft"]')" == True ]] || fail "$version is published already. Nothing was changed."
target="$(json "$work/draft" 'it["targetCommitish"]')"
[[ "$target" == "$commit" ]] || fail "The draft is of the commit
  $target, and here is
  $commit. Look at the first, and check it out, or delete the draft and make another."
url="$(json "$work/draft" 'it["url"]')"

names="$(json "$work/draft" 'sorted(asset["name"] for asset in it["assets"])' | LC_ALL=C sort)"
wanted_names="$(scripts/release.py files | LC_ALL=C sort)"
signed_names="$(scripts/release.py files --signed | LC_ALL=C sort)"
if [[ "$names" == "$signed_names" ]]; then
    echo "The draft is signed already: $url"
    exit
fi
missing="$(comm -13 <(echo "$names") <(echo "$wanted_names"))"
[[ -z "$missing" ]] || fail "The draft has not all files. Missing: $missing"
# What this script uploaded before it was cut off may be there, and is replaced.
unknown="$(comm -23 <(echo "$names") <(printf '%s\n' "$wanted_names" "$signed_names" | LC_ALL=C sort -u))"
[[ -z "$unknown" ]] || fail "The draft has files that don't belong to a release: $unknown"
mapfile -t files <<< "$wanted_names"

look_at_token
chosen="$(< "$work/token")"
echo "The key is on: $token"

# --- Where its files come from ---

mkdir -- "$work/release"
patterns=()
for name in "${files[@]}"; do patterns+=(--pattern "$name"); done
echo "Downloading the draft of $version"
gh release download "$tag" --repo "$repository" --dir "$work/release" "${patterns[@]}" || fail "Can't download the draft"
[[ "$(ls -A -- "$work/release" | LC_ALL=C sort)" == "$wanted_names" ]] || fail "Not all files came. Try again."

for name in "${files[@]}"; do
    # Nobody else's workflow, branch, commit or machine.
    (cd -- "$work/release" && gh attestation verify "$name" --repo "$repository" \
        --signer-workflow "$repository/.github/workflows/release.yml" \
        --source-ref refs/heads/main --source-digest "$commit" --deny-self-hosted-runners) > "$work/proof" 2>&1 || {
        cat -- "$work/proof" >&2
        fail "$name wasn't built by release.yml from this commit on main, or GitHub can't prove it. No PIN was sent."
    }
    echo "Built by GitHub from this commit: $name"
done

source="$(scripts/release.py files | grep '^OpenJDK')"
[[ "$(sha256sum < "$work/release/$source" | cut -d ' ' -f 1)" == "$(awk '$1 == "source" { print $2 }' packaging/java)" ]] ||
    fail "$source isn't the source of Java that packaging/java names"
unsigned="passkmp-$version-unsigned.apk"
apk="passkmp_$version.apk"
scripts/check-manifests.py --apk "$work/release/$unsigned" --aapt2 "$tools/aapt2"

# --- Signing ---

# The download took a while. Whatever is plugged in now gets the PIN, so it must still be the same.
look_at_token
[[ "$(< "$work/token")" == "$chosen" ]] || fail "Another YubiKey is plugged in than before. Now it is
$token. No PIN was sent. Start again with the right one."
use_token

echo "
This signs version $version, of the commit
  $(git log -1 --format='%H %s')
Leave the YubiKey in, and type the PIN of its PIV application, which isn't that of OpenPGP. It goes to:
  $token
Then touch the YubiKey each time it blinks, which should be four times: three for the Android app, and one for the list."
pin=
IFS= read -rsp "PIN: " pin || true
echo
[[ -n "$pin" ]] || fail "No PIN was sent, and nothing was signed."

# By a pipe, and never as an argument, in the environment or in a file, where other programs could see it.
printf '%s\n' "$pin" | sign_apk "$work/release/$unsigned" "$work/$apk"
found="$(certificate_of "$work/$apk")"
[[ "$found" == "$wanted" ]] || fail "The app was signed with $found, and packaging/android-certificate has $wanted.
Nothing was uploaded."
rm -- "$work/release/$unsigned"
mv -- "$work/$apk" "$work/release/$apk"

scripts/release.py sums "$work/release" > "$work/SHA256SUMS"
printf '%s\n' "$pin" | java "${java[0]}" scripts/SignFile.java "$work/pkcs11.cfg" "$wanted" "$work/SHA256SUMS" \
    "$work/SHA256SUMS.sig" || fail "The list of the files wasn't signed. Nothing was uploaded. Run this again."
pin=
mv -- "$work/SHA256SUMS" "$work/SHA256SUMS.sig" "$work/release/"

# As everyone who gets them can check them.
(
    cd -- "$work/release"
    openssl dgst -sha256 -verify "$root/packaging/release-key.pem" -signature SHA256SUMS.sig SHA256SUMS > "$work/checked" &&
        sha256sum --strict --check SHA256SUMS >> "$work/checked"
) || fail "The signature is wrong. Nothing was uploaded."
[[ "$(ls -A -- "$work/release" | LC_ALL=C sort)" == "$signed_names" ]] || fail "Something else is among the files. Nothing was uploaded."

# --- Back to the draft ---

again="The draft isn't complete. Run this again, and it begins anew."
for name in "$apk" SHA256SUMS SHA256SUMS.sig; do
    gh release upload "$tag" "$work/release/$name" --repo "$repository" --clobber || fail "$again"
done
# Last: as long as it is there, the draft isn't signed.
gh release delete-asset "$tag" "$unsigned" --repo "$repository" --yes || fail "$again"
view > "$work/draft" || fail "$again"
[[ "$(json "$work/draft" 'sorted(asset["name"] for asset in it["assets"])' | LC_ALL=C sort)" == "$signed_names" ]] || fail "$again"

echo "
Signed version $version. Look at the draft, and publish it there when it is right:
  $url"
