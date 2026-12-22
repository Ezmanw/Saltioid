#!/bin/sh
# Test VM image with EXTRA_CA inside, and the clean initramfs back in the app's assets
cd "$(dirname "$0")/.." && sh guest/build.sh >/dev/null && sh test/build-vm.sh "${1:-../Chlorioid}"
EXTRA_CA= sh guest/build.sh >/dev/null && cp guest/out/initramfs.img app/src/main/assets/
