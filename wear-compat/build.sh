#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
set -euo pipefail
root=$(dirname "$(realpath "$0")")
sdk=${ANDROID_SDK_ROOT:-${ANDROID_HOME:?Set ANDROID_SDK_ROOT}}
bt="$sdk/build-tools/${BUILD_TOOLS_VERSION:-36.0.0}"
android="$sdk/platforms/android-35/android.jar"
out="$root/out"
mkdir -p "$out"
work=$(mktemp -d "$out/build.XXXXXXXX")
trap 'rm -rf "$work"' EXIT

javac --release 8 -cp "$android" -d "$work/api" "$root/api/com/google/android/wearable/input/WearableInputDevice.java"
javac --release 8 -cp "$android" -d "$work/runtime" "$root/runtime/com/google/android/wearable/input/WearableInputDevice.java"
diff -u <(javap -public -s -classpath "$work/api" com.google.android.wearable.input.WearableInputDevice) \
    <(javap -public -s -classpath "$work/runtime" com.google.android.wearable.input.WearableInputDevice)
javac --release 8 -cp "$android" -d "$work/companion" "$root/companion/org/petalos/wearcompat/"*.java
jar cf "$out/petal-local-handoff.jar" -C "$work/companion" org
mkdir -p "$work/runtime-dex"
"$bt/d8" --lib "$android" --min-api 35 --output "$work/runtime-dex" "$work/runtime/com/google/android/wearable/input/WearableInputDevice.class"
license=${APACHE_LICENSE_FILE:-$root/../../../external/okhttp/LICENSE}
python3 - "$root" "$out" "$work/runtime-dex/classes.dex" "$license" <<'PY'
import io, pathlib, sys, zipfile
root, out, dex, license = map(pathlib.Path, sys.argv[1:])
def entry(archive, name, data):
    info = zipfile.ZipInfo(name)
    info.create_system = 3
    info.external_attr = 0o100644 << 16
    archive.writestr(info, data)

jar = io.BytesIO()
with zipfile.ZipFile(jar, 'w') as z:
    entry(z, 'classes.dex', dex.read_bytes())
with zipfile.ZipFile(out / 'petal-wear-compat.zip', 'w') as z:
    entry(z, 'LICENSE', license.read_bytes())
    for path in sorted((root / 'module').rglob('*')):
        if path.is_file():
            entry(z, path.relative_to(root / 'module').as_posix(), path.read_bytes())
    entry(z, 'system/framework/petal-wear-compat.jar', jar.getvalue())
PY

# Pure AndroidX Wear fixture: include only the widget's classes and resources, and
# ship the unchanged AAR license alongside them. No network or Gradle required.
if [[ ${BUILD_ANDROIDX_FIXTURE:-1} == 1 ]]; then
    aar=${WEAR_AAR:-$root/../../../prebuilts/sdk/current/androidx/m2repository/androidx/wear/wear/1.4.0-alpha02/wear-1.4.0-alpha02.aar}
    python3 "$root/prepare_androidx.py" "$aar" "$work/androidx"
    "$bt/aapt2" compile --dir "$work/androidx/res" -o "$work/androidx/res.zip"
fi

export FIXTURE_KEYSTORE_PASSWORD=${FIXTURE_KEYSTORE_PASSWORD:-android}
export FIXTURE_KEY_PASSWORD=${FIXTURE_KEY_PASSWORD:-android}
key=${FIXTURE_KEYSTORE:-$out/fixture-test.p12}
alias=${FIXTURE_KEY_ALIAS:-androiddebugkey}
if [[ ! -f "$key" && -z ${FIXTURE_KEYSTORE:-} ]]; then
    keytool -genkeypair -keystore "$key" -storepass:env FIXTURE_KEYSTORE_PASSWORD \
        -keypass:env FIXTURE_KEY_PASSWORD -alias "$alias" -keyalg RSA -keysize 2048 \
        -validity 10000 -dname 'CN=petalOS Wear fixture test key'
fi

