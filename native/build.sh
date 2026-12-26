#!/bin/sh
# Collects everything native into app/src/main/jniLibs/arm64-v8a.
# usage: build.sh <Chlorioid tree>, built before with its kernel/build.sh
# (PRODUCT=desktop and PRODUCT=android), gpu/build-virgl.sh and gpu/build-mesa.sh.
set -e
C=$(cd "$1" && pwd); cd "$(dirname "$0")"
g=$C/gpu L=$g/third_party/libvhost-user s=$g/third_party/libslirp V=$g/out/virgl
NDK=$(ls -d "${ANDROID_HOME:-/opt/android-sdk}"/ndk/* | sort -V | tail -1)/toolchains/llvm/prebuilt/linux-x86_64/bin
CC=$NDK/aarch64-linux-android31-clang
o=../app/src/main/jniLibs/arm64-v8a; mkdir -p "$o" out ../app/src/main/assets
for f in "$s"/src/*.c; do
	$CC -c -fPIC -O2 -w -D_GNU_SOURCE -include signal.h -I$s/glib -I$s/src -o out/slirp-$(basename "$f" .c).o "$f"
done
$CC -shared -fPIC -O2 -D_GNU_SOURCE -DSODIOID_VIRGL -DSODIOID_SHARE -Wall -Wno-unused-parameter -Wl,-z,max-page-size=16384 -Wl,--no-undefined \
	-I$L -I$L/include -I$g/third_party -I$g -I$s/glib -I$s/src -I$V/include -I$V/include/virgl \
	-I${VIRGL_SRC:-$g/out/virgl-src}/virglrenderer/src -o "$o/libsaltioid.so" \
	jni.c screen.c sound.c $g/gpu_core.c $g/gpu_present.c $g/gpu_hint.c $g/gpu_share.c $g/input_core.c $g/vsock_core.c $g/vdev.c $g/net_core.c $g/snd_core.c \
	$L/libvhost-user.c out/slirp-*.o $V/lib/libvirglrenderer.a $V/lib/libepoxy.a \
	-landroid -llog -lEGL -lGLESv3 -lnativewindow -laaudio -ldl -lm
$NDK/llvm-strip "$o/libsaltioid.so"
$CC -O2 -s -D_GNU_SOURCE -Wall -Wl,-z,max-page-size=16384 -o "$o/libgpucheck.so" $g/gpu_check.c -lnativewindow
cp "$g/out/mesa/lib/libEGL_sodioid.so" "$o/"
cp "$g"/out/mesa/lib/libgallium-*.so "$o/"
$NDK/llvm-strip "$o"/libEGL_sodioid.so "$o"/libgallium-*.so
# Android only runs programs that were installed as libraries
cp "$C/kernel/out/linux" "$o/liblinux.so"
cp "$C/kernel/out/stub_exe" "$o/libumlstub.so"
cp "$C/kernel/out/linux-android" "$o/libandroidlinux.so"
cp "$C/kernel/out/stub_exe-android" "$o/libandroidstub.so"
[ ! -f ../guest/out/initramfs.img ] || cp ../guest/out/initramfs.img ../app/src/main/assets/
ls -l "$o"
