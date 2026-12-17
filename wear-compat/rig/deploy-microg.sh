#!/usr/bin/env bash
# rebuild petal microG and push it onto the 2-in-1 rig as an update to the system stub, both users
# usage: deploy-microg.sh SERIAL [GMSCORE_DIR]
set -euo pipefail
serial=${1:?serial}
src=${2:-$HOME/Desktop/GmsCore}
sdk=${PETAL_SDK:-$HOME/Android/Sdk}
bt=$sdk/build-tools/36.0.0
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
(cd "$src" && ANDROID_HOME=$HOME/android-sdk ANDROID_SDK_ROOT=$HOME/android-sdk GRADLE_MICROG_VERSION_WITHOUT_GIT=1 \
    ./gradlew --console=plain -q :play-services-core:assembleVtmDefaultRelease)
apk=$(ls "$src"/play-services-core/build/outputs/apk/vtmDefault/release/*.apk | head -1)
"$bt/zipalign" -f -p 4 "$apk" "$work/a.apk"
# debug key: the rig's spoof hook doesn't care who signed it, the stub in /product/app does
"$bt/apksigner" sign --ks "$HOME/.android/debug.keystore" --ks-pass pass:android --out "$work/gms.apk" "$work/a.apk"
adb -s "$serial" install -r "$work/gms.apk"
for user in $(adb -s "$serial" shell pm list users | sed -n 's/.*UserInfo{\([0-9]*\):.*/\1/p'); do
    adb -s "$serial" shell pm grant --user "$user" com.google.android.gms android.permission.INTERACT_ACROSS_USERS || true
    adb -s "$serial" shell am force-stop --user "$user" com.google.android.gms
done
echo "microG deployed to $serial"
