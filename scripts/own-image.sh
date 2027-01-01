#!/usr/bin/env bash
#
# Gets the image of the app for the packages for Linux: with the version in packaging/version, and the Java that
# packaging/java names, whatever JAVA_HOME is. The source of that Java goes beside a release, so it must be no other.
#
# Usage: scripts/own-image.sh <directory>
#
# The directory must not be there yet, and gets what scripts/build-image.sh makes.
#
# PASSKMP_IMAGE=<directory>   takes the one that this script has made there, in place of building it. One that is of
#                             another version or has another Java is refused.

set -euo pipefail

fail() {
    echo "$1" >&2
    exit "${2:-1}"
}

[[ $# -eq 1 && -n "$1" && "$1" != -* ]] || fail "Usage: scripts/own-image.sh <directory>" 2
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
version="$(< "$root/packaging/version")"
JAVA_HOME="$("$root/scripts/java.py" home)"
export JAVA_HOME

if [[ -z "${PASSKMP_IMAGE:-}" ]]; then
    exec "$root/scripts/build-image.sh" "$1" "$version"
fi
found="$(sed -n 's/^java-options=-Djpackage\.app-version=//p' "$PASSKMP_IMAGE/passkmp-app/lib/app/passkmp-app.cfg")"
[[ "$found" == "$version" ]] || fail "The app in $PASSKMP_IMAGE is of version $found, and packaging/version has $version"
java="$(realpath -- "$PASSKMP_IMAGE/jdk")"
[[ "$java" == "$(realpath -- "$JAVA_HOME")" ]] ||
    fail "The app in $PASSKMP_IMAGE has the Java in $java, and not the one that packaging/java names"
cp -a -- "$PASSKMP_IMAGE" "$1"
