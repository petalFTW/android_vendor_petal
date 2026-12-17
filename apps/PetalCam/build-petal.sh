#!/usr/bin/env bash
# Rebuilds the encrypted HDR blob for the CURRENT signing cert, for packaging.
# Usage: ./build-petal.sh <cert.der>   (default: the gradle debug keystore)
set -e
HERE="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-/opt/android-sdk}}"
NDK="${ANDROID_NDK_HOME:-$(ls -d "$SDK"/ndk/* | sort -V | tail -1)}/toolchains/llvm/prebuilt/linux-x86_64/bin"
test -x "$NDK/aarch64-linux-android34-clang++" || { echo "Set ANDROID_NDK_HOME"; exit 1; }
CXX="$NDK/aarch64-linux-android34-clang++"; STRIP="$NDK/llvm-strip"
TMP=$(mktemp -d)
CERT="${1:-}"
if [ -z "$CERT" ]; then
  keytool -exportcert -keystore ~/.android/debug.keystore -storepass android \
    -alias androiddebugkey -file "$TMP/cert.der" >/dev/null 2>&1; CERT="$TMP/cert.der"
fi
python3 -c "import hashlib,sys;open('$TMP/certsha.bin','wb').write(hashlib.sha256(open(sys.argv[1],'rb').read()).digest())" "$CERT"
g++ -O2 -std=c++17 -I"$HERE/jni" -o "$TMP/enc" "$HERE/jni/petal_encrypt.cpp"
"$CXX" -O2 -std=c++17 -fPIC -shared -fvisibility=hidden -ffunction-sections -fdata-sections \
  -Wl,--gc-sections -Wl,-z,max-page-size=16384 -static-libstdc++ \
  -o "$TMP/libpetalhdr.so" "$HERE/jni/petalhdr.cpp"
"$STRIP" --strip-all "$TMP/libpetalhdr.so"
mkdir -p "$HERE/build/petal-assets"
"$TMP/enc" "$TMP/libpetalhdr.so" "$TMP/certsha.bin" "$HERE/build/petal-assets/petalhdr.bin"
rm -rf "$TMP"
if [ "${PETAL_ROM:-0}" = 1 ]; then
  test -n "${1:-}" || { echo "Pass ROM signing certificate DER"; exit 1; }
  cp "$HERE/build/petal-assets/petalhdr.bin" "$HERE/rom-assets/petalhdr.bin"
fi
echo "blob ready: $(ls -l "$HERE/build/petal-assets/petalhdr.bin" | awk '{print $5}') bytes"
