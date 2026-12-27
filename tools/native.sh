#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
build=${1:?native output directory}
shift
[[ "$build" == "$PWD/app/build/native" ]] || { echo 'Use the Gradle compileFeed task.' >&2; exit 2; }
ndk="${ANDROID_HOME:?Set ANDROID_HOME}/ndk/28.2.13676358/toolchains/llvm/prebuilt"
case $(uname -s) in
  Linux) host=linux-x86_64 ;;
  Darwin) host=darwin-x86_64 ;;
  *) echo 'Use Linux, WSL or macOS.' >&2; exit 2 ;;
esac
export CARGO_TARGET_DIR="$build/target"
mkdir -p "$build/jni"
for abi; do
    case $abi in
        armeabi-v7a) target=armv7-linux-androideabi; ccbase=armv7a-linux-androideabi ;;
        arm64-v8a) target=aarch64-linux-android; ccbase=$target ;;
        x86_64) target=x86_64-linux-android; ccbase=$target ;;
        *) echo 'Unexpected Android ABI' >&2; exit 2 ;;
    esac
    compiler="$ndk/$host/bin/${ccbase}24-clang"
    "$compiler" -std=c11 -fPIC -fvisibility=hidden -Os -c feed-core/glue.c -o "$build/glue-$abi.o"
    suffix=$(echo "$target" | tr '[:lower:]-' '[:upper:]_')
    flags=("--remap-path-prefix=$HOME=/home/build" "--remap-path-prefix=$PWD=/client" "-Clink-arg=$build/glue-$abi.o")
    if [[ -n "${ANDROID_STD_ROOT:-}" ]]; then flags+=("--sysroot=$ANDROID_STD_ROOT");fi
    CARGO_ENCODED_RUSTFLAGS=$(IFS=$'\x1f'; echo "${flags[*]}")
    export CARGO_ENCODED_RUSTFLAGS
    env "CARGO_TARGET_${suffix}_LINKER=$compiler" cargo build --locked --release \
        --manifest-path feed-core/Cargo.toml --target "$target" -j 2
    mkdir -p "$build/jni/$abi"
    cp "$build/target/$target/release/libfeed_core.so" "$build/jni/$abi/"
done
