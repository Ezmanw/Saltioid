#!/bin/bash
# Do the packages of every desktop exist and resolve on a distribution?
# usage: packages.sh <work dir> <distro>
cd "$(dirname "$0")"; w=$1/$2; lxc=https://images.linuxcontainers.org
read -r _ i v < <(LIST=image distro=$2 desktop=terminal user=a password=a sh ../guest/install.sh)
{ if [ -e "$w/etc" ]; then :
elif [ "${i#https:}" != "$i" ]; then
	curl -fsSL "$i" | zstd -dc
else
	p=$(curl -fsSL $lxc/meta/1.0/index-system | awk -F';' -v i="$i" -v v="$v" '$1"/"$2==i && $3=="arm64" && $4==v{print $6}')
	curl -fsSL --retry 5 "$lxc${p}rootfs.tar.xz" | xz -dc
fi; } | ./chroot.sh "$w" sh /saltioid/inside-packages.sh "$2"
