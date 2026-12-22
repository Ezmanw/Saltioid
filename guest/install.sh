#!/bin/sh
# Installs a distribution and a desktop on /dev/ubda (or, for tests, into the
# mounted directory $TARGET). Answers come on stdin after "@@ READY", as
# name=base64 lines ended by "go": distro desktop user password hostname
# timezone, and optionally proxy.
here=$(dirname "$0")
step() { echo "@@ STEP $*"; }
die() { echo "@@ ERR $*"; exit 1; }

if [ -z "$distro" ]; then
	stty -echo 2>/dev/null
	for i in 1 2 3 4 5; do	# ask again if the console lost something
		echo "@@ READY"
		while read -r line; do
			[ "$line" = go ] && break
			k=${line%%=*} v=$(printf %s "${line#*=}" | base64 -d 2>/dev/null)
			case $k in
			distro|desktop|user|password|hostname|timezone|proxy) export "$k=$v" ;;
			esac
		done
		[ -n "$distro" ] && [ -n "$desktop" ] && [ -n "$user" ] && [ -n "$password" ] && break
	done
fi
case $user in ''|root|*[!a-z0-9_-]*|[!a-z]*) die "The user name must be lower-case letters and digits" ;; esac
[ -n "$password" ] || die "No password"
[ -n "$proxy" ] && export http_proxy=$proxy https_proxy=$proxy
[ -s "$here/ca.crt" ] && cat "$here/ca.crt" >> /etc/ssl/certs/ca-certificates.crt

lxc=https://images.linuxcontainers.org
holo=https://steamdeck-packages.steamos.cloud/holo-core-aarch64-preview
holo_v=mash-20251118.3
case $distro in
debian) family=deb image=debian/trixie ;;
ubuntu) family=deb image=ubuntu/resolute ;;
kali) family=deb image=kali/current ;;
fedora) family=rpm image=fedora/44 ;;
archarm) family=arch image=archlinux/current ;;
holo) family=arch image=$holo/$holo_v/system.rootfs.zst ;;
*) die "Unknown system: $distro" ;;
esac

# Package names; "terminal" is the bare system
case $family:$desktop in
*:terminal) pk= ;;
deb:phosh) pk="phosh phoc gnome-session-bin gnome-session-common gnome-settings-daemon feedbackd squeekboard phosh-mobile-settings gnome-terminal nautilus gnome-control-center gnome-software gnome-text-editor" ;;
deb:gnome) pk="gnome-session gnome-shell gnome-terminal nautilus gnome-control-center gnome-software gnome-text-editor" ;;
deb:plasma) pk="plasma-desktop plasma-workspace kwin-wayland konsole dolphin plasma-nm systemsettings kate" ;;
deb:plasma-mobile) pk="plasma-mobile plasma-workspace kwin-wayland konsole dolphin systemsettings" ;;
deb:xfce) pk="xfce4 xfce4-terminal labwc" ;;
deb:sway) pk="sway foot wmenu" ;;
rpm:phosh) pk="phosh phoc stevia stevia-phosh-osk-provider phosh-mobile-settings gnome-terminal nautilus gnome-control-center gnome-software gnome-text-editor" ;;
rpm:gnome) pk="gnome-session gnome-session-wayland-session gnome-shell ptyxis nautilus gnome-control-center gnome-software gnome-text-editor" ;;
rpm:plasma) pk="plasma-desktop plasma-workspace plasma-workspace-wayland kwin konsole dolphin plasma-nm plasma-systemsettings kate" ;;
rpm:plasma-mobile) pk="plasma-mobile konsole dolphin plasma-systemsettings" ;;
rpm:xfce) pk="xfce4-session xfce4-panel xfdesktop xfce4-settings xfce4-session-wayland-session thunar xfce4-terminal labwc" ;;
rpm:sway) pk="sway foot wmenu" ;;
arch:phosh) pk="phosh phoc squeekboard phosh-mobile-settings gnome-console nautilus gnome-control-center gnome-text-editor" ;;
arch:gnome) pk="gnome-session gnome-shell gnome-console nautilus gnome-control-center gnome-software gnome-text-editor" ;;
arch:plasma) pk="plasma-desktop plasma-workspace kwin konsole dolphin plasma-nm systemsettings" ;;
arch:plasma-mobile) pk="plasma-mobile konsole dolphin systemsettings" ;;
arch:xfce) pk="xfce4-session xfce4-panel xfdesktop xfce4-settings thunar xfce4-terminal labwc" ;;
arch:sway) pk="sway foot wmenu" ;;
*) die "Unknown desktop: $desktop" ;;
esac
# What every desktop needs: Mesa's virgl and Venus drivers, sound, fonts, X programs
if [ -n "$pk" ]; then
	case $family in
	deb) pk="$pk libgl1-mesa-dri mesa-vulkan-drivers libegl1 libgles2 xwayland pipewire-pulse wireplumber fonts-noto-core dbus-user-session libpam-systemd xdg-desktop-portal" ;;
	rpm) pk="$pk mesa-dri-drivers mesa-vulkan-drivers mesa-libEGL mesa-libGLES xorg-x11-server-Xwayland pipewire-pulseaudio wireplumber google-noto-sans-fonts dbus-daemon xdg-desktop-portal" ;;
	arch) pk="$pk mesa vulkan-virtio xorg-xwayland pipewire-pulse wireplumber noto-fonts xdg-desktop-portal" ;;
	esac
