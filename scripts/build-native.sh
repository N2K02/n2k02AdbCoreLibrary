#!/usr/bin/env bash
# Build host contract tests and all four production JNI libraries from the exact pin.
set -euo pipefail
cd "$(dirname "$0")/.."
version=1.85.1
sdk="${ANDROID_SDK_ROOT:-${ANDROID_HOME:?Android SDK required}}"
ndk="$sdk/ndk/28.2.13676358"
bin="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin"
export CARGO_TARGET_DIR="$PWD/native/target"
cargo +"$version" test --locked --release --manifest-path native/Cargo.toml
cargo +"$version" build --locked --release --manifest-path native/Cargo.toml
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$bin/aarch64-linux-android26-clang"
export CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_LINKER="$bin/armv7a-linux-androideabi26-clang"
export CARGO_TARGET_I686_LINUX_ANDROID_LINKER="$bin/i686-linux-android26-clang"
export CARGO_TARGET_X86_64_LINUX_ANDROID_LINKER="$bin/x86_64-linux-android26-clang"
export RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384"
for pair in aarch64-linux-android:arm64-v8a armv7-linux-androideabi:armeabi-v7a i686-linux-android:x86 x86_64-linux-android:x86_64; do
  target="${pair%:*}"; abi="${pair#*:}"
  cargo +"$version" build --locked --release --manifest-path native/Cargo.toml --target "$target"
  source="native/target/$target/release/libadb_frame_scan.so"
  out="adb-core/build/generated/adb-frame-jni/$abi"
  mkdir -p "$out"
  cp "$source" "$out/libadb_frame_scan.so"
  "$bin/llvm-readelf" -lW "$source" | awk '$1=="LOAD" {n++; if($NF!="0x4000") bad=1} END {exit(n==0 || bad)}'
  "$bin/llvm-readelf" -h "$source" | grep 'Machine:'
  "$bin/llvm-nm" -D "$source" | grep 'Java_dev_n2k02_adb_core_NativeDelimiterScan_nativeTelemetry
  # no_std still calls libc (abort, memory and CRT helpers); record DT_NEEDED.
  "$bin/llvm-readelf" -dW "$source" | grep -F 'Shared library: [libc.so]'
  stat -c "%n %s bytes" "$source"
done

  # no_std still calls libc (abort, memory and CRT helpers); record DT_NEEDED.
  "$bin/llvm-readelf" -dW "$source" | grep -F 'Shared library: [libc.so]'
  stat -c "%n %s bytes" "$source"
done
