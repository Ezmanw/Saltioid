# Which image and packages make up a system. In: $distro and $desktop; out: $family,
# $image, $variant, $extra (a command to run first) and $pk. For install.sh and add.
lxc=https://images.linuxcontainers.org
holo=https://steamdeck-packages.steamos.cloud/holo-core-aarch64-preview
holo_v=mash-20251118.3
case $distro in
debian) family=deb image=debian/trixie ;;
debian-testing) family=deb image=debian/forky ;;
debian-12) family=deb image=debian/bookworm ;;
devuan) family=deb image=devuan/excalibur ;;
ubuntu) family=deb image=ubuntu/resolute ;;
ubuntu-new) family=deb image=ubuntu/stonking ;;
ubuntu-24) family=deb image=ubuntu/noble ;;
kali) family=deb image=kali/current ;;
fedora) family=rpm image=fedora/44 ;;
fedora-45) family=rpm image=fedora/45 ;;
alma) family=rpm image=almalinux/10 ;;
rocky) family=rpm image=rockylinux/10 ;;
centos) family=rpm image=centos/10-Stream ;;
oracle) family=rpm image=oracle/10 ;;
openeuler) family=rpm image=openeuler/24.03 ;;
tumbleweed) family=suse image=opensuse/tumbleweed ;;
leap) family=suse image=opensuse/16.1 ;;
alpine) family=apk image=alpine/3.25 ;;
alpine-edge) family=apk image=alpine/edge ;;
void) family=xbps image=voidlinux/current ;;
gentoo) family=gentoo image=gentoo/current variant=systemd ;;
archarm) family=arch image=archlinux/current ;;
holo) family=arch image=$holo/$holo_v/system.rootfs.zst ;;
*) die "Unknown system: $distro" ;;
esac
# Where the rest of the packages are
extra=
case $distro in
alma|rocky|centos) extra="dnf -y install epel-release && /usr/bin/crb enable" ;;
oracle) extra="dnf -y install oracle-epel-release-el10 dnf-plugins-core && dnf config-manager --enable ol10_codeready_builder" ;;
esac

# Package names; "terminal" is the bare system
case $family:$desktop in
*:terminal) pk= ;;
deb:phosh) pk="phosh phoc gnome-session-bin gnome-session-common gnome-settings-daemon feedbackd squeekboard phosh-mobile-settings gnome-terminal nautilus gnome-control-center gnome-software gnome-text-editor" ;;
deb:gnome) pk="gnome-session gnome-shell gnome-terminal nautilus gnome-control-center gnome-software gnome-text-editor" ;;
deb:plasma) pk="plasma-desktop plasma-workspace kwin-wayland konsole plasma-pa dolphin plasma-nm systemsettings kate" ;;
deb:plasma-mobile) pk="plasma-mobile plasma-workspace kwin-wayland konsole plasma-pa dolphin systemsettings" ;;
deb:xfce) pk="xfce4 xfce4-terminal labwc" ;;
deb:sway) pk="sway foot wmenu" ;;
rpm:phosh) pk="phosh phoc stevia stevia-phosh-osk-provider phosh-mobile-settings gnome-terminal nautilus gnome-control-center gnome-software gnome-text-editor" ;;
rpm:gnome) pk="gnome-session gnome-session-wayland-session gnome-shell ptyxis nautilus gnome-control-center gnome-software gnome-text-editor" ;;
rpm:plasma) pk="plasma-desktop plasma-workspace plasma-workspace-wayland kwin konsole plasma-pa dolphin plasma-nm plasma-systemsettings kate" ;;
rpm:plasma-mobile) pk="plasma-mobile konsole plasma-pa dolphin plasma-systemsettings" ;;
rpm:xfce) pk="xfce4-session xfce4-panel xfdesktop xfce4-settings xfce4-session-wayland-session thunar xfce4-terminal labwc" ;;
rpm:sway) pk="sway foot wmenu" ;;
arch:phosh) pk="phosh phoc squeekboard phosh-mobile-settings gnome-console nautilus gnome-control-center gnome-text-editor" ;;
arch:gnome) pk="gnome-session gnome-shell gnome-console nautilus gnome-control-center gnome-software gnome-text-editor" ;;
arch:plasma) pk="plasma-desktop plasma-workspace kwin konsole plasma-pa dolphin plasma-nm systemsettings" ;;
arch:plasma-mobile) pk="plasma-mobile konsole plasma-pa dolphin systemsettings" ;;
arch:xfce) pk="xfce4-session xfce4-panel xfdesktop xfce4-settings thunar xfce4-terminal labwc" ;;
arch:sway) pk="sway foot wmenu" ;;
suse:gnome) pk="gnome-session gnome-session-wayland gnome-shell gnome-console nautilus gnome-control-center gnome-software gnome-text-editor" ;;
suse:plasma) pk="plasma6-desktop plasma6-session plasma6-workspace kwin6 konsole dolphin plasma6-nm plasma6-pa systemsettings6 kate" ;;
suse:plasma-mobile) pk="plasma6-mobile konsole dolphin plasma6-pa systemsettings6" ;;
suse:xfce) pk="xfce4-session xfce4-session-wayland-experimental xfce4-panel xfdesktop xfce4-settings thunar xfce4-terminal labwc" ;;
suse:sway) pk="sway foot wmenu" ;;
apk:phosh) pk="phosh phoc stevia squeekboard phosh-mobile-settings gnome-console nautilus gnome-control-center gnome-text-editor" ;;
apk:gnome) pk="gnome-session gnome-shell gnome-console nautilus gnome-control-center gnome-software gnome-text-editor" ;;
apk:plasma) pk="plasma-desktop plasma-workspace kwin konsole dolphin plasma-nm plasma-pa systemsettings kate" ;;
apk:plasma-mobile) pk="plasma-mobile konsole dolphin plasma-pa systemsettings" ;;
apk:xfce) pk="xfce4-session xfce4-panel xfdesktop xfce4-settings thunar xfce4-terminal labwc" ;;
apk:sway) pk="sway foot wmenu" ;;
xbps:gnome) pk="gnome-session gnome-shell gnome-console nautilus gnome-control-center gnome-software gnome-text-editor" ;;
xbps:plasma) pk="plasma-desktop plasma-workspace kwin konsole dolphin plasma-nm plasma-pa systemsettings kate" ;;
xbps:xfce) pk="xfce4-session xfce4-panel xfdesktop xfce4-settings Thunar xfce4-terminal labwc" ;;
xbps:sway) pk="sway foot wmenu" ;;
*) die "Unknown desktop: $desktop" ;;
esac
# KDE only recommends much of what its settings, icons and home screen need, and
# recommended packages are left out: scaling is in kscreen, for one
case $family:$desktop in
deb:plasma*)
	pk="$pk plasma-desktop kscreen plasma-nm powerdevil kde-config-gtk-style kde-config-screenlocker breeze-gtk-theme kinfocenter plasma-systemmonitor plasma-discover kio-extras kde-spectacle xdg-desktop-portal-kde ksystemstats fonts-hack fonts-noto-color-emoji"
	case $distro in
	debian-12|ubuntu-24) ;;	# Plasma 5
	*) pk="$pk qml6-module-org-kde-kirigamiaddons-formcard qml6-module-qt-labs-platform qml6-module-qtquick-localstorage qt6-svg-plugins kf6-breeze-icon-theme libkf6kcmutils-bin" ;;
	esac ;;
