#!/usr/bin/env bash
#
# Sees that the packages for Linux can be installed on a clean system, and that the app in them starts there. See
# try-app.py for what that means.
#
# Usage: scripts/try-linux-packages.sh <directory> [image...]
#
# The directory must have one package by package-deb.sh, and one archive by package-archive.sh. The images are those of
# Docker, by default ubuntu:24.04 and ubuntu:26.04. Each gets a container, which is gone afterwards. Nothing is installed
# on this computer.
#
# Needs Docker, and the network.

set -euo pipefail

fail() {
    echo "$1" >&2
    exit "${2:-1}"
}

[[ $# -ge 1 && -n "$1" && "$1" != -* ]] || fail "Usage: scripts/try-linux-packages.sh <directory> [image...]" 2
packages="$(realpath -- "$1")"
shift
[[ $# -gt 0 ]] || set -- ubuntu:24.04 ubuntu:26.04
scripts="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
debs=("$packages"/passkmp_*_amd64.deb)
archives=("$packages"/passkmp-*-linux-x64.tar.gz)
[[ ${#debs[@]} -eq 1 && -f "${debs[0]}" && ${#archives[@]} -eq 1 && -f "${archives[0]}" ]] ||
    fail "$packages must have one .deb and one archive of the app"

work="$(mktemp -d "${TMPDIR:-/tmp}/passkmp-packages.XXXXXXXXXX")"
trap 'rm -rf -- "$work"' EXIT

# Runs in the container. The package and the archive are tried at the same time, each on a display of its own.
cat > "$work/try" <<'END'
set -euo pipefail
apt-get -qq update
apt-get -qq install -y --no-install-recommends python3 xvfb xauth "$DEB" > /tmp/apt 2>&1 || { cat /tmp/apt; exit 1; }
mkdir /opt/app
tar -xzf "$ARCHIVE" -C /opt/app --strip-components=1
useradd --create-home someone
try() {
    runuser -u someone -- env LANG=C.UTF-8 xvfb-run -n "$1" python3 /scripts/try-app.py "$2" > "/tmp/$1" 2>&1
}
try 98 /usr/bin/passkmp &
package=$!
try 99 /opt/app/bin/passkmp &
archive=$!
status=0
wait "$package" || status=1
echo "- The package"
cat /tmp/98
wait "$archive" || status=1
echo "- The archive"
cat /tmp/99
apt-get -qq remove -y passkmp > /dev/null 2>&1
[[ ! -e /usr/bin/passkmp && ! -e /usr/lib/passkmp ]] || { echo "The package left something"; status=1; }
exit "$status"
END

running=()
for image in "$@"; do
    docker run --rm --volume "$packages:/packages:ro" --volume "$scripts:/scripts:ro" --volume "$work/try:/try:ro" \
        --env DEB="/packages/${debs[0]##*/}" --env ARCHIVE="/packages/${archives[0]##*/}" \
        --env DEBIAN_FRONTEND=noninteractive "$image" bash /try > "$work/${#running[@]}" 2>&1 &
    running+=("$!")
done
failed=()
number=0
for image in "$@"; do
    wait "${running[$number]}" || failed+=("$image")
    echo "--- $image"
    cat -- "$work/$number"
    number=$((number + 1))
done
[[ ${#failed[@]} -eq 0 ]] || fail "The packages don't work on: ${failed[*]}"
echo "The packages work on: $*"
