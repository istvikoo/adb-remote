# ADB Remote

A desktop and Android remote for Android TV boxes, projectors and other Android devices. It can also show the device screen live and control it with low latency using an embedded [scrcpy](https://github.com/Genymobile/scrcpy) server.

Built with Tauri 2 (Rust) and SvelteKit (TypeScript).

## Features

- Connect to a device by IP address (ADB over network, port 5555 by default); recent addresses are remembered
- Remote buttons: D-pad, OK, Back, Home, Menu, volume, mute, power, media controls, Delete, Enter, Settings
- PC keyboard control: arrows, Enter = OK, Esc = Back, Space = play/pause, +/− volume, Backspace = delete
- Text input
- Live screen view (H.264 via scrcpy, decoded with WebCodecs), with click/drag as touch and mouse wheel as scroll
- Three screen quality presets (size, bitrate, frame rate)
- Apps: list installed apps, open or force-stop them, pin favorites as buttons on the remote, and install APKs (pick files or drop them onto the window)
- ADB console: run shell commands on the device, with history and saved commands (a command is stopped after 15 seconds)
- Tools: device details (model, Android version, IP, resolution, storage), sleep, wake, reboot, and opening a link on the device

## Control modes

Enter the TV’s IPv4 address and choose a mode. Saved devices remember the choice by IP. Select a different mode before tapping a saved address to override it.

- **Auto** tries Remote v2 first and falls back to classic ADB if unavailable. After a dropped connection it tries Remote v2 once more before falling back.
- **Android TV Remote v2** uses Android TV Remote Service over TLS (TCP 6467 for pairing and 6466 for control). Enter the six hexadecimal characters displayed on the TV. The app remembers the TV key. If the TV is reset, re-enter its IP and select **Pair again**. Keys and text work without debugging. Text requires a compatible focused input field.
- **ADB (classic)** keeps the original control path. With Remote v2 active, choose **Connect ADB for screen & tools** to add screen mirroring, app management and shell access.

In classic mode, while the screen view is on, key presses go through the scrcpy control channel as real press and release events (so holding a button works like on a hardware remote) and are near-instant, and non-Latin text is typed via the device clipboard. With the screen view off, keys are sent with `input keyevent` over a persistent shell, which is slower on weak devices and limited to ASCII text.

## Updates

ADB Remote checks GitHub Releases at startup. Expand the device menu and select **Check for updates** to retry manually. When a newer stable version is available, select **Open release** to download the installer in your browser. Installation is manual.

## Requirements for ADB features

- macOS 13.3 or later (Apple Silicon or Intel), or Windows 10/11 (x64)
- On macOS: `adb` installed on the computer, for example `brew install android-platform-tools`. The Windows installer includes `adb`.
- On the device: Developer options → network (ADB) debugging enabled. Confirm the "Allow debugging" prompt on first connection.

Pairing-code wireless debugging (Android 11+ phones) is not supported yet; the device must accept classic ADB connections on a TCP port.

## Install (macOS)

Download the `.dmg` from the [Releases](https://github.com/istvikoo/adb-remote/releases) page and drag the app to Applications.

The app is not signed with an Apple Developer ID, so macOS will refuse to open it on first launch. Either right-click the app and choose Open, or run:

```bash
xattr -dr com.apple.quarantine "/Applications/ADB Remote.app"
```

## Install (Windows)

Download the `-setup.exe` installer from the [Releases](https://github.com/istvikoo/adb-remote/releases) page. `adb` is included, nothing else needs to be installed.

The installer is not code-signed, so Windows SmartScreen shows a warning: choose "More info", then "Run anyway".

## Development

```bash
npm install
npm run tauri dev
```

Tests:

```bash
npm run check
node --test tests/tv.mjs
cd src-tauri && cargo test
```

Build a release bundle:

```bash
npm run tauri build
```

## Notes

- DRM-protected apps (Netflix and similar) show a black picture in the screen view. This is an Android restriction.
- Starting the screen view wakes the device.
- Several copies of the app can be open at the same time on Windows; close extra windows to avoid sending keys twice.

## License

MIT, see [LICENSE](LICENSE). The bundled scrcpy server keeps its own license, described below.

## Third-party software

This repository includes the prebuilt `scrcpy-server` v5.0.1 binary (`src-tauri/resources/scrcpy-server`) from [Genymobile/scrcpy](https://github.com/Genymobile/scrcpy), licensed under the Apache License 2.0. It is pushed to the device at runtime to provide screen mirroring and input injection.

The Windows installer additionally includes `adb.exe` and its libraries from the Android SDK Platform-Tools by Google, downloaded unmodified at build time; their notices are installed alongside as `platform-tools/NOTICE.txt`.
