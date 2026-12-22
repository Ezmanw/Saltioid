# Saltioid

Desktop Linux as an ordinary Android app: no root, no VNC. A real Linux kernel ([Chlorioid](https://github.com/Ezmanw/Chlorioid), User-Mode Linux for arm64) runs inside the app, with the distribution's own systemd and a Wayland desktop on it.

**v1 is a proof of concept.** It works, it is rough, and it has been used on one phone and one tablet.

## What it does

- Installs Debian, Ubuntu, Kali, Fedora or Arch with Phosh, GNOME, KDE Plasma, Plasma Mobile, Xfce or Sway, or just a terminal. You can have several systems.
- Passes touch to Linux as real multi-touch, and 3D through virtio-gpu (virglrenderer on Mesa Zink) to the phone's Vulkan driver.
- Fills the screen, turns with the phone, and tells Phosh where the camera is.
- Laptop mode: half open a folding phone and the lower half becomes a keyboard and touchpad.
- Turns a tablet with the app into the screen: encrypted H.265 or H.264 over Wi-Fi, with touch, mouse and keyboard going back. The code is only needed once. Use the same version on both.
- Shows Linux on a monitor. Not tested on real hardware yet.
- Mice and keyboards work as such, with Linux' own pointer.
- Settings for how much memory and how many processor cores Linux gets.
- Your Linux files are in Android's Files app, under Saltioid: a folder for each system, running or not.

## Install

Android 12 or newer on arm64. Get the APK from [Releases](https://github.com/Ezmanw/Saltioid/releases), open it, and pick a system. The first install downloads the distribution, so use Wi-Fi.

Android may stop apps with many processes; the app says so when it applies and how to turn that off.

## Known problems

- It can be laggy. Each finished frame is copied once from the GPU through memory.
- Parts of Chromium's window can be green when Linux is shown on the phone itself. Not on a tablet.
- No sound. The battery shows as unknown.

## Build

Needs the Android SDK and NDK, `aarch64-linux-gnu-gcc` and the `engine` submodule, whose scripts build the kernel, Mesa and virglrenderer.

```sh
git submodule update --init
sh guest/build.sh && cp guest/out/initramfs.img app/src/main/assets/
sh native/build.sh "$PWD/engine"
./gradlew assembleRelease
```

`test/` boots the whole thing in QEMU without a phone.
