#!/bin/sh
set -eu
cd "$(dirname "$0")"
NDK=/workspace/ndk/android-ndk-r27c
BIN=$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin
SYSROOT=$NDK/toolchains/llvm/prebuilt/linux-x86_64/sysroot
L1=$SYSROOT/usr/lib/aarch64-linux-android/29
BUILTINS=$NDK/toolchains/llvm/prebuilt/linux-x86_64/lib/clang/18/lib/linux/libclang_rt.builtins-aarch64-android.a
/usr/bin/clang -O2 -fPIC -shared --target=aarch64-linux-android29 --sysroot=$SYSROOT \
  -fuse-ld=lld -nostdlib \
  -Wl,-soname,libleaunlock.so -Wl,-z,max-page-size=0x4000 \
  -o leaunlock_native.so main.c \
  $L1/crtbegin_so.o -llog -ldl -lc "$BUILTINS" $L1/crtend_so.o
readelf -h leaunlock_native.so >/dev/null
nm -D leaunlock_native.so | grep -q ' T zygisk_module_entry'
echo "built: $(pwd)/leaunlock_native.so"
readelf -l leaunlock_native.so | grep -E "LOAD" 
