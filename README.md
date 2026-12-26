# PhoneDock

Mirror and control your Android phone from a Windows PC over Wi-Fi or a hotspot. PhoneDock is designed for Windows 11 laptops and desktops paired with Android phones or tablets, using a QR code to connect.

## Features

- Wireless screen mirroring over the local network, targeting up to 60 FPS with adaptive quality.
- Live mouse control for taps, long presses, swipes and scrolling, plus Windows keyboard input.
- Borderless window with right-edge docking and automatic portrait/landscape adjustment.
- Back, Home, Recents and phone Lock controls.
- Bidirectional text clipboard sharing, including Ctrl+C and Ctrl+V.
- Phone screen dimming and blackout modes with automatic restoration after disconnection.
- QR-based pairing with a fresh connection token per session.
- Standalone Windows EXE and Android APK for simple installation.

## Download

Open this repository's **Releases** page and download both files from the latest release.

| File | Install on |
| --- | --- |
| `PhoneDock.exe` | Windows PC |
| `PhoneDock.apk` | Android phone or tablet |

The Windows EXE includes Python and its dependencies.

## System requirements

| | Minimum for basic use | Recommended for smoother mirroring |
| --- | --- | --- |
| Windows | Windows 11 x64, compatible dual-core Intel/AMD processor, 4 GB RAM, about 250 MB free space | Quad-core Core i3/i5 or Ryzen 3/5, 8 GB RAM or more |
| Android | Android 13 (API 33) or newer, Google Play services, camera for QR scanning, quad-core processor, 3 GB RAM and about 100 MB free space | A modern mid-range phone with a Snapdragon, Dimensity, Exynos or Tensor processor and 6 GB RAM or more |
| Network | Same local Wi-Fi network or phone/PC hotspot | Strong 5 GHz Wi-Fi, or a PC connected to the same router via Ethernet |
| Graphics | Integrated graphics suitable for Windows 11 | Integrated or dedicated graphics |

CPU, memory and available storage figures are practical estimates for PhoneDock. The PC must also meet Microsoft's [Windows 11 requirements](https://learn.microsoft.com/en-us/windows/whats-new/windows-11-requirements).

Compatible device types include Intel/AMD x64 laptops, desktops and mini PCs, as well as Android 13+ smartphones and tablets from Samsung Galaxy, Google Pixel, Motorola, OnePlus, Xiaomi/Redmi and realme with Google Play services. Entry-level Snapdragon 4/6-series, MediaTek Helio/Dimensity or equivalent devices may be suitable for basic use. ARM64 Android phones are the primary target. Other Android architectures and Windows on ARM via x64 emulation remain unverified.

PhoneDock uses CPU-based JPEG encoding and decoding, with adaptive quality and resolution targeting up to 60 FPS. Actual speed varies with the phone's processing power and network. Windows rendering was tested on a Core i5-11320H with 16 GB RAM. The lower-end hardware estimates and broad phone compatibility still need device testing.

## Connect your phone

1. Connect your phone and PC to the same Wi-Fi network or hotspot.
2. Open `PhoneDock.exe` on Windows. Allow local network access if Windows Firewall prompts you.
3. Install `PhoneDock.apk` on your phone. Open it and enable **PhoneDock** in Accessibility settings to use remote controls.
4. Tap **Scan to connect**, scan the QR code displayed on the PC and approve screen sharing.

If accessibility is unavailable for the sideloaded APK, open **Android Settings → Apps → PhoneDock → More → Allow restricted settings**, then enable the accessibility service. [Android help](https://support.google.com/android/answer/12623953)

The QR scanner may need an initial component download through Google Play services.

## Controls

| Windows control | Action |
| --- | --- |
| Left click, hold and drag | Tap, long press or swipe |
| Mouse wheel / right click | Scroll / Back |
| Keyboard | Type and navigate |
| Dock / Lock | Dock window to the right edge / lock phone |
| ◐ | Dim phone (right-click for privacy options) |
| 📋 | Send Windows clipboard (right-click to get phone clipboard or change auto-sync) |
| Ctrl+C / Ctrl+V | Copy from or paste into the phone |

You can also send the phone clipboard from the Android app or its notification.

## Good to know

- Android protects secure password screens and may hide notification contents during screen sharing. Locking or sleeping the phone ends the session. Android 15's **Disable screen share protections** developer option controls supported notification redaction behavior.
- Privacy mode lowers phone brightness while preserving the mirror. A solid black overlay also covers the mirror. Privacy mode restores automatically when the connection ends or expires.
- Android restricts background clipboard reads, so phone-to-PC transfers may briefly open a transfer window.
- Screen and clipboard data travel without encryption on the local network. Use a trusted network.

## Developers

See [BUILD.md](BUILD.md) for source builds and packaging instructions.
