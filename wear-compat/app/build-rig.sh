#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# rig build of the Watch app (aapt2 + javac + d8, no gradle). ROM builds use Android.bp instead.
# out: ../out/PetalWatch.apk signed with the debug key; install as a priv-app, see ../rig/README
set -euo pipefail
here=$(dirname "$(realpath "$0")")
top=$(realpath "$here/../../../..")
sdk=${PETAL_SDK:-$HOME/Android/Sdk}
bt=$sdk/build-tools/36.0.0
jar=$sdk/platforms/android-35/android.jar
out=$here/../out
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
mkdir -p "$out" "$work/gen" "$work/cls" "$work/dex"

"$bt/aapt2" compile --dir "$here/src/main/res" -o "$work/res.zip"
"$bt/aapt2" link -o "$work/app.apk" -I "$jar" --manifest "$here/src/main/AndroidManifest.xml" \
    --java "$work/gen" --min-sdk-version 35 --target-sdk-version 35 "$work/res.zip"
{ find "$here/src/main/java" "$work/gen" -name "*.java"; find "$top/tools/apksig/src/main/java" -name "*.java" -not -path "*/apksig/kms/aws/*" -not -path "*/apksig/kms/gcp/*"; } > "$work/srcs"
javac --release 17 -nowarn -Xmaxerrs 20 -encoding UTF-8 -cp "$jar" -d "$work/cls" @"$work/srcs"
"$bt/d8" --min-api 35 --lib "$jar" --output "$work/dex" $(find "$work/cls" -name '*.class')
(cd "$work/dex" && zip -q -j "$work/app.apk" classes*.dex)
"$bt/zipalign" -f -p 4 "$work/app.apk" "$work/aligned.apk"
"$bt/apksigner" sign --ks "$HOME/.android/debug.keystore" --ks-pass pass:android --out "$out/PetalWatch.apk" "$work/aligned.apk"
echo "built $out/PetalWatch.apk"
