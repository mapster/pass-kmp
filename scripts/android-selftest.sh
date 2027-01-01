#!/usr/bin/env bash
#
# Runs the self-tests of androidTestApp on a virtual phone: all of them, or those whose names are given. It checks the
# manifests, builds, and starts the phone and a git server.
#
# Usage: scripts/android-selftest.sh [--list | <name>...]
#
# A name may be a part of one, such as "autofill". Ends with 0 when all pass, and with 1 when one fails, after showing
# why, what the app logged, and which windows got the last touches. When the session fails or takes too long, it ends as
# android-session.sh does, with 125 or 124, and after a signal with 128 and its number. ANDROID_SESSION_TIMEOUT is the
# limit for all of them, here 2400 by default, as a full run takes nearly half an hour. See android-session.sh, which
# says what else is needed.
#
# SELFTEST_VARIANT=release      tests the release build, signed with a key that is made for it and deleted. It also
#                               builds the release of androidApp, and checks what is in it. Needs build-tools in the
#                               SDK, and java and keytool on the PATH.
# SELFTEST_SCREENSHOTS=<dir>    has the tests take screenshots, and puts them there. The windows aren't kept secret
#                               then.

set -euo pipefail

root="$(cd "$(dirname "$0")/.." && pwd)"
app=no.rosbach.pass.test
variant="${SELFTEST_VARIANT:-debug}"

fail() {
    echo "$1" >&2
    exit 1
}

# Ends the process group $1, politely first. It is one of our own, made by setsid below.
end_group() {
    [[ -n "$1" ]] || return 0
    kill -TERM -- "-$1" 2> /dev/null || return 0
    for ((i = 0; i < $2 * 10; i++)); do
        kill -0 -- "-$1" 2> /dev/null || return 0
        sleep 0.1
    done
    kill -KILL -- "-$1" 2> /dev/null || true
}
trap 'exit 129' HUP
trap 'exit 130' INT
trap 'exit 143' TERM

if [[ -z "${SELFTEST_DIR:-}" ]]; then
    # The first time: what doesn't need the phone, so that nothing is built next to it.
    [[ "$variant" == debug || "$variant" == release ]] || fail "SELFTEST_VARIANT must be debug or release: $variant"
    [[ -n "${ANDROID_SDK_ROOT:-}" ]] || fail "ANDROID_SDK_ROOT must be the directory of an Android SDK with an emulator"
    if [[ -n "${SELFTEST_SCREENSHOTS:-}" ]]; then
        mkdir -p -- "$SELFTEST_SCREENSHOTS"
        SELFTEST_SCREENSHOTS="$(realpath -- "$SELFTEST_SCREENSHOTS")"
        export SELFTEST_SCREENSHOTS
    fi
    cd "$root"
    scripts/check-manifests.py
    SELFTEST_DIR="$(mktemp -d "${TMPDIR:-/tmp}/passkmp-selftest.XXXXXXXXXX")"
    export SELFTEST_DIR
    run=
    # The session needs up to 20 seconds to end what is in it, and the phone.
    trap 'trap "" INT TERM HUP; end_group "$run" 40; rm -rf -- "$SELFTEST_DIR"' EXIT

    apks() { find "build/tasks/_$1_buildAndroid${variant^}" -maxdepth 1 -name '*.apk'; }
    if [[ "$variant" == debug ]]; then
        ./kotlin build -m androidTestApp -m phoneServer
        cp "$(apks androidTestApp)" "$SELFTEST_DIR/app.apk"
    else
        tools="$(find "$ANDROID_SDK_ROOT/build-tools" -mindepth 1 -maxdepth 1 -type d 2> /dev/null | sort -V | tail -n 1)" ||
            true
        [[ -x "$tools/apksigner" && -x "$tools/aapt2" ]] ||
            fail "The Android SDK in $ANDROID_SDK_ROOT has no build-tools"
        command -v keytool > /dev/null || fail "keytool is missing"
        # Of the server, there is only a debug build.
        ./kotlin build -m phoneServer
        ./kotlin build -m androidTestApp -m androidApp -v release
        scripts/check-manifests.py --apk "$(apks androidApp)" --aapt2 "$tools/aapt2"
        keytool -genkeypair -keystore "$SELFTEST_DIR/key" -storepass throwaway -alias key -keyalg RSA -keysize 2048 \
            -validity 2 -dname CN=throwaway 2> /dev/null
        "$tools/apksigner" sign --ks "$SELFTEST_DIR/key" --ks-pass pass:throwaway --out "$SELFTEST_DIR/app.apk" \
            "$(apks androidTestApp)"
        rm "$SELFTEST_DIR/key"
    fi
    session=(scripts/android-session.sh)
    export ANDROID_SESSION_TIMEOUT="${ANDROID_SESSION_TIMEOUT:-2400}"
    # In a session that is there already, such as for several runs, that phone does.
    [[ "${PASSKMP_ANDROID_SESSION:-}" != 1 ]] || session=()
    # In the background, as bash would only see a signal after it.
    setsid "${session[@]}" "$root/scripts/android-selftest.sh" "$@" < /dev/null &
    run=$!
    status=0
    wait "$run" || status=$?
    exit "$status"
fi

# From here on in a session, which is what has started this. Never on a phone that was there before.
[[ "${PASSKMP_ANDROID_SESSION:-}" == 1 && "${ANDROID_SERIAL:-}" == emulator-* ]] ||
    fail "SELFTEST_DIR is only for this script itself"
