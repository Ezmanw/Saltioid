#!/bin/bash
# Starts the test VM in the background. usage: vm.sh <name> <host Image> <disk> <guest kernel arguments>
# Then: echo "ctl PING" > out/<name>.in ; read out/<name>.log ; the display is in out/<name>.ppm
cd "$(dirname "$0")"; n=$1 k=$2 d=$3; shift 3
rm -f out/$n.in; mkfifo out/$n.in; truncate -s 32M out/$n.ppm
(sleep infinity > out/$n.in & echo $! > out/$n.hold)
# The machine finds its disks last to first: the last one is /dev/vda
nohup qemu-system-aarch64 -M virt,gic-version=3 -cpu ${CPU:-cortex-a76} -accel tcg,thread=multi -smp ${CPUS:-4} -m ${MEM:-5G} \
	-nographic -no-reboot -kernel "$k" -initrd "${INITRD:-out/vm.img}" \
	-drive file=out/$n.ppm,format=raw,if=none,id=f,cache=writethrough -device virtio-blk-device,drive=f \
	-drive file="$d",format=raw,if=none,id=d,cache=unsafe -device virtio-blk-device,drive=d \
	-netdev user,id=n,net=10.0.9.0/24 -device virtio-net-device,netdev=n \
	-append "console=ttyAMA0 quiet rdinit=/init epoch=$(date +%s) -- $*" < out/$n.in > out/$n.log 2>&1 &
echo $! > out/$n.pid
# Installing: "answers.sh <name> distro=debian desktop=terminal ..." once the log says @@ READY
