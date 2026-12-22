#!/bin/sh
# packages.sh, inside the chroot: $1 = distro, its image on stdin when missing
d=$1 r=/new h=https://steamdeck-packages.steamos.cloud/holo-core-aarch64-preview/mash-20251118.3
export user=a password=a
[ -e $r/etc ] || tar x --numeric-owner -C $r -f -
mkdir -p $r/proc $r/dev
rm -f $r/etc/resolv.conf; cp /etc/resolv.conf $r/etc/
if [ ! -e $r/.ca ]; then
	for c in $r/etc/ssl/certs/ca-certificates.crt $r/etc/pki/tls/certs/ca-bundle.crt $r/etc/pki/ca-trust/extracted/pem/tls-ca-bundle.pem; do
		c=$(chroot $r /usr/bin/readlink -f "${c#$r}" 2>/dev/null); [ -f "$r$c" ] && cat /saltioid/ca.crt >> "$r$c"
	done
	touch $r/.ca
fi
mount -t proc proc $r/proc; mount --bind /dev $r/dev
in_() { chroot $r /usr/bin/env PATH=/usr/sbin:/usr/bin:/sbin:/bin HOME=/root LC_ALL=C.UTF-8 "$@"; }
case $d in
debian|ubuntu|kali) in_ apt-get -q update 2>&1 | grep -E '^(E|W):' | head -3 ;;
holo|archarm) grep -q ^DisableSandbox $r/etc/pacman.conf || sed -i "s/^\[options\]/&\nDisableSandbox/" $r/etc/pacman.conf
	[ $d = archarm ] || { mkdir -p $r/etc/pacman.d; echo "Server = $h/\$repo/os/\$arch" > $r/etc/pacman.d/mirrorlist; }
	in_ pacman -Sy >/dev/null 2>&1 ;;
esac
for k in ${ONLY:-terminal phosh gnome plasma plasma-mobile xfce sway}; do
	pk=$(LIST=1 distro=$d desktop=$k sh /saltioid/install.sh)
	case $d in
	debian|ubuntu|kali) o=$(in_ apt-get -s install --no-install-recommends sudo login $pk 2>&1); s=$? ;;
	fedora) o=$(in_ dnf -y --setopt=install_weak_deps=False --assumeno install sudo $pk 2>&1); s=1
		echo "$o" | grep -qE "Transaction Summary|Nothing to do" && ! echo "$o" | grep -qi "no match\|problem" && s=0 ;;
	*) o=$(in_ pacman -Sp --needed --print-format %n sudo $pk 2>&1); s=$? ;;
	esac
	# Not every distribution says that Phosh cannot start without it
	[ $k = phosh ] && [ $s = 0 ] && ! echo "$o" | grep -q "gnome-session" && s=1 o="error: gnome-session is missing"
	if [ $s = 0 ]; then echo "PASS $d $k"; else echo "FAIL $d $k: $(echo "$o" | grep -iE "unable|error|no match|not found|problem|depends|candidate|nothing provides" | head -6 | tr "\n" "|")"; fi
done
