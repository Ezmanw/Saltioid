#!/bin/sh
# Builds out/initramfs.img: Alpine's tools, Saltioid's scripts and the agent.
# Needs aarch64-linux-gnu-gcc, curl, cpio, xz. usage: build.sh <Chlorioid tree>
set -e
gpu=${GUEST_GPU:-$(cd "$1" && pwd)/gpu/out/guest}
cd "$(dirname "$0")"
alpine=${ALPINE:-v3.23}
m=https://dl-cdn.alpinelinux.org/alpine
rm -rf out/root && mkdir -p out/root/saltioid out/apk
aarch64-linux-gnu-gcc -static -O2 -Wall -Wno-format-truncation -o out/agent agent.c -lpthread
aarch64-linux-gnu-strip out/agent
if [ ! -x out/apk/sbin/apk.static ]; then
	p=$(curl -fsSL $m/$alpine/main/x86_64/ | grep -o 'apk-tools-static-[^"]*\.apk' | head -n 1)
	curl -fsSL "$m/$alpine/main/x86_64/$p" | tar xz -C out/apk 2>/dev/null
fi
mkdir -p out/keys
curl -fsSL "$m/$alpine/main/aarch64/$(curl -fsSL $m/$alpine/main/aarch64/ | grep -o 'alpine-keys-[^"]*\.apk' | head -n 1)" |
	tar xz -C out/keys 2>/dev/null
mkdir -p out/root/etc/apk/keys
cp out/keys/usr/share/apk/keys/aarch64/* out/root/etc/apk/keys/
out/apk/sbin/apk.static --arch aarch64 --root out/root -X $m/$alpine/main -X $m/$alpine/community \
	--initdb --no-scripts --no-cache add busybox musl e2fsprogs e2fsprogs-extra tar xz zstd curl ca-certificates-bundle coreutils
# --no-scripts leaves busybox without its other names: init makes them
mkdir -p out/root/proc out/root/sys out/root/dev out/root/tmp out/root/root
install -m 755 init out/root/init
install -m 755 install.sh setup.sh session packages.sh add clip repair renderer desktop plasma out/agent out/root/saltioid/
install -m 644 saltioid.pam saltioid-agent.service out/root/saltioid/
# The Adreno driver (Chlorioid's gpu/build-guest-mesa.sh), for phones where Linux may have the GPU
mkdir -p out/root/saltioid/gpu
for f in libvulkan_freedreno.so vk_check; do xz -9e -T0 -k -c "$gpu/$f" > "out/root/saltioid/gpu/$f.xz"; done
[ -z "$EXTRA_CA" ] || cp "$EXTRA_CA" out/root/saltioid/ca.crt	# tests behind a proxy
(cd out/root && find . | cpio -o -H newc -R 0:0 2>/dev/null | gzip -9) > out/initramfs.img
ls -l out/initramfs.img