phone() { adb -s "$ANDROID_SERIAL" "$@" < /dev/null; }
# As one word for the shell of the phone.
quoted() { printf "'%s'" "${1//\'/\'\\\'\'}"; }

# Another variant may be there from before, with another key.
phone uninstall "$app" > /dev/null 2>&1 || true
phone install "$SELFTEST_DIR/app.apk" > /dev/null

# Runs the instrumentation $1 with the other arguments.
run_app() {
    local class="$1"
    shift
    phone shell "am instrument -w $* $app/$app.$class" > "$SELFTEST_DIR/answer" 2>&1 || true
}
# Gives the value of $1 in the answer of the last run.
answer() {
    # It may have several lines. A code comes after it.
    awk -v start="INSTRUMENTATION_RESULT: $1=" '
        index($0, start) == 1 { on = 1; $0 = substr($0, length(start) + 1) }
        /^INSTRUMENTATION_/ { on = 0 }
        on' "$SELFTEST_DIR/answer"
}

run_app SelfTest -e list 1
mapfile -t all < <(answer tests)
outside="$(answer outside)"
two_parts="$(answer two-parts)"
[[ ${#all[@]} -gt 0 ]] || fail "The app doesn't list its tests: $(cat "$SELFTEST_DIR/answer")"
if [[ "${1:-}" == --list ]]; then
    printf '%s\n' "${all[@]}"
    exit 0
fi
tests=()
for name in "${all[@]}"; do
    if [[ $# -eq 0 ]]; then tests+=("$name"); fi
    for wanted in "$@"; do
        if [[ "$name" == *"$wanted"* ]]; then tests+=("$name"); break; fi
    done
done
for wanted in "$@"; do
    [[ "$(printf '%s\n' "${all[@]}")" == *"$wanted"* ]] || fail "There is no test '$wanted'"
done

server=
port=
files="/sdcard/Android/data/$app/files"
# The file says that a self-test runs, which one that was stopped can't take back.
trap 'trap "" INT TERM HUP
    end_group "$server" 5
    phone shell "rm -f $files/self-test" > /dev/null 2>&1 || true
    [[ -z "$port" ]] || phone reverse --remove "tcp:$port" > /dev/null 2>&1 || true' EXIT
mkdir "$SELFTEST_DIR/server"
cd "$root"
setsid ./kotlin run -m phoneServer -- "$SELFTEST_DIR/server" < /dev/null > "$SELFTEST_DIR/server.log" 2>&1 &
server=$!
for _ in {1..600}; do
    [[ ! -s "$SELFTEST_DIR/server/port" ]] || break
    kill -0 "$server" 2> /dev/null || break
    sleep 0.1
done
[[ -s "$SELFTEST_DIR/server/port" ]] || { cat "$SELFTEST_DIR/server.log" >&2; fail "The git server doesn't start"; }
port="$(< "$SELFTEST_DIR/server/port")"
uid="$(phone shell "cmd package list packages -U $app" | sed -n "s/^package:$app uid://p" | tr -d '\r')"
phone reverse "tcp:$port" "tcp:$port" > /dev/null

arguments=()
[[ -z "${SELFTEST_SCREENSHOTS:-}" ]] || arguments+=(-e screenshots 1)
failed=0
for name in "${tests[@]}"; do
    # As after it was installed.
    phone shell "pm clear $app && settings delete secure autofill_service && mkdir -p $files &&
        logcat -c" > /dev/null ||
        fail "The app can't be put back to how it was installed, for '$name'"
    phone push -q "$SELFTEST_DIR/server/key.asc" "$SELFTEST_DIR/server/url" "$files/" > /dev/null
    begin=$SECONDS
    class=SelfTest
    if grep -qxF -- "$name" <<< "$outside"; then class=OutsideSelfTest; fi
    # It stops the app itself, so there is no answer. The test says so if it didn't get that far.
    if grep -qxF -- "$name" <<< "$two_parts"; then
        run_app "$class" "${arguments[@]}" -e before 1 -e test "$(quoted "$name")"
        cp "$SELFTEST_DIR/answer" "$SELFTEST_DIR/before"
    fi
    run_app "$class" "${arguments[@]}" -e test "$(quoted "$name")"
    if [[ "$(answer result)" == PASSED ]]; then
        echo "PASSED  $name ($((SECONDS - begin)) s)"
    else
        failed=$((failed + 1))
        echo "FAILED  $name ($((SECONDS - begin)) s)"
        cat "$SELFTEST_DIR/answer"
        ! grep -qxF -- "$name" <<< "$two_parts" || { echo "--- the first part:"; cat "$SELFTEST_DIR/before"; }
        echo "--- the log of the app:"
        phone logcat -d --uid="$uid" '*:W' | tail -n 150 || true
        # Android only says it when it is another window than before. Nothing empties this log between the tests.
        echo "--- the windows that got the last touches, maybe from before this test. It is $(phone shell date +%T):"
        phone logcat -d -b events -s input_interaction | grep input_interaction | tail -n 10 || true
        echo "---"
    fi
    if [[ -n "${SELFTEST_SCREENSHOTS:-}" ]] && phone shell "ls $files/screenshots" > /dev/null 2>&1; then
        phone pull "$files/screenshots/." "$SELFTEST_SCREENSHOTS/" > /dev/null
    fi
done
echo "$((${#tests[@]} - failed)) of ${#tests[@]} self-tests passed"
[[ $failed -eq 0 ]]
