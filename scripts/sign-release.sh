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
# PASSKMP_PKCS11=<library> is as for build-apk.sh. The key is that of the certificate in packaging/android-certificate. Only one YubiKey may be plugged in. Its
# PIN is asked for once, and sent to it twice, for the app and for the list. A wrong one costs one attempt.
#
# Needs gh, which must be logged in with an account that may write to the repository, openssl, git, Python 3.11 or later, a
# JDK, and ANDROID_SDK_ROOT, or ~/Android/Sdk, with build-tools.

# What the caller's shell has for others could put the PIN on the terminal, or in the environment of every program.
set +xa
unset pin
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
for name in release-certificate.pem release-key.pem; do
    # A download is checked with what is on GitHub, and git may have been told to ignore such files.
    git show "HEAD:packaging/$name" 2> /dev/null | cmp -s - "packaging/$name" ||
        fail "packaging/$name isn't committed as it is here. Nobody could check a download with it."
done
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

changes="$(git status --porcelain --untracked-files=all)" || fail "git can't say whether something has changed here"
[[ -z "$changes" ]] || fail "Something here isn't committed, so this isn't what GitHub has built:
$changes"
hidden="$(git ls-files -v | sed -n 's/^[a-zS] //p')"
[[ -z "$hidden" ]] || fail "git was told not to look at these, with update-index, so they may have changed: $hidden"
commit="$(git rev-parse HEAD)"
version="$(< packaging/version)"
tag="v$version"

# Asks GitHub for the draft. It must still be one, and of this commit. Sets `url` and `names`.
read_draft() {
    gh release view "$tag" --repo "$repository" --json isDraft,targetCommitish,url,assets > "$work/draft" ||
        fail "GitHub has no draft of $version, or doesn't show it. The button of release.yml makes one."
    [[ "$(json "$work/draft" 'it["isDraft"]')" == True ]] || fail "$version is published already."
    local target
    target="$(json "$work/draft" 'it["targetCommitish"]')"
    [[ "$target" == "$commit" ]] || fail "The draft is of the commit
  $target, and here is
  $commit. Look at the first, and check it out, or delete the draft and make another."
    url="$(json "$work/draft" 'it["url"]')"
    names="$(json "$work/draft" 'sorted(asset["name"] for asset in it["assets"])' | LC_ALL=C sort)"
}

# Downloads files of the draft, and no others: download <directory> <names, one on each line>
download() {
    local name patterns=()
    while IFS= read -r name; do patterns+=(--pattern "$name"); done <<< "$2"
    mkdir -- "$1"
    gh release download "$tag" --repo "$repository" --dir "$1" "${patterns[@]}" || fail "Can't download the draft"
    [[ "$(ls -A -- "$1" | LC_ALL=C sort)" == "$2" ]] || fail "Not all files came. Try again."
}

# Fails unless GitHub built a file from this commit: prove <directory> <name>. Nobody else's workflow, branch, commit or
# machine.
prove() {
    (cd -- "$1" && gh attestation verify "$2" --repo "$repository" \
        --signer-workflow "$repository/.github/workflows/release.yml" \
        --source-ref refs/heads/main --source-digest "$commit" --deny-self-hosted-runners) > "$work/proof" 2>&1 || {
        cat -- "$work/proof" >&2
        fail "$2 wasn't built by release.yml from this commit on main, or GitHub can't prove it. $unsent"
    }
    echo "Built by GitHub from this commit: $2"
}

# Fails unless a directory has a signed release, as everyone who gets it can check it, and with the right Android app.
check_signed() {
    (
        cd -- "$1"
        openssl dgst -sha256 -verify "$root/packaging/release-key.pem" -signature SHA256SUMS.sig SHA256SUMS &&
            sha256sum --strict --check SHA256SUMS &&
            [[ "$(sed 's/^[0-9a-f]*  //' SHA256SUMS | LC_ALL=C sort)" == "$(grep -v '^SHA256SUMS' <<< "$signed_names")" ]]
    ) > "$work/checked" 2>&1 && [[ "$(certificate_of "$1/$apk")" == "$wanted" ]] || {
        cat -- "$work/checked" >&2
        return 1
    }
}

