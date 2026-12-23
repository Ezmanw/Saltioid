Desktop Linux as an ordinary Android app, without root. And now a second Android too.

**New in 2.0.2**

- Fixed: **Android 17 could not be installed** in 2.0. If you tried, add it again; there is nothing to download twice
- Fixed: an installation that failed went away without saying why
- **Google services** (microG) and **apps from Google Play** (Aurora Store) can be added to the Android in the app
- **Up to 165 Hz**, and a slider for the frame rate
- Frames wait less for the GPU, which should help with large windows
- Fixed: closing the app at the wrong moment could turn off keeping frames on the GPU for good

**New in 2.0**

- **Sound**, and the microphone if you allow it
- **A new look**: large buttons, animations, clearer choices, a Material 3 icon
- **Many more systems**: openSUSE, Alpine, Void, Devuan, Gentoo, newer and older Debian, Ubuntu and Fedora, AlmaLinux, Rocky, CentOS Stream, Oracle Linux and openEuler, besides Debian, Ubuntu, Kali, Fedora and Arch
- **Add another desktop** to a system you already have
- **Android 17 in the app** (LineageOS 24, experimental): Sodioid is now part of Saltioid. Own apps and accounts, optional root, installs APKs and F-Droid, 660 MB to download
- **Faster on the phone**: frames stay on the GPU
- **Clipboard and battery** are shared with Linux
- **KDE starts light**: its blur is off at first, which should help with large windows (KDE settings, Desktop Effects, turns it on)
- Fixed: Flatpak apps, and icons in newer GTK programs, could fail to start in some desktops, such as Xfce
- Tap the desktop with **four fingers** to open the keyboard

**A tablet as the screen**

- Video goes as datagrams with error correction: a lost packet no longer holds up everything after it
- Up to 120 pictures a second, and the quality follows the Wi-Fi
- The mouse pointer moves without the video's delay
- Sound comes out of the tablet
- After a short loss of Wi-Fi it connects again by itself
- It says when the Wi-Fi is on the slow 2.4 GHz band

**Install:** Android 12 or newer on arm64. Download the APK below and open it; it updates 1.x and keeps your systems. Use Wi-Fi for the first install. Phone and tablet need the same version.

**Please know:** most of what is new was tested in an emulator and by automatic tests, but not on real devices yet. That is true above all for Android in the app, whose whole image has not been run by us at all, and for the new tablet streaming.

**Known problems:** moving large windows can lag; parts of Chromium's window can be green when Linux is shown on the phone itself; monitors are untested on real hardware.
