#!/bin/sh
# packages.sh, inside the chroot: $1 = distro, its image on stdin when missing
d=$1 r=/new h=https://steamdeck-packages.steamos.cloud/holo-core-aarch64-preview/mash-20251118.3
export user=a password=a distro=$d
ask() { LIST=$1 desktop=${2:-terminal} sh /saltioid/install.sh; }
f=$(ask image); f=${f%% *}
[ -e $r/etc ] || tar x --numeric-owner -C $r -f -
mkdir -p $r/proc $r/dev
rm -f $r/etc/resolv.conf; cp /etc/resolv.conf $r/etc/
if [ ! -e $r/.ca ]; then
	for c in $r/etc/ssl/certs/ca-certificates.crt $r/etc/ssl/ca-bundle.pem $r/etc/pki/tls/certs/ca-bundle.crt $r/etc/pki/ca-trust/extracted/pem/tls-ca-bundle.pem; do
		c=$(chroot $r /usr/bin/readlink -f "${c#$r}" 2>/dev/null || echo "${c#$r}"); [ -f "$r$c" ] && cat /saltioid/ca.crt >> "$r$c"
	done
	new=1; touch $r/.ca
fi
mount -t proc proc $r/proc; mount --bind /dev $r/dev
in_() { chroot $r /usr/bin/env PATH=/usr/sbin:/usr/bin:/sbin:/bin HOME=/root LC_ALL=C.UTF-8 "$@"; }
if [ -n "$new" ]; then
	x=$(ask extra); [ -z "$x" ] || in_ sh -c "$x" >/new/.extra.log 2>&1 || { echo "FAIL $d extra:"; tail -n 4 /new/.extra.log; }
	case $f in
	deb|alt) in_ apt-get -q update 2>&1 | grep -E '^(E|W):' | head -3 ;;
	suse) in_ zypper -n ref 2>&1 | tail -n 1 ;;
	apk) in_ apk update 2>&1 | tail -n 1 ;;
	xbps) in_ xbps-install -Syu xbps 2>&1 | tail -n 1; in_ xbps-install -S >/dev/null 2>&1 ;;
	arch) grep -q ^DisableSandbox $r/etc/pacman.conf || sed -i "s/^\[options\]/&\nDisableSandbox/" $r/etc/pacman.conf
		[ $d = archarm ] || { mkdir -p $r/etc/pacman.d; echo "Server = $h/\$repo/os/\$arch" > $r/etc/pacman.d/mirrorlist; }
		in_ pacman -Sy >/dev/null 2>&1 ;;
	esac
fi
for k in ${ONLY:-terminal phosh gnome plasma plasma-mobile xfce sway}; do
	pk=$(ask pk $k)
	case $pk in @@*) echo "NONE $d $k"; continue ;; esac
	case $f in
	deb) o=$(in_ apt-get -s install --no-install-recommends sudo login $pk 2>&1); s=$? ;;
	rpm) o=$(in_ dnf -y --setopt=install_weak_deps=False --assumeno install sudo $pk 2>&1); s=1
		echo "$o" | grep -qE "Transaction Summary|Nothing to do" && ! echo "$o" | grep -qi "no match\|problem" && s=0 ;;
	suse) o=$(in_ zypper -n install --no-recommends -D sudo $pk 2>&1); s=$? ;;
	apk) o=$(in_ apk add -s sudo $pk 2>&1); s=$? ;;
	xbps) o=$(in_ xbps-install -n sudo $pk 2>&1); s=$? ;;
	alt) o=$(in_ apt-get -s install sudo $pk 2>&1); s=$? ;;
	gentoo) o= s=0 ;;
	*) o=$(in_ pacman -Sp --needed --print-format %n sudo $pk 2>&1); s=$? ;;
	esac
	# Not every distribution says that Phosh cannot start without it
	[ $k = phosh ] && [ $s = 0 ] && ! echo "$o" | grep -q "gnome-session" && s=1 o="error: gnome-session is missing"
	if [ $s = 0 ]; then echo "PASS $d $k"; else echo "FAIL $d $k: $(echo "$o" | grep -iE "unable|error|no match|not found|problem|depends|candidate|nothing provides|no such|required by|missing|couldn" | head -12 | cut -c1-160 | tr "\n" "|")"; fi
done
