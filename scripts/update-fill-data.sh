#!/usr/bin/env bash
#
# Compares the two lists that filling in passwords goes by with the newest ones, and shows the differences. The app
# itself never fetches anything.
#
#   the Public Suffix List     https://publicsuffix.org/list/, which says where one site ends and another begins
#   the certificates of the    https://www.gstatic.com/gpm-passkeys-privileged-apps/apps.json, by Google, which says who
#   browsers in Browsers.kt    may tell which site they show
#
# Usage: scripts/update-fill-data.sh [--write] [--from <directory>]
#
#   --write   also change the files here. Read what it shows before you commit: a browser with a new certificate is
#             believed about every site.
#   --from    take public_suffix_list.dat and apps.json from there, and fetch nothing
#
# To add a browser, put its package in the list below and use --write. It ends with 1 when there are differences that it
# didn't write, and with 2 when something is wrong. Then nothing is changed.

set -euo pipefail

usage() {
    echo "Usage: scripts/update-fill-data.sh [--write] [--from <directory>]" >&2
    exit 2
}

write=no
from=
while [[ $# -gt 0 ]]; do
    case "$1" in
        --write) write=yes ;;
        --from) [[ $# -ge 2 && -d "$2" ]] || usage; from="$(cd "$2" && pwd)"; shift ;;
        *) usage ;;
    esac
    shift
done
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
if [[ -z "$from" ]]; then
    from="$work/fetched"
    mkdir "$from"
    fetch() {
        curl --fail --silent --show-error --location --proto '=https' --proto-redir '=https' --max-time 60 \
            --user-agent curl --output "$from/$1" "$2" || exit 2
    }
    fetch public_suffix_list.dat https://publicsuffix.org/list/public_suffix_list.dat
    fetch apps.json https://www.gstatic.com/gpm-passkeys-privileged-apps/apps.json
fi

python3 -I - "$from" "$root" "$write" <<'PYTHON'
import difflib
import json
import re
import sys
from pathlib import Path

# In the order in which Browsers.kt has them. Not the builds for debugging that the list has too.
PACKAGES = """
com.android.chrome com.chrome.beta com.chrome.dev com.chrome.canary
org.mozilla.firefox org.mozilla.firefox_beta org.mozilla.fenix org.mozilla.focus org.mozilla.klar
com.microsoft.emmx com.microsoft.emmx.beta com.microsoft.emmx.dev com.microsoft.emmx.canary
com.brave.browser com.brave.browser_beta com.brave.browser_nightly
com.vivaldi.browser com.vivaldi.browser.snapshot com.vivaldi.browser.sopranos
com.opera.browser com.opera.browser.beta
com.sec.android.app.sbrowser com.sec.android.app.sbrowser.beta
com.duckduckgo.mobile.android
app.vanadium.browser
""".split()

SUFFIXES = "phone/resources/no/rosbach/pass/phone/public_suffix_list.dat"
BROWSERS = "app/src/fill/Browsers.kt"
BEGIN, END = "            // From scripts/update-fill-data.sh:\n", "            // Until here.\n"
MARKERS = [f"// ==={edge} {part} DOMAINS===" for part in ("ICANN", "PRIVATE") for edge in ("BEGIN", "END")]


def fail(message):
    print(message, file=sys.stderr)
    sys.exit(2)


def suffixes(path):
    """The list as it is, if it is whole."""
    text = path.read_bytes().decode("utf-8").replace("\r\n", "\n")
    lines = text.splitlines()
    rules = [line for line in lines if line.strip() and not line.startswith("//")]
    if "Mozilla Public" not in lines[0] or [line for line in lines if "===" in line] != MARKERS:
        fail("The Public Suffix List isn't whole, or has another form than before")
    if [line for line in lines if line.strip()][-1] != MARKERS[-1] or len(rules) < 9000:
        fail("The Public Suffix List isn't whole")
    return text


def certificates(path):
    """The Kotlin lines for the browsers."""
    release, debug = {}, set()
    for app in json.loads(path.read_text("utf-8"))["apps"]:
        if app["type"] != "android":
            continue
        for signature in app["info"]["signatures"]:
            certificate = signature["cert_fingerprint_sha256"].replace(":", "").lower()
            if not re.fullmatch("[0-9a-f]{64}", certificate):
                fail(f"Not a SHA-256: {certificate}")
            if signature["build"] == "release":
                release.setdefault(app["info"]["package_name"], []).append(certificate)
            else:
                debug.add(certificate)
    for package in PACKAGES:
        # Some have a key for debugging named as one for releases elsewhere in the list.
        found = [certificate for certificate in release.get(package, []) if certificate not in debug]
        if not found:
            fail(f"The list has no release certificate for {package}")
        yield f'            "{package}" to setOf(\n'
        yield from (f'                "{certificate}",\n' for certificate in sorted(set(found)))
        yield "            ),\n"


def main():
    source, root, write = Path(sys.argv[1]), Path(sys.argv[2]), sys.argv[3] == "yes"
    kotlin = (root / BROWSERS).read_text("utf-8")
    if kotlin.count(BEGIN) != 1 or kotlin.count(END) != 1:
        fail(f"{BROWSERS} doesn't have the lines around the list")
    before, rest = kotlin.split(BEGIN)
    after = rest.split(END)[1]
    changed = {
        SUFFIXES: suffixes(source / "public_suffix_list.dat"),
        BROWSERS: before + BEGIN + "".join(certificates(source / "apps.json")) + END + after,
    }
    differs = False
    for name, new in changed.items():
        path = root / name
        old = path.read_text("utf-8") if path.exists() else ""
        if old == new:
            print(f"{name}: up to date")
            continue
        differs = True
        sys.stdout.writelines(difflib.unified_diff(
            old.splitlines(keepends=True), new.splitlines(keepends=True), name, f"{name} (new)", n=1,
        ))
        if write:
            path.write_text(new, "utf-8", newline="\n")
    if write and differs:
        print("Written. Now run ./kotlin test -p jvm -m core and -m app.")
    sys.exit(1 if differs and not write else 0)


try:
    main()
except Exception as error:
    # Not Python's own 1, which would say that there are differences.
    fail(f"The lists can't be used: {type(error).__name__}: {error}")
PYTHON
