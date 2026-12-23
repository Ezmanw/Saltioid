#!/bin/bash
# Runs a command in the installer's own initramfs with <dir> at /new, without a
# VM (needs root, and qemu-user binfmt on x86). Images hold absolute links; in
# here they cannot reach the host's files.
# usage: chroot.sh <dir> <command...>      variables pass through
here=$(cd "$(dirname "$0")/.." && pwd)
mkdir -p "$1" && d=$(cd "$1" && pwd) && shift
exec unshare -m bash -c '
r=$(mktemp -d) && mount -t tmpfs t "$r" && cp -a "$1/guest/out/root/." "$r" || exit 1
cp "$1"/guest/*.sh "$1/guest/session" "$1/guest/desktop" "$1/guest/renderer" "$1/guest/repair" "$1/guest/add" "$1/guest/clip" "$1/guest/out/agent" "$1/guest/saltioid.pam" "$1/guest/saltioid-agent.service" "$1"/test/inside-*.sh "$r/saltioid/"
[ -z "$EXTRA_CA" ] || { cp "$EXTRA_CA" "$r/saltioid/ca.crt"; cat "$EXTRA_CA" >> "$r/etc/ssl/certs/ca-certificates.crt"; }
mkdir -p "$r/new" "$r/proc" "$r/sys" "$r/dev"
mount -t proc proc "$r/proc"; mount --rbind /dev "$r/dev"; mount --bind "$2" "$r/new"
cp /etc/resolv.conf "$r/etc/"; chroot "$r" /bin/busybox --install -s
shift 2; exec chroot "$r" "$@"' _ "$here" "$d" "$@"
