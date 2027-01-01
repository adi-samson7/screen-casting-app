<div align="center">

<img src="assets/nav-cast-logo.png" width="110" alt="Nav Cast logo">

# Nav Cast

**Cast your Windows PC to a Fire TV or Android TV, and your Android phone to your PC, over your own Wi-Fi.**
<br>Local network only. No cloud, no accounts, no subscription.

[![License: MIT](https://img.shields.io/badge/license-MIT-green.svg)](LICENSE)
![PC](https://img.shields.io/badge/PC-Windows-0078D6)
![TV](https://img.shields.io/badge/TV-Fire%20TV%20%7C%20Android%20TV-FF9900)
![Phone](https://img.shields.io/badge/Phone-Android%207%2B-3DDC84)
![WebRTC](https://img.shields.io/badge/WebRTC-H.264%20%2B%20Opus-333)

<img src="docs/screenshots/wide-layout.png" width="820" alt="Nav Cast PC app, maximized">

</div>

---

## Features

- **PC → TV mirroring** of the whole screen and system sound, H.264 encoded on the PC's GPU and decoded in hardware on the TV.
- **Mac app** (Intel Macs on macOS 10.15 Catalina and newer; an Apple Silicon build is prepared): the same app as on Windows, casting to TVs and computers and receiving from phones. A Mac shares its picture but not its sound.
- **Computer → computer mirroring**: Windows PC ↔ Mac ↔ Windows PC. Enter the code from the other computer's **Receive** tab in the **Cast** tab; the app finds that computer on the network.
- **Phone → PC mirroring** of the phone's screen and sound, shown in the PC app's **Receive** tab. The sound plays on the PC by default; switch to the phone or both at any time.
- **Phone → TV mirroring** straight to the TV app, no PC needed: the TV pairs with the phone itself. The stream is kept within what the TV can decode and at a steady frame rate even on a still screen. The sound plays on the TV by default.
- **Browser mode**: cast to any device with a web browser (another PC, a tablet), no app needed.
- **Automatic discovery and 6-digit pairing**: the TV lists PCs and the phone lists PCs and TVs by name; nothing connects without the code. A running cast can't be taken over: another device gets "…is already showing a cast" until the cast is stopped on either end.
- **Quality presets** on the PC and the phone: **Smooth** 720p, **Balanced** 1080p, **Sharp** 1080p rising to 2K when the network allows and both ends can show it (the PC also has **Fast motion**, 1080p60). On a slow network the picture gets softer for a moment instead of stuttering, and after a short Wi-Fi stall it is back to full quality within seconds. **Always smooth** keeps the picture responsive on a still screen.
- **Sound control** for the TV (and its Bluetooth speaker) and the PC, each switched on its own so both can play. When casting to a TV, the sound plays on the TV only by default. Optional **live stream info** (resolution, fps, bitrate), switched from the phone, the PC or the TV remote (OK), and the other switches follow. While the PC casts, a still mouse pointer hides after 3 s, on the PC and on the TV (**Hide idle mouse pointer**, Windows). On the PC the mouse pointer also hides over a received picture when it's still, and **Smooth playback** in the Receive tab plays about a second behind so short Wi-Fi pauses don't freeze videos.
- **Liquid-glass interface** on all three apps; the PC app switches to a two-column layout when maximized (**F11** for full screen).
- **Windows installer** with shortcuts and an uninstaller; a zipped app for the Mac.

## How it works

```mermaid
flowchart LR
  A["PC / Mac app<br/>screen + sound capture,<br/>H.264 / Opus encoding"] -- "WebRTC over Wi-Fi" --> B["TV app<br/>hardware decoding"]
  A -- "WebRTC over Wi-Fi" --> A
  C["Phone app<br/>screen + sound capture"] -- "WebRTC over Wi-Fi" --> A
  C -- "WebRTC over Wi-Fi" --> B
```

A small server inside the PC / Mac app (or, for phone → TV, inside the TV app) only **pairs** devices with the 6-digit code and announces them on the network.
Video and sound travel **directly** between devices over your Wi-Fi, never through a server or the internet.

## Requirements

| | PC / Mac | TV | Phone |
|---|---|---|---|
| **Device** | Windows 10 / 11, or an Intel Mac with macOS 10.15+ | Fire TV (any model) or Android TV / Google TV (Android 5.1+) | Android 7+ (Android 10+ for sound) |
| **To build** | [Node.js](https://nodejs.org) LTS, Python 3 for the Mac zip | [Android Studio](https://developer.android.com/studio) | Android Studio |

All devices must be on the same Wi-Fi. This repository holds source code only; build the `.exe` and `.apk` files with the steps below.

## Getting started

### 1. PC app

```powershell
git clone https://github.com/adi-samson7/screen-casting-app.git
cd screen-casting-app
npm install
npm run app          # run from source
npm run installer    # or build the setup wizard: installer\Nav-Cast-Setup-<version>.exe
```

`npm run pack` builds a portable version in `dist\NavCast-win32-x64\`. The installer asks for administrator permission and lets Nav Cast through Windows Firewall on **private** (home) networks; if your Wi-Fi is marked **Public**, set it to **Private** (**Settings → Network & Internet → Wi-Fi →** your network). The portable version asks on first start instead: allow it on private networks. The installer is not code-signed, so Windows may ask you to confirm (**More info → Run anyway**).

**Mac app.** `npm run pack:mac-legacy` builds the Intel app (`release\Nav-Cast-Mac-Intel.zip`, Electron 32: the last version that runs on macOS 10.15). `npm run pack:mac-arm64` builds the Apple Silicon one (`release\Nav-Cast-Mac-AppleSilicon.zip`, current Electron). Both build on Windows. The app is not signed by Apple, so on the Mac:

1. Unzip it and drag **Nav Cast** into **Applications**.
2. In **Terminal**, once: `xattr -cr "/Applications/Nav Cast.app" && codesign --force --deep --sign - "/Applications/Nav Cast.app"` (removes the download block and signs the app for this Mac; Apple Silicon Macs need the signing to run it at all).
3. Open Nav Cast. On the first cast, allow it in **System Preferences → Security & Privacy → Privacy → Screen Recording**, then quit (Cmd+Q) and open it again.

### 2. TV app

Build the APK (first build takes a few minutes):

```powershell
cd android
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
.\gradlew.bat :tv:assembleRelease     # → android\tv\build\outputs\apk\release\tv-release.apk
```

Install it on the TV over Wi-Fi:

1. On the TV, turn on **Settings → My Fire TV → Developer options → ADB debugging**. (No Developer options? Open **About** and press Select 7 times on the device name.)
2. Note the TV's IP address under **About → Network**.
3. On the PC:
   ```powershell
   cd $env:LOCALAPPDATA\Android\Sdk\platform-tools
   .\adb.exe connect <TV-IP>:5555        # accept "Allow USB debugging?" on the TV
   .\adb.exe install -r "C:\path\to\tv-release.apk"
   ```
4. Open **Nav Cast** from **Apps & Channels** on the TV.

### 3. Phone app

```powershell
cd android
.\gradlew.bat :phone:assembleRelease  # → android\phone\build\outputs\apk\release\phone-release.apk
```

Copy the APK to the phone, open it and allow **Install unknown apps**.

## Usage

**PC → TV**
1. On the TV, open Nav Cast and pick your PC. The TV shows a 6-digit code.
2. In the PC app's **Cast** tab, enter the code, choose a quality and press **Start casting**. The Mac app works the same way.

**PC ↔ Mac** (either way)
1. On the computer that should show the picture, open the **Receive** tab. It shows a 6-digit code.
2. On the other computer, enter that code in the **Cast** tab and press **Start casting**.

**Phone → PC**
1. In the PC app, open the **Receive** tab. It shows a 6-digit code.
2. On the phone, open Nav Cast, pick the PC, enter the code and press **Start casting**.
3. Stop from the phone, its notification, or **Stop casting** in the Receive tab.

**Phone → TV** (no PC needed)
1. On the TV, open Nav Cast and choose **Phone**. The TV shows a 6-digit code.
2. On the phone, open Nav Cast, pick the TV, enter the code and press **Start casting**.
3. Stop from the phone, its notification, or with **Back** on the TV remote.

**Browser mode:** in the **Browser mode** tab, copy the recommended address, open it in a browser on the other device, then enter the code it shows in the **Cast** tab.

## Project structure

```
electron/main.js     PC / Mac app shell: window, GPU flags, screen and sound capture
server.js            Web server, WebSocket signaling, discovery beacon, finding other Nav Cast computers
scripts/             Zips the Mac app on Windows (keeps its links and executable flags)
public/              PC interface (sender.html) and browser receiver (receiver.html)
android/core/        Shared Android code: glass UI, PC discovery, WebRTC helpers
android/tv/          TV receiver app
android/phone/       Phone sender app
```

**Tech stack:** Electron, Node.js (`ws`), WebRTC (H.264 + Opus), Kotlin with `stream-webrtc-android`, MediaCodec and MediaProjection, electron-builder (NSIS), Gradle.

## Troubleshooting

| Problem | Fix |
|---|---|
| TV or phone can't find the PC or TV | Same Wi-Fi on both (guest networks often block devices); Wi-Fi marked **Private** on Windows, and Nav Cast allowed in Windows Firewall (the installer adds this; on a Mac: **System Preferences → Security & Privacy → Firewall**); or use **Connect by address** on the TV. |
| Mac casts a black screen or only the desktop background | Allow Nav Cast under **Screen Recording** (see the Mac steps above), then quit and reopen it. |
| "Nav Cast is damaged and can't be opened" on the Mac | Run the Terminal command from the Mac steps above. |
| The picture on a Mac freezes for a second every few minutes | macOS pauses its Wi-Fi for background scans (measured: about 1 s every 2 minutes). Turn on **Smooth playback** in the Receive tab; turning off Location Services while casting may also help. |
| `adb` can't connect | Check ADB debugging is on and the TV's IP is current; accept the prompt on the TV. |
| Choppy picture | Choose **Smooth** quality and use 5 GHz Wi-Fi if possible. A Wi-Fi extender between the router and the TV cuts the speed a lot: connect the TV (or the phone) to the main router if you can. |
| No sound from some phone apps | Streaming apps and some games block sound capture on Android. |
| Old logo on the Fire TV home screen | Install TV app v0.15 or newer (it uses new image names, so the home screen loads the new logo). If a tile still shows the old one, restart the Fire TV once: **Settings → My Fire TV → Restart**. |

## Limitations

- Built for a **trusted home network**: the pairing code is not strong authentication and signaling is not encrypted.
- One sender to one receiver at a time; primary PC screen only; phone sound is mono.
- A Mac can't share its own sound (macOS has no way to capture it without extra software). To cast a Mac to an Apple TV or AirPlay TV, use macOS's own **Screen Mirroring** (AirPlay).
- DRM-protected video (Netflix and similar) appears black.
- The installer and APKs are not code-signed.

## License

[MIT](LICENSE) © 2026 Aditya Samson