read_draft
unsigned="passkmp-$version-unsigned.apk"
apk="passkmp_$version.apk"
wanted_names="$(scripts/release.py files | LC_ALL=C sort)"
signed_names="$(scripts/release.py files --signed | LC_ALL=C sort)"
if [[ "$names" == "$signed_names" ]]; then
    echo "The draft has the files of a signed one. Downloading them, to check that"
    download "$work/signed" "$signed_names"
    check_signed "$work/signed" ||
        fail "The draft looks signed, but it isn't right. Don't publish it. Delete it, and make another."
    while IFS= read -r name; do
        case "$name" in "$apk" | SHA256SUMS*) ;; *) prove "$work/signed" "$name" ;; esac
    done <<< "$signed_names"
    echo "The draft is signed already, and right: $url"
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

echo "Downloading the draft of $version"
download "$work/release" "$wanted_names"
for name in "${files[@]}"; do prove "$work/release" "$name"; done

source="$(scripts/release.py files | grep '^OpenJDK')"
[[ "$(sha256sum < "$work/release/$source" | cut -d ' ' -f 1)" == "$(awk '$1 == "source" { print $2 }' packaging/java)" ]] ||
    fail "$source isn't the source of Java that packaging/java names"
scripts/check-manifests.py --apk "$work/release/$unsigned" --aapt2 "$tools/aapt2"

# --- Signing ---

# Whatever is plugged in gets the PIN, so right before that it must still be the same.
look_again() {
    look_at_token
    [[ "$(< "$work/token")" == "$chosen" ]] || fail "Another YubiKey is plugged in than before. Now it is
$token. $unsent Start again with the right one."
    use_token
}
look_again

echo "
This signs version $version, of the commit
  $(git log -1 --format='%H %s')
Leave the YubiKey in, and type the PIN of its PIV application, which isn't that of OpenPGP. It goes to:
  $token
Then touch the YubiKey each time it blinks, which should be four times: three for the Android app, and one for the list."
# Where the input ends before the line does, it was no PIN.
IFS= read -rsp "PIN: " pin || pin=
echo
[[ -n "$pin" ]] || fail "No PIN was sent, and nothing was signed."
# apksigner would try another letter in two encodings, and a wrong PIN then costs two attempts.
(LC_ALL=C; [[ "$pin" =~ ^[[:print:]]{6,8}$ ]]) ||
    fail "The PIN of the PIV application has 6 to 8 digits, or letters without accents. No PIN was sent."
# As that may have taken any time.
look_again

# By a pipe, and never as an argument, in the environment or in a file, where other programs could see it.
unsent="Nothing was uploaded."
printf '%s\n' "$pin" | sign_apk "$work/release/$unsigned" "$work/$apk"
found="$(certificate_of "$work/$apk")"
[[ "$found" == "$wanted" ]] || fail "The app was signed with $found, and packaging/android-certificate has $wanted.
Nothing was uploaded."
rm -- "$work/release/$unsigned"
mv -- "$work/$apk" "$work/release/$apk"

scripts/release.py sums "$work/release" > "$work/SHA256SUMS"
look_again
printf '%s\n' "$pin" | java "${java[0]}" scripts/SignFile.java "$work/pkcs11.cfg" "$wanted" "$work/SHA256SUMS" \
    "$work/SHA256SUMS.sig" || fail "The list of the files wasn't signed. Nothing was uploaded. If the
lines above say CKR_PIN_INCORRECT, that cost one attempt. Otherwise run this again."
pin=
mv -- "$work/SHA256SUMS" "$work/SHA256SUMS.sig" "$work/release/"

check_signed "$work/release" || fail "The signature is wrong. Nothing was uploaded."
[[ "$(ls -A -- "$work/release" | LC_ALL=C sort)" == "$signed_names" ]] || fail "Something else is among the files. Nothing was uploaded."

# --- Back to the draft ---

again="The draft isn't complete. Run this again, and it begins anew."
for name in "$apk" SHA256SUMS SHA256SUMS.sig; do
    gh release upload "$tag" "$work/release/$name" --repo "$repository" --clobber || fail "$again"
done
# Last: as long as it is there, the draft isn't signed.
gh release delete-asset "$tag" "$unsigned" --repo "$repository" --yes || fail "$again"

# What is there now, as others may write to it too.
echo "Downloading the draft again, to check what is there now"
changed="The draft isn't right, or it couldn't be checked. Don't publish it yet: run this again, which says what it is."
(read_draft && [[ "$names" == "$signed_names" ]] && download "$work/again" "$signed_names") || fail "$changed"
cmp -- "$work/release/SHA256SUMS" "$work/again/SHA256SUMS" && check_signed "$work/again" || fail "$changed"

echo "
Signed version $version. Look at the draft, and publish it there when it is right:
  $url"
