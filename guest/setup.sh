#!/bin/sh
# Puts Saltioid's own files into the system at $1. Runs on every boot.
r=$1
mkdir -p "$r/usr/lib/saltioid" "$r/etc/pam.d"
install -m 755 /saltioid/agent /saltioid/session /saltioid/repair /saltioid/renderer /saltioid/desktop /saltioid/add /saltioid/clip /saltioid/packages.sh "$r/usr/lib/saltioid/"
# The driver for a GPU that is Linux' own; nothing uses it unless it is told to
if [ -e /dev/kgsl-3d0 ]; then
	mkdir -p "$r/usr/lib/saltioid/gpu"
	for f in /saltioid/gpu/*.xz; do
		to="$r/usr/lib/saltioid/gpu/$(basename "$f" .xz)"
		sum=$(sha256sum < "$f")
		[ -e "$to" ] && [ "$(cat "$to.of" 2>/dev/null)" = "$sum" ] && continue
		xz -dc "$f" > "$to.new" && chmod 755 "$to.new" && mv "$to.new" "$to" && echo "$sum" > "$to.of"
	done
fi
if [ -e "$r/usr/lib/systemd/systemd" ] || [ -e "$r/lib/systemd/systemd" ]; then
	mkdir -p "$r/etc/systemd/system/multi-user.target.wants" "$r/etc/systemd/network"
	install -m 644 /saltioid/saltioid.pam "$r/etc/pam.d/saltioid"
	install -m 644 /saltioid/saltioid-agent.service "$r/etc/systemd/system/"
	ln -sf ../saltioid-agent.service "$r/etc/systemd/system/multi-user.target.wants/"
	# openEuler's old network script waits for minutes to set up what is there already
	[ ! -e "$r/etc/rc.d/init.d/network" ] || ln -sf /dev/null "$r/etc/systemd/system/network.service"
	cat > "$r/etc/systemd/network/10-saltioid.network" <<N
[Match]
Name=eth0
[Network]
Address=10.0.2.15/24
Gateway=10.0.2.2
DNS=10.0.2.3
N
else
	# systemd fills an empty one by itself, D-Bus does not
	[ -s "$r/etc/machine-id" ] || { od -An -N16 -tx1 /dev/urandom | tr -d ' \n'; echo; } > "$r/etc/machine-id"
	# The kernel keeps the address that init gave it: nothing here may take it away
	[ ! -d "$r/etc/network" ] || printf 'auto lo\niface lo inet loopback\n' > "$r/etc/network/interfaces"
	if [ -e "$r/usr/lib/security/pam_elogind.so" ] || [ -e "$r/lib/security/pam_elogind.so" ] || ls "$r"/usr/lib/*/security/pam_elogind.so >/dev/null 2>&1; then
		sed 's/pam_systemd/pam_elogind/; /pam_loginuid/d' /saltioid/saltioid.pam > "$r/etc/pam.d/runuser"
	fi
	if [ -x "$r/sbin/openrc" ] || [ -x "$r/usr/sbin/openrc" ]; then
		sed -i 's/^rc_sys=.*/rc_sys=""/' "$r/etc/rc.conf"
		sed -i '/^tty[0-9]*:/d; /getty.*console/d' "$r/etc/inittab"
		cat > "$r/etc/init.d/saltioid-agent" <<'N'
#!/sbin/openrc-run
description="Saltioid agent (login screen and terminal in the app)"
command=/usr/lib/saltioid/agent
command_background=true
pidfile=/run/saltioid-agent.pid
depend() { after dbus elogind; }
N
		chmod 755 "$r/etc/init.d/saltioid-agent"
		rm -f "$r/etc/runlevels/default/networking" "$r/etc/runlevels/boot/networking"
		put() { [ ! -e "$r/etc/init.d/$2" ] || { mkdir -p "$r/etc/runlevels/$1"; ln -sf "/etc/init.d/$2" "$r/etc/runlevels/$1/$2"; }; }
		for s in devfs cgroups udev udev-trigger; do put sysinit $s; done
		for s in hostname sysctl; do put boot $s; done
		for s in dbus elogind polkit saltioid-agent; do put default $s; done
	elif [ -d "$r/etc/runit" ]; then
		mkdir -p "$r/etc/sv/saltioid-agent"
		printf '#!/bin/sh\nexec /usr/lib/saltioid/agent\n' > "$r/etc/sv/saltioid-agent/run"
		chmod 755 "$r/etc/sv/saltioid-agent/run"
		d=$r/etc/runit/runsvdir/default
		rm -f "$d"/dhc* "$d"/agetty-*
		for s in udevd dbus elogind polkitd saltioid-agent; do [ ! -d "$r/etc/sv/$s" ] || ln -sfn "/etc/sv/$s" "$d/$s"; done
	elif [ -e "$r/etc/inittab" ]; then
		grep -q saltioid "$r/etc/inittab" || echo 'sa:2345:respawn:/usr/lib/saltioid/agent' >> "$r/etc/inittab"
		sed -i '/getty/d' "$r/etc/inittab"
	fi
fi
sh /saltioid/plasma "$r"
# Linux at full volume, not at WirePlumber's 40 %: the phone has a volume of its own
mkdir -p "$r/etc/wireplumber/wireplumber.conf.d"
cat > "$r/etc/wireplumber/wireplumber.conf.d/10-saltioid.conf" <<N
wireplumber.settings = {
  device.routes.default-sink-volume = 1.0
}
N