fi

[ -n "$LIST" ] && { echo $pk; exit; }	# for test/packages.sh

t=${TARGET:-/new}
if [ -z "$TARGET" ]; then
	step 2 "Preparing the disk"
	mkfs.ext4 -q -F -E nodiscard -L saltioid -O ^metadata_csum_seed,^orphan_file /dev/ubda || die "The disk could not be formatted"
	mount -t ext4 -o noatime /dev/ubda "$t" || die "The disk could not be mounted"
	echo "nameserver 10.0.2.3" > /etc/resolv.conf
fi

# ---- the distribution's own image ----
get() { curl -fsSL --retry 5 --retry-all-errors --connect-timeout 20 "$@"; }
step 4 "Looking for the newest image"
sum=
case $image in
https://*) url=$image ;;
*)
	path=$(get "$lxc/meta/1.0/index-system" | awk -F';' -v i="$image" \
		'$1"/"$2 == i && $3 == "arm64" && $4 == "default" { print $6 }')
	[ -n "$path" ] || die "No image for $distro. Is the phone online?"
	url=$lxc${path}rootfs.tar.xz
	sum=$(get "$lxc${path}SHA256SUMS" | awk '$2 ~ /rootfs.tar.xz$/ { print $1 }')
	[ -n "$sum" ] || die "The image has no checksum"
	;;
esac
f=$t/.image
size=$(get -I "$url" | tr -d '\r' | awk 'tolower($1) == "content-length:" { s = $2 } END { print s }')
get -C - -o "$f" "$url" &
pid=$!
while kill -0 $pid 2>/dev/null; do
	have=$(stat -c %s "$f" 2>/dev/null || echo 0)
	[ "${size:-0}" -gt 0 ] && step $((5 + have / 1024 * 20 / (size / 1024 + 1))) \
		"Downloading $distro: $((have / 1048576)) of $((size / 1048576)) MB"
	sleep 2
done
wait $pid || die "The download failed. Is the phone online?"
if [ -n "$sum" ] && [ "$(sha256sum "$f" | cut -d' ' -f1)" != "$sum" ]; then
	die "The download is damaged"
fi
step 26 "Unpacking"
case $url in *.zst) z=zstd ;; *) z=xz ;; esac
$z -dc "$f" | tar -x --numeric-owner --xattrs --xattrs-include='*' -C "$t" -f - || die "The image could not be unpacked"
rm -f "$f"
[ -e "$t/etc" ] || die "The image holds no system"

# ---- inside it ----
mkdir -p "$t/proc" "$t/sys" "$t/dev" "$t/run" "$t/tmp"
{
	mount -t proc proc "$t/proc"
	mount -t sysfs sys "$t/sys"
	mount --bind /dev "$t/dev"
	mount --bind /dev/pts "$t/dev/pts"
	mount -t tmpfs run "$t/run"
	mount -t tmpfs tmp "$t/tmp"
}
rm -f "$t/etc/resolv.conf"
cp /etc/resolv.conf "$t/etc/resolv.conf"
if [ -s "$here/ca.crt" ]; then
	for c in "$t"/etc/ssl/certs/ca-certificates.crt "$t"/etc/pki/tls/certs/ca-bundle.crt \
		"$t"/etc/pki/ca-trust/extracted/pem/tls-ca-bundle.pem; do
		[ -f "$c" ] && cat "$here/ca.crt" >> "$c"
	done
fi
in_() { chroot "$t" /usr/bin/env PATH=/usr/sbin:/usr/bin:/sbin:/bin HOME=/root LC_ALL=C.UTF-8 "$@"; }
# Package managers say a lot: show each line, and count them towards the bar
pct=30
follow() {
	n=0
	while IFS= read -r l; do
		case $l in
		Unpacking*|Setting\ up*|Get:*|*nstalling*|\(*/*\)*|\[*/*\]*)
			n=$((n + 1))
			[ $((n % 8)) = 0 ] && [ $pct -lt 90 ] && pct=$((pct + 1))
			step $pct "$(printf %.90s "$l")" ;;
		*) echo "$l" ;;
		esac
	done
}
# A pipe hides the exit status of its first command
try() { { "$@" 2>&1 || touch "$t/.failed"; } | follow; [ ! -e "$t/.failed" ] || { rm -f "$t/.failed"; false; }; }

