# Saltioid

Desktop Linux as an ordinary Android app: no root, no VNC. A real Linux kernel ([Chlorioid](https://github.com/Ezmanw/Chlorioid), User-Mode Linux for arm64) runs inside the app, with a whole distribution and a Wayland desktop on it. It can run a second Android the same way.

**v2 is still young.** It has been used on one phone and one tablet. What is marked *new* has been tested in an emulator and by automatic tests, but hardly on real devices.

## What it does

- Installs Debian, Ubuntu, Fedora, Arch, openSUSE, Alpine and more, each with Phosh, GNOME, KDE Plasma, Plasma Mobile, Xfce, Sway or just a terminal, as far as the distribution has them. You can have several systems, and add desktops to one later (*new*).
- Passes touch to Linux as real multi-touch, and 3D through virtio-gpu (virglrenderer on Mesa Zink) to the phone's Vulkan driver.
- Plays Linux' sound, and lends it the microphone if you allow it (*new*).
- Shares the clipboard and the battery's state with Linux (*new*).
- Fills the screen, turns with the phone, runs at up to 120 Hz (*new*), and tells Phosh where the camera is.
- Laptop mode: half open a folding phone and the lower half becomes a keyboard and touchpad.
- Turns a tablet with the app into the screen, with sound, touch, mouse and keyboard. See below.
- Shows Linux on a monitor. Not tested on real hardware yet.
- Settings for how much memory and how many processor cores Linux gets.
- Your files are in Android's Files app, under Saltioid: a folder for each system, running or not.

## A tablet as the screen

Encrypted H.265 or H.264 over Wi-Fi. The code is only needed once. Use the same version on both. From v2 on:

- Each picture leaves at once as datagrams with parity. A lost packet is mended from the others or asked for again, and does not hold up what follows, as it would in a TCP stream. If datagrams do not get through, TCP carries the video.
- The picture rate follows the tablet, up to 120 a second, and the bit rate and the number of pictures under way follow the network.
- The mouse pointer is drawn by the tablet itself, without the video's delay.
- The app says when the Wi-Fi is on the slow 2.4 GHz band.

## Android in Android

*New, experimental.* LineageOS 24 (Android 17) from [Kernarium's](https://github.com/imxieyi/Kernarium) Andarium project, downloaded from there (about 660 MB). It has apps and accounts of its own, optional root, and installs APKs and F-Droid from the app. Battery, clipboard, sensors, vibration, the hinge and files are passed on. Google services can be added as [microG](https://microg.org), apps from Google Play through Aurora Store. No 32-bit apps. The code comes from Sodioid. The kernel's own tests pass in an emulator; the whole image has not been tried there.

## Install

Android 12 or newer on arm64. Get the APK from [Releases](https://github.com/Ezmanw/Saltioid/releases), open it, and pick a system. The first install downloads the distribution, so use Wi-Fi.

Android may stop apps with many processes; the app says so when it applies and how to turn that off.

## Known problems

- Moving large windows can lag.
- Parts of Chromium's window can be green when Linux is shown on the phone itself. Not on a tablet.

## Build

Needs the Android SDK and NDK, `aarch64-linux-gnu-gcc`, `pahole` and the `engine` submodule, whose scripts build the kernels, Mesa and virglrenderer.

```sh
git submodule update --init
PRODUCT=desktop engine/kernel/build.sh && PRODUCT=android engine/kernel/build.sh
sh guest/build.sh && cp guest/out/initramfs.img app/src/main/assets/
sh native/build.sh "$PWD/engine"
./gradlew assembleRelease
```

`test/` boots the whole thing in QEMU without a phone.
