#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Use a disposable target with no prior fixture data, or the same local signing key.
set -euo pipefail
root=$(dirname "$(realpath "$0")")
out="$root/out"
serial=${1:?usage: bash smoke.sh SERIAL clean|module|wear}
mode=${2:?usage: bash smoke.sh SERIAL clean|module|wear}
case "$mode" in clean|module|wear) ;; *) exit 2 ;; esac
adb_device=(adb -s "$serial")
pkg=org.petalos.wearfixture
start() {
    local app=$1 activity=$2 reply
    "${adb_device[@]}" shell am force-stop "$pkg.$app"
    reply=$("${adb_device[@]}" shell am start -W -a android.intent.action.MAIN \
        -c android.intent.category.LAUNCHER -n "$pkg.$app/$pkg.$activity")
    [[ "$reply" == *'Status: ok'* ]] || { printf '%s\n' "$reply"; return 1; }
    printf '%s\n' "$reply"
}
"${adb_device[@]}" shell 'getprop ro.build.fingerprint; getprop ro.product.cpu.abilist; getenforce'
if [[ $mode == clean ]]; then
    if reply=$("${adb_device[@]}" install -r "$out/required.apk" 2>&1); then
        printf '%s\n' 'Unexpected: clean phone installed a required-library APK.' >&2
        exit 1
    fi
    printf '%s\n' "$reply"
    [[ "$reply" == *INSTALL_FAILED_MISSING_SHARED_LIBRARY* ]]
else
    "${adb_device[@]}" install -r "$out/required.apk"
    start timer TimerActivity
    pid=$("${adb_device[@]}" shell pidof "$pkg.timer")
    logs=$("${adb_device[@]}" logcat --pid="$pid" -d -s PetalWearFixture:I)
    if [[ $mode == module ]]; then
        [[ "$logs" == *'/system/framework/petal-wear-compat.jar'* && "$logs" == *'buttons=unavailable primaryMetadata=false'* ]]
        resolved=$("${adb_device[@]}" shell dumpsys package libraries)
        [[ "$resolved" == *'com.google.android.wearable ->  (jar) /system/framework/petal-wear-compat.jar'* ]]
    else
        [[ "$logs" == *'libraryLoader='* && "$logs" == *'primaryMetadata='* ]]
    fi
fi

for app in control unsupported watch-only androidx; do
    "${adb_device[@]}" install -r "$out/$app.apk"
done
"${adb_device[@]}" install-multiple -r "$out/splits/base.apk" "$out/splits/config.x86_64.apk"
start control ControlActivity
pid=$("${adb_device[@]}" shell pidof "$pkg.control")
logs=$("${adb_device[@]}" logcat --pid="$pid" -d -s PetalWearControl:I)
[[ "$logs" == *'undeclaredWearClass=false'* ]]
if [[ $mode != wear ]]; then
    [[ "$logs" == *'watch=false'* ]]
fi
start sensor SensorActivity
start androidx AndroidxActivity
reply=$("${adb_device[@]}" shell cmd package resolve-activity --brief -a android.intent.action.MAIN \
    -c android.intent.category.LAUNCHER "$pkg.watchonly")
[[ "$reply" == *'No activity found'* ]]
printf '%s\n' 'Fixture smoke checks passed.'
