#!/usr/bin/env bash
#
# Runs a command that opens windows on a private display, out of sight of the desktop it is started from: a headless
# Sway with one output of 1280x800, Xwayland, a session bus and a runtime directory of its own, and no system bus.
#
# Usage: scripts/ui-session.sh <command> [argument...]
#
# Ends with the command's exit code, with 124 if the command took longer than UI_SESSION_TIMEOUT seconds (default 60),
# and with 125 if the session failed. Everything started in the session has ended by then, also what the command left
# in the background. The command gets no input, and PASSKMP_UI_SESSION=1. HOME stays as it is.
#
# Needs sway, Xwayland and dbus-run-session.

set -euo pipefail

if [[ $# -eq 0 ]]; then
    echo "Usage: scripts/ui-session.sh <command> [argument...]" >&2
    exit 125
fi
timeout="${UI_SESSION_TIMEOUT:-60}"
if [[ ! "$timeout" =~ ^[1-9][0-9]*$ ]]; then
    echo "UI_SESSION_TIMEOUT must be a number of seconds: $timeout" >&2
    exit 125
fi
for tool in sway swaymsg Xwayland dbus-run-session; do
    command -v "$tool" > /dev/null || { echo "$tool is missing" >&2; exit 125; }
done

dir="$(mktemp -d "${TMPDIR:-/tmp}/passkmp-ui.XXXXXXXXXX")"
timer=

# The processes of this session. All of them have inherited its runtime directory, whose name no others have.
session_pids() {
    local environment
    for environment in /proc/[0-9]*/environ; do
        if grep -qzxF -- "XDG_RUNTIME_DIR=$dir" "$environment"; then
            environment="${environment%/environ}"
            echo "${environment#/proc/}"
        fi
    done 2> /dev/null
}

signal_session() {
    local pids
    mapfile -t pids < <(session_pids)
    [[ ${#pids[@]} -gt 0 ]] || return 1
    kill "-$1" "${pids[@]}" 2> /dev/null || true
}

cleanup() {
    trap '' INT TERM HUP
    [[ -z "$timer" ]] || kill "$timer" 2> /dev/null || true
    # Politely first, so that Xwayland gives back its display number.
    if signal_session TERM; then
        for _ in {1..30}; do
            [[ -n "$(session_pids)" ]] || break
            sleep 0.1
        done
        # Again and again, as one of them may just have started another.
        for _ in {1..20}; do
            signal_session KILL || break
            sleep 0.1
        done
    fi
    # Not into what a desktop service may have mounted there.
    rm -rf --one-file-system -- "$dir" || true
}
trap cleanup EXIT
trap 'exit 129' HUP
trap 'exit 130' INT
trap 'exit 143' TERM

# Sway passes on no exit code, so the command's goes through a file. 3 and 4 are this script's output and errors.
{
    echo '#!/usr/bin/env bash'
    printf '%q ' "$@"
    echo '< /dev/null >&3 2>&4 3>&- 4>&-'
    printf 'echo $? > %q\n' "$dir/status"
    echo 'swaymsg exit'
} > "$dir/run"
chmod +x "$dir/run"

cat > "$dir/sway.conf" <<EOF
xwayland force
output HEADLESS-1 resolution 1280x800
default_border none
exec "$dir/run"
EOF

# With these gone and another runtime directory, nothing in the session finds the desktop it was started from, or the
# SSH agent with its owner's keys. There is no system bus either.
env -u WAYLAND_DISPLAY -u WAYLAND_SOCKET -u DISPLAY -u XAUTHORITY -u SWAYSOCK -u I3SOCK \
    -u DBUS_SESSION_BUS_ADDRESS -u DBUS_STARTER_ADDRESS -u AT_SPI_BUS_ADDRESS -u SSH_AUTH_SOCK \
    XDG_RUNTIME_DIR="$dir" PASSKMP_UI_SESSION=1 DBUS_SYSTEM_BUS_ADDRESS="unix:path=$dir/no-system-bus" \
    WLR_BACKENDS=headless WLR_HEADLESS_OUTPUTS=1 WLR_LIBINPUT_NO_DEVICES=1 WLR_RENDERER=pixman \
    dbus-run-session -- sway -c "$dir/sway.conf" 3>&1 4>&2 > "$dir/sway.log" 2>&1 < /dev/null &
session=$!
sleep "$timeout" > /dev/null 2>&1 &
timer=$!

wait -n "$session" "$timer" || true

if [[ -s "$dir/status" ]]; then
    exit "$(< "$dir/status")"
elif kill -0 "$session" 2> /dev/null; then
    echo "The command took longer than $timeout s" >&2
    exit 124
else
    echo "The session ended before the command did. Sway's log:" >&2
    tail -n 20 "$dir/sway.log" >&2
    exit 125
fi