echo "$hostname" | grep -Eqx '[a-z0-9-]{1,63}' || hostname=saltioid
echo "$hostname" > "$t/etc/hostname"
printf '127.0.0.1 localhost %s\n::1 localhost\n' "$hostname" > "$t/etc/hosts"
echo "/dev/ubda / ext4 noatime 0 1" > "$t/etc/fstab"

step 30 "Installing packages"
case $family in
deb)
	# Nothing may start inside the installer
	printf '#!/bin/sh\nexit 101\n' > "$t/usr/sbin/policy-rc.d"
	chmod 755 "$t/usr/sbin/policy-rc.d"
	[ "$distro" = ubuntu ] && printf 'Package: snapd\nPin: release *\nPin-Priority: -1\n' > "$t/etc/apt/preferences.d/no-snap"
	sed -i 's|http://|https://|' "$t"/etc/apt/sources.list "$t"/etc/apt/sources.list.d/* 2>/dev/null
	apt="env DEBIAN_FRONTEND=noninteractive apt-get -y -q -o Acquire::Retries=5 -o Dpkg::Use-Pty=0"
	try in_ $apt update || die "The package lists could not be loaded"
	try in_ $apt install --no-install-recommends sudo curl ca-certificates locales passwd login dbus kmod udev $pk ||
		die "The packages could not be installed"
	in_ apt-get clean
	rm -f "$t/usr/sbin/policy-rc.d"
	admin=sudo
	;;
rpm)
	try in_ dnf -y --setopt=install_weak_deps=False --setopt=retries=10 install \
		sudo passwd util-linux dbus systemd-udev glibc-langpack-en $pk || die "The packages could not be installed"
	in_ dnf clean all >/dev/null 2>&1
	admin=wheel
	;;
arch)
	# pacman sandboxes its downloads with a kernel feature chroots may not have
	grep -q '^DisableSandbox' "$t/etc/pacman.conf" || sed -i 's/^\[options\]/&\nDisableSandbox/' "$t/etc/pacman.conf"
	sed -i 's/^CheckSpace/#&/' "$t/etc/pacman.conf"
	if [ "$distro" = holo ]; then
		mkdir -p "$t/etc/pacman.d"
		echo "Server = $holo/$holo_v/\$repo/os/\$arch" > "$t/etc/pacman.d/mirrorlist"
	else
		try in_ pacman-key --init || die "The package keys could not be made"
		try in_ pacman-key --populate archlinuxarm || die "The package keys could not be loaded"
	fi
	try in_ pacman -Syu --noconfirm --needed sudo $pk || die "The packages could not be installed"
	in_ sh -c 'yes | pacman -Scc' >/dev/null 2>&1
	admin=wheel
	;;
esac

step 92 "Creating $user"
in_ sh -c 'getent group "$1" >/dev/null || groupadd -r "$1"' sh $admin
in_ id "$user" >/dev/null 2>&1 || in_ useradd -m -s /bin/bash "$user" || die "The user could not be created"
for g in $admin video render input audio; do
	in_ getent group $g >/dev/null && in_ usermod -aG $g "$user"
done
printf '%s:%s\n' "$user" "$password" | in_ chpasswd || die "The password was not accepted"
in_ usermod -L root 2>/dev/null
mkdir -p "$t/etc/sudoers.d"
echo "%$admin ALL=(ALL:ALL) ALL" > "$t/etc/sudoers.d/saltioid"
chmod 440 "$t/etc/sudoers.d/saltioid"
[ -n "$timezone" ] && [ -e "$t/usr/share/zoneinfo/$timezone" ] && ln -sf "/usr/share/zoneinfo/$timezone" "$t/etc/localtime"

step 95 "Finishing"
# Logging in happens in the app: no display manager, no text consoles
in_ systemctl set-default multi-user.target >/dev/null 2>&1
for u in gdm gdm3 sddm lightdm plasmalogin phosh greetd getty@tty1 console-getty \
	systemd-networkd-wait-online NetworkManager-wait-online; do
	ln -sf /dev/null "$t/etc/systemd/system/$u.service"
done
rm -f "$t/etc/systemd/system/display-manager.service"
: > "$t/etc/machine-id"		# made anew at the first boot
[ -L "$t/etc/resolv.conf" ] || echo "nameserver 10.0.2.3" > "$t/etc/resolv.conf"
# NetworkManager leaves the ready-made connection alone
mkdir -p "$t/etc/NetworkManager/conf.d"
printf '[keyfile]\nunmanaged-devices=interface-name:eth0\n' > "$t/etc/NetworkManager/conf.d/saltioid.conf"
[ -n "$TARGET" ] || "$here/setup.sh" "$t"
[ "$desktop" = terminal ] || ls "$t"/usr/share/wayland-sessions/*.desktop >/dev/null 2>&1 ||
	die "The desktop did not install"
umount "$t/tmp" "$t/run" "$t/dev/pts" "$t/dev" "$t/sys" "$t/proc"
[ -n "$TARGET" ] || umount "$t"
step 100 "Ready"