src="$root/fixtures/src/org/petalos/wearfixture"
build_apk() {
    local name=$1 activity=${2:-}
    shift 2
    local stage="$work/$name"
    mkdir -p "$stage/dex"
    local manifest="$root/fixtures/${name##*/}.xml"
    local classpath="$android:$work/api"
    local -a resources=() dependencies=() generated=()
    if [[ "$name" == required-v2 ]]; then
        manifest="$stage/AndroidManifest.xml"
        sed 's/android:versionCode="1"/android:versionCode="2"/' "$root/fixtures/required.xml" > "$manifest"
    elif [[ "$name" == androidx ]]; then
        classpath="$classpath:$work/androidx/widget.jar"
        resources=(--java "$stage/generated" --custom-package androidx.wear -A "$work/androidx/assets" "$work/androidx/res.zip")
        dependencies=("$work/androidx/widget.jar")
        generated=("$stage/generated/androidx/wear/R.java")
    elif [[ "$name" == companion-* || "$name" == wear-launcher || "$name" == route-* ]]; then
        classpath="$classpath:$out/petal-local-handoff.jar"
        dependencies=("$out/petal-local-handoff.jar")
        if [[ "$name" == companion-* ]]; then generated=("$src/CompanionProtocol.java"); fi
        if [[ "$name" == companion-peer ]]; then
            generated+=("$src/CompanionPhoneActivity.java")
        fi
    fi
    "$bt/aapt2" link -I "$android" --manifest "$manifest" -o "$stage/raw.apk" "${resources[@]}"
    if [[ -n "$activity" ]]; then
        javac --release 8 -cp "$classpath" -d "$stage/classes" "$src/Screen.java" "$src/$activity.java" "${generated[@]}"
        local -a classes=("$stage/classes/org/petalos/wearfixture/"*.class)
        if [[ "$name" == androidx ]]; then
            classes+=("$stage/classes/androidx/wear/"*.class)
        fi
        "$bt/d8" --lib "$android" --classpath "$work/api" --min-api 35 --output "$stage/dex" \
            "${classes[@]}" "${dependencies[@]}"
    fi
    python3 - "$stage" "$work/native" "$@" <<'PY'
import pathlib, sys, zipfile
stage, native = map(pathlib.Path, sys.argv[1:3])
with zipfile.ZipFile(stage / 'raw.apk', 'a') as z:
    dex = stage / 'dex/classes.dex'
    if dex.exists():
        z.writestr(zipfile.ZipInfo('classes.dex'), dex.read_bytes(), zipfile.ZIP_DEFLATED)
    for entry in sys.argv[3:]:
        z.writestr(zipfile.ZipInfo(entry), (native / entry).read_bytes())
PY
    "$bt/zipalign" -P 16 -f 4 "$stage/raw.apk" "$stage/aligned.apk"
    "$bt/apksigner" sign --ks "$key" --ks-key-alias "$alias" \
        --ks-pass env:FIXTURE_KEYSTORE_PASSWORD --key-pass env:FIXTURE_KEY_PASSWORD \
        --v4-signing-enabled false --out "$out/$name.apk" "$stage/aligned.apk"
    "$bt/apksigner" verify "$out/$name.apk"
}

build_apk required TimerActivity
build_apk required-v2 TimerActivity
build_apk unsupported SensorActivity
build_apk control ControlActivity
build_apk watch-only ''
build_apk companion-client CompanionClientActivity
build_apk companion-peer CompanionPeerService
build_apk wear-launcher WearLauncherActivity
build_apk route-client RouteActivity
build_apk route-peer RouteProvider
if [[ ${BUILD_ANDROIDX_FIXTURE:-1} == 1 ]]; then
    build_apk androidx AndroidxActivity
fi

if [[ ${BUILD_SPLIT_FIXTURE:-1} == 1 ]]; then
    ndk=${ANDROID_NDK_ROOT:-$sdk/ndk/28.2.13676358}
    cc="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin/x86_64-linux-android35-clang"
    mkdir -p "$work/native/lib/x86_64" "$out/splits"
    "$cc" -Wall -Werror -shared -nostdlib -o "$work/native/lib/x86_64/libwear_fixture.so" "$root/fixtures/native.c"
    build_apk splits/base ''
    build_apk splits/config.x86_64 '' lib/x86_64/libwear_fixture.so
fi
