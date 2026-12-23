#!/bin/sh
# Builds test/out/vm.img, the test VM's initramfs. usage: build-vm.sh <Chlorioid tree>
# FIRST=<a ramdisk for the Android kernel>: for "first=<seconds>", see vm.c
# ANDROID=<its first ramdisk>: test/out/vm-android.img, with the kernel for Android
set -e
C=$(cd "$1" && pwd); cd "$(dirname "$0")"; g=$C/gpu; L=$g/third_party/libvhost-user; s=$g/third_party/libslirp
rm -rf out/root; mkdir -p out/root/proc out/root/sys out/root/dev out/root/tmp
aarch64-linux-gnu-gcc -static -O2 -D_GNU_SOURCE -w -include signal.h -I$L -I$L/include -I$g/third_party -I$g -I$C/rig -I$s/glib -I$s/src \
	-o out/root/init vm.c $g/gpu_core.c $g/gpu_hint.c $g/input_core.c $g/vsock_core.c $g/vdev.c $g/net_core.c $g/snd_core.c $L/libvhost-user.c $s/src/*.c -lpthread
k=${ANDROID:+-android}
cp "$C/kernel/out/linux$k" out/root/linux; cp "$C/kernel/out/stub_exe$k" out/root/stub
[ -z "$FIRST" ] || { cp "$C/kernel/out/linux-android" out/root/first; cp "$C/kernel/out/stub_exe-android" out/root/firststub; cp "$FIRST" out/root/first.img; chmod 755 out/root/first out/root/firststub; chmod 644 out/root/first.img; }
cp "${ANDROID:-../guest/out/initramfs.img}" out/root/initramfs.img; chmod 755 out/root/linux out/root/stub; chmod 644 out/root/initramfs.img
(cd out/root && find . | cpio -o -H newc -R 0:0 2>/dev/null | gzip -1) > out/vm$k.img; ls -l out/vm$k.img
