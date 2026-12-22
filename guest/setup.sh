#!/bin/sh
# Puts Saltioid's own files into the system at $1. Runs on every boot.
r=$1
mkdir -p "$r/usr/lib/saltioid" "$r/etc/systemd/system/multi-user.target.wants" \
	"$r/etc/systemd/network" "$r/etc/pam.d"
install -m 755 /saltioid/agent /saltioid/session /saltioid/repair "$r/usr/lib/saltioid/"
install -m 644 /saltioid/saltioid.pam "$r/etc/pam.d/saltioid"
install -m 644 /saltioid/saltioid-agent.service "$r/etc/systemd/system/"
ln -sf ../saltioid-agent.service "$r/etc/systemd/system/multi-user.target.wants/"
cat > "$r/etc/systemd/network/10-saltioid.network" <<N
[Match]
Name=eth0
[Network]
Address=10.0.2.15/24
Gateway=10.0.2.2
DNS=10.0.2.3
N
