#!/bin/sh
# Builds the engine for every Android processor type. Needs GO and NDK_BIN (the NDK's llvm bin folder).
cd "$(dirname "$0")" || exit 1
one() {
  mkdir -p "../app/src/main/jniLibs/$1"
  CGO_ENABLED=1 GOOS=android GOARCH=$2 GOARM=7 CC="$NDK_BIN/clang --target=$3" CXX="$NDK_BIN/clang++ --target=$3" \
    "$GO" build -p 5 -tags disable_libutp -trimpath \
    -ldflags="-s -w -checklinkname=0 '-extldflags=-static-libstdc++ -Wl,-z,max-page-size=16384'" \
    -o "../app/src/main/jniLibs/$1/libengine.so" . || exit 1
  echo "$1: $("$NDK_BIN/llvm-readelf" -d "../app/src/main/jniLibs/$1/libengine.so" | grep -o 'lib[a-z_+]*\.so' | tr '\n' ' ')"
}
one armeabi-v7a arm armv7a-linux-androideabi24 & one arm64-v8a arm64 aarch64-linux-android24 &
one x86 386 i686-linux-android24 & one x86_64 amd64 x86_64-linux-android24 & wait
