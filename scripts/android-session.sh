#!/usr/bin/env bash
#
# Runs a command with a virtual phone of its own, which has no window and is gone afterwards.
#
# Usage: scripts/android-session.sh <command> [argument...]
#
# Ends with the command's exit code, with 124 if the command took longer than ANDROID_SESSION_TIMEOUT seconds (default
# 600, without the start of the phone), and with 125 if the session failed. The command gets no input, ANDROID_SERIAL
# with the phone, PASSKMP_ANDROID_SESSION=1, and `adb` first on its PATH. What it left in the background ends with it.
#
# Needs KVM, and ANDROID_SDK_ROOT with the emulator, platform-tools and a system image for x86_64, of which it takes the
# newest. It installs nothing there, and doesn't touch other phones, virtual or real. An adb server that wasn't running
# is started, and stays, as others may use it by then.

set -euo pipefail

port=5580
serial="emulator-$port"
# Seconds.
starting_time=240

fail() {
    echo "$1" >&2
    exit 125
}

[[ $# -gt 0 ]] || fail "Usage: scripts/android-session.sh <command> [argument...]"
timeout="${ANDROID_SESSION_TIMEOUT:-600}"
[[ "$timeout" =~ ^[1-9][0-9]*$ ]] || fail "ANDROID_SESSION_TIMEOUT must be a number of seconds: $timeout"
sdk="${ANDROID_SDK_ROOT:-}"
[[ -n "$sdk" ]] || fail "ANDROID_SDK_ROOT must be the directory of an Android SDK with an emulator"
sdk="$(realpath -m -- "$sdk")"
emulator="$sdk/emulator/emulator"
adb="$sdk/platform-tools/adb"
[[ -x "$emulator" ]] || fail "The Android SDK in $sdk has no emulator"
[[ -x "$adb" ]] || fail "The Android SDK in $sdk has no platform-tools"
image="$(find "$sdk/system-images" -mindepth 4 -maxdepth 4 -path '*/x86_64/system.img' -printf '%P\n' 2> /dev/null |
    sort -V | tail -n 1)" || true
[[ -n "$image" ]] || fail "The Android SDK in $sdk has no system image for x86_64"
image="${image%/system.img}"
[[ -r /dev/kvm && -w /dev/kvm ]] || fail "The virtual phone needs KVM, and /dev/kvm can't be used"
for used in "$port" "$((port + 1))"; do
    if (: < "/dev/tcp/127.0.0.1/$used") 2> /dev/null; then
        fail "Port $used is taken, maybe by another virtual phone"
    fi
done

dir="$(mktemp -d "${TMPDIR:-/tmp}/passkmp-android.XXXXXXXXXX")"
phone=
command=
timer=

# Ends the process group $1, politely first. Both groups are our own, made by setsid below.
end_group() {
    [[ -n "$1" ]] || return 0
    kill -TERM -- "-$1" 2> /dev/null || return 0
    for _ in {1..100}; do
        kill -0 -- "-$1" 2> /dev/null || return 0
        sleep 0.1
    done
    kill -KILL -- "-$1" 2> /dev/null || true
}

cleanup() {
    trap '' INT TERM HUP
    [[ -z "$timer" ]] || kill "$timer" 2> /dev/null || true
    end_group "$command"
    end_group "$phone"
    wait
    rm -rf --one-file-system -- "$dir" || true
}
trap cleanup EXIT
trap 'exit 129' HUP
trap 'exit 130' INT
trap 'exit 143' TERM

mkdir -p "$dir/avd/phone.avd"
cat > "$dir/avd/phone.ini" <<EOF
avd.ini.encoding=UTF-8
path=$dir/avd/phone.avd
EOF
# hw.mainKeys=no gives it a navigation bar, as real phones have. Without one, the lowest row of an app is where the
# launcher listens for a swipe up: it comes to the front for a moment at each tap there, and a HOME key then gets lost.
cat > "$dir/avd/phone.avd/config.ini" <<EOF
avd.ini.encoding=UTF-8
AvdId=phone
abi.type=x86_64
disk.dataPartition.size=6G
hw.audioInput=no
hw.camera.back=none
hw.camera.front=none
hw.cpu.arch=x86_64
hw.cpu.ncore=4
hw.gpu.enabled=yes
hw.keyboard=yes
hw.lcd.density=420
hw.lcd.height=2400
hw.lcd.width=1080
hw.mainKeys=no
hw.ramSize=3072
hw.sdCard=no
image.sysdir.1=system-images/$image/
tag.id=$(basename "$(dirname "$image")")
vm.heapSize=256
EOF

# In a session of its own, so that it doesn't end with this one when it is what starts the server.
setsid "$adb" start-server < /dev/null > /dev/null 2>&1 || fail "adb doesn't start"

ANDROID_SDK_ROOT="$sdk" ANDROID_HOME="$sdk" ANDROID_AVD_HOME="$dir/avd" TMPDIR="$dir" \
    setsid "$emulator" @phone -port "$port" -no-window -no-audio -no-snapshot -no-boot-anim -no-metrics \
    -gpu swiftshader_indirect < /dev/null > "$dir/emulator.log" 2>&1 &
phone=$!

in_phone() { timeout 20 "$adb" -s "$serial" shell "$@" < /dev/null 2> /dev/null; }

end=$((SECONDS + starting_time))
until [[ "$(in_phone getprop sys.boot_completed || true)" == 1 ]] && in_phone pm path android > /dev/null; do
    if ! kill -0 "$phone" 2> /dev/null; then
        tail -n 20 "$dir/emulator.log" >&2
        fail "The virtual phone ended while it started. Its log is above."
    fi
    [[ $SECONDS -lt $end ]] || fail "The virtual phone didn't start within $starting_time s"
    sleep 1
done
# Awake and unlocked, with nothing that moves.
in_phone "svc power stayon true; wm dismiss-keyguard
    for name in window_animation_scale transition_animation_scale animator_duration_scale; do
        settings put global \$name 0
    done" > /dev/null || fail "The virtual phone doesn't answer"
# A new phone gets settings from Google in its first minutes, and Android ends every fill when those for autofill
# change. Its Google app may also tell of the weather, which pushes the notifications of our app together.
in_phone "cmd device_config set_sync_disabled_for_tests until_reboot
    pm revoke com.google.android.googlequicksearchbox android.permission.POST_NOTIFICATIONS" > /dev/null || true

ANDROID_SERIAL="$serial" PASSKMP_ANDROID_SESSION=1 PATH="$sdk/platform-tools:$PATH" setsid "$@" < /dev/null &
command=$!
sleep "$timeout" > /dev/null 2>&1 &
timer=$!

status=0
wait -n -p ended "$command" "$timer" "$phone" || status=$?
case "$ended" in
    "$command") exit "$status" ;;
    "$timer") echo "The command took longer than $timeout s" >&2; exit 124 ;;
    *) tail -n 20 "$dir/emulator.log" >&2; fail "The virtual phone ended before the command did. Its log is above." ;;
esac
