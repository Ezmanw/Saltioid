#!/bin/bash
# Do the packages of every desktop exist and resolve on a distribution?
# usage: packages.sh <work dir> <distro>
cd "$(dirname "$0")"; w=$1/$2; lxc=https://images.linuxcontainers.org
case $2 in
debian) i=debian/trixie ;; ubuntu) i=ubuntu/resolute ;; kali) i=kali/current ;;
fedora) i=fedora/44 ;; archarm) i=archlinux/current ;;
esac
{ if [ -e "$w/etc" ]; then :
elif [ "$2" = holo ]; then
	curl -fsSL https://steamdeck-packages.steamos.cloud/holo-core-aarch64-preview/mash-20251118.3/system.rootfs.zst | zstd -dc
else
	p=$(curl -fsSL $lxc/meta/1.0/index-system | awk -F';' -v i=$i '$1"/"$2==i && $3=="arm64" && $4=="default"{print $6}')
	curl -fsSL "$lxc${p}rootfs.tar.xz" | xz -dc
fi; } | ./chroot.sh "$w" sh /saltioid/inside-packages.sh "$2"
