#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
set -euo pipefail
root=$(dirname "$(realpath "$0")")
sdk=${ANDROID_SDK_ROOT:-${ANDROID_HOME:?Set ANDROID_SDK_ROOT}}
out="$root/out"
test -f "$out/petal-local-handoff.jar" || { printf '%s\n' 'Run bash build.sh first.' >&2; exit 1; }
work=$(mktemp -d "$out/play.XXXXXXXX")
trap 'rm -rf "$work"' EXIT
for entry in wearable:20.0.1 base:18.5.0 basement:18.9.0 tasks:18.2.0; do
    artifact="play-services-${entry%:*}"
    version=${entry#*:}
    curl -fsSL --retry 2 "https://dl.google.com/dl/android/maven2/com/google/android/gms/$artifact/$version/$artifact-$version.aar" -o "$work/$artifact.aar"
    unzip -p "$work/$artifact.aar" classes.jar > "$work/$artifact.jar"
done
javac --release 8 -cp "$sdk/platforms/android-35/android.jar:$out/petal-local-handoff.jar:$work/*" \
    -d "$work/classes" "$root/play/org/petalos/wearcompat/PlayWearDiscovery.java"
jar cf "$out/petal-wear-play-adapter.jar" -C "$work/classes" org