rpm:plasma*) pk="$pk plasma-desktop kscreen plasma-nm powerdevil kf6-kirigami-addons qt6-qtsvg breeze-icon-theme kde-gtk-config breeze-gtk kinfocenter plasma-systemmonitor plasma-discover kio-extras spectacle xdg-desktop-portal-kde ksystemstats" ;;
arch:plasma*) pk="$pk plasma-desktop kscreen plasma-nm powerdevil kirigami-addons qt6-svg breeze-icons kde-gtk-config breeze-gtk kinfocenter plasma-systemmonitor discover kio-extras spectacle xdg-desktop-portal-kde ksystemstats" ;;
suse:plasma*) pk="$pk plasma6-desktop kscreen6 plasma6-nm powerdevil6 kirigami-addons6 libQt6Svg6 kf6-breeze-icons kde-gtk-config6 kinfocenter6 plasma6-systemmonitor discover6 kio-extras spectacle xdg-desktop-portal-kde6 ksystemstats6" ;;
apk:plasma*) pk="$pk plasma-desktop kscreen plasma-nm powerdevil kirigami-addons qt6-qtsvg breeze-icons kde-gtk-config breeze-gtk kinfocenter plasma-systemmonitor discover kio-extras spectacle xdg-desktop-portal-kde ksystemstats" ;;
xbps:plasma*) pk="$pk kscreen powerdevil kirigami-addons qt6-svg breeze-icons kde-gtk-config breeze-gtk kinfocenter plasma-systemmonitor discover kio-extras spectacle xdg-desktop-portal-kde ksystemstats" ;;
esac
# What every desktop needs: Mesa's virgl and Venus drivers, sound, fonts, X programs
if [ -n "$pk" ]; then
	case $family in
	deb) pk="$pk libgl1-mesa-dri mesa-vulkan-drivers libegl1 libgles2 xwayland pipewire-pulse pipewire-alsa wireplumber fonts-noto-core dbus-user-session libpam-systemd xdg-desktop-portal wl-clipboard" ;;
	rpm) pk="$pk mesa-dri-drivers mesa-vulkan-drivers mesa-libEGL mesa-libGLES xorg-x11-server-Xwayland pipewire-pulseaudio pipewire-alsa wireplumber google-noto-sans-fonts dbus-daemon xdg-desktop-portal wl-clipboard" ;;
	arch) pk="$pk mesa vulkan-virtio xorg-xwayland pipewire-pulse pipewire-alsa wireplumber noto-fonts xdg-desktop-portal wl-clipboard" ;;
	suse) pk="$pk Mesa-dri Mesa-libEGL1 Mesa-libGLESv2-2 libvulkan_virtio xwayland pipewire-pulseaudio pipewire-alsa wireplumber google-noto-sans-fonts dbus-1-daemon xdg-desktop-portal wl-clipboard" ;;
	apk) pk="$pk mesa-dri-gallium mesa-egl mesa-gles mesa-vulkan-virtio xwayland pipewire pipewire-pulse pipewire-alsa wireplumber font-noto elogind polkit-elogind linux-pam xdg-desktop-portal wl-clipboard" ;;
	xbps) pk="$pk mesa-dri xorg-server-xwayland pipewire alsa-pipewire wireplumber noto-fonts-ttf elogind polkit xdg-desktop-portal wl-clipboard" ;;
	esac
	[ "$distro" != holo ] || pk=$(echo "$pk" | sed 's/ kscreen / /; s/ breeze-gtk / /; s/ spectacle / /; s/ wl-clipboard//')	# not there
	[ "$distro" != leap ] || pk=$(echo "$pk" | sed 's/libvulkan_virtio//')
	# Devuan is Debian without systemd
	[ "$distro" != devuan ] || pk=$(echo "$pk" | sed 's/dbus-user-session/dbus-x11/; s/libpam-systemd/libpam-elogind elogind polkitd/')
fi

