# IpaBox

[English](README.md) | [简体中文](README.zh-CN.md)

> **Latest Release**: [`v0.33.0`](https://github.com/wkbin/IpaBox/releases/latest) · **QQ Group**: `1078522768` · **License**: `GPL-3.0-or-later`

**IpaBox** is an app-centric iOS / iPadOS `.ipa` container for Android (`arm64-v8a`) that lets you import, manage, and launch decrypted iOS apps directly from a Material You (Material 3) launcher or Android Home Screen shortcuts.

## Features

- **Direct Launch, Smart Back & Fast Lite Mode**: Launch iOS/iPadOS apps directly from IpaBox or Home Screen shortcuts with separate Android Recents cards, recents swipe-to-kill sync, floating quick-switcher controls, 9-step Smart Android Back gesture bridging, and optional **Fast Lite Mode** (`ipa-board` lightweight ~36-daemon host + native Android permission dialogs, automatically falling back to full `SpringBoard` when Tweaks, CarPlay, or iPadOS is active).
- **iPhone & iPadOS Dual-Container & Device Spoofing**: Run separate iPhone and iPadOS containers; simulate iPhone/iPad device models (with `sysctl`, DeviceTree `/product`, and `MobileGestalt` cache sync) and customize device serial/identity.
- **Streamed 1.5 GB Firmware & IPA Repo Store**: Initialize iOS with ~`1.5 GB` streamed download (~`3.2 GB` free space via on-demand `Lazy Store`) or full online/local IPSW setup; import decrypted `.ipa` files, install via `itms-services://` OTA links, or browse built-in/custom IPA repositories with incremental single-app LaunchServices registration.
- **Toolbox, Tweaks & File Sharing**: Built-in Toolbox with Sileo & tweak injection management, virtual GPS location, container file manager, direct iOS Photos import, Android `DocumentsProvider` integration, and an optional read-only Android shared folder.
- **Material You Launcher & Per-App Controls**: Bottom-tab Material You UI with A–Z index, customizable grid/icon-only layout, app hiding, favorites, per-app display zoom and refresh rate cap, clean `.ipa` export, sandbox data inspection/cleanup, and complete uninstall.
- **Vulkan GPU Acceleration & Hardware Bridges**: Metal-to-Vulkan rendering with selectable GPU drivers (`Auto / Turnip / PanVK / System`), Turnip modes, shader precompilation, hardware video decode, Container Lite Mode, Safe Mode, cutout mask, plus Float32 audio, mic (echo cancellation), GPU/virtual camera, Bluetooth, torch, proxy sync, location, and RichTap/system haptics bridges.
- **Developer Debug Bridge**: Built-in Web Console (`http://127.0.0.1:8765`) and `ipabox-dev` CLI for installing apps and streaming logs from Mac/Linux/Windows.

## Requirements

- **CPU**: `arm64-v8a` with LSE `atomics`
- **Kernel**: Linux `5.13+` (or Android `5.10+` GKI)
- **RAM / Storage**: `8 GB+` RAM recommended; ~`3.2 GB` free storage for `1.5 GB` Streamed Setup (or ~`50 GB` online / ~`39 GB` local for full IPSW extraction)
- **Android 12+**: Disable the phantom process limit in Developer Options / ADB so container daemons stay alive
- **Apps**: Decrypted `.ipa` files only (FairPlay-encrypted App Store `.ipa` packages are not supported)
- **Coexistence**: Uses package ID `dev.ipabox.app` cleanly alongside `tiann/iDroid`, though only one container should run at a time

## Quick Start

1. Install the latest APK from [Releases](https://github.com/wkbin/IpaBox/releases/latest).
2. Complete the first-run Setup Wizard and runtime initialization.
3. Tap **Import IPA** (or **Install from URL / OTA**) to add a decrypted `.ipa`.
4. Tap an app to launch it, or pin it to your Android Home Screen.

## Developer Debugging

Enable **Developer Debug Bridge** in **Settings**, then run:

```bash
adb forward tcp:8765 tcp:8765
curl -fsSL http://127.0.0.1:8765/tools/ipabox-dev -o ~/.local/bin/ipabox-dev && chmod +x ~/.local/bin/ipabox-dev
ipabox-dev build-run --project MyApp.xcodeproj --scheme MyApp
ipabox-dev logs -f
```

## Community & Feedback

- **QQ Group**: `1078522768` (or tap **Settings → QQ Group** inside the app)
- **Bug Reports**: Open an issue on [GitHub Issues](https://github.com/wkbin/IpaBox/issues) with a diagnostic log ZIP exported from **Settings → Share logs**.

## Building from Source

- **Android JNI libs**: `ANDROID_NDK=/path/to/android-ndk-r29 bash scripts/build-native.sh`
- **Guest runtime dylibs & `IPABoard.app`**: `ANDROID_NDK=/path/to/android-ndk-r29 bash scripts/build-guest-opt.sh`
- **Release APK**: `powershell -ExecutionPolicy Bypass -File scripts/build-apk.ps1 -BuildType release`
- **Guest daemon (`arm64e`)**: `bash scripts/build-daemon.sh`

## License & Credits

Licensed under **GPL-3.0-or-later** ([`LICENSE`](LICENSE)).
- Built upon **[tiann/iDroid](https://github.com/tiann/iDroid)**, **[steelbrain/reims-vgpu](https://github.com/steelbrain/reims-vgpu)**, **[steelbrain/metal2vulkan](https://github.com/steelbrain/metal2vulkan)**, and **Mesa Turnip / PanVK**.
- Special thanks and reference credit to **[Ma7moud3ly/IpaEngine](https://github.com/Ma7moud3ly/IpaEngine)** for its pioneering implementations of on-demand streamed firmware (`Lazy Store`), the lightweight `ipa-board` single-app scene host, Android back-gesture bridging, incremental LaunchServices registration, and guest runtime slimming.
