### Which file to download

| For | File |
|---|---|
| **Windows** | `.msi` or `.exe`, one of them: both install the same app, which then updates itself. Start it from the desktop icon; `YapYap-portable-Windows.zip` runs without installing |
| **Linux** | `yapyap-….x86_64.rpm` for Fedora; `YapYap-portable-Linux.zip` for other systems |
| **macOS** | `…-macOS-x64.dmg`, for Intel Macs only |
| **Android 12 or newer** | `…-play-arm64-v8a.apk` for most phones, `…-foss-arm64-v8a.apk` for a phone without Google services. Either then updates itself |
| **Relay**, an always-on device without a screen | `yapyap-relay…`: `.deb` for Debian 12 or newer, `.rpm` for Fedora; `amd64`/`x86_64` for a PC, `arm64`/`aarch64` for a Raspberry Pi |

- **play or foss:** the same app. `play` is woken for new messages through Google's push service or a UnifiedPush app such as ntfy; `foss` has no Google code and uses UnifiedPush only. Neither is on Google Play.
- **Other APKs:** `x86_64` is for emulators and x86 Chromebooks, `universal` runs on either processor but is larger.

