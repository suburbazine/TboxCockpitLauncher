# TboxCockpitLauncher

An open-source, fully rebrandable Android 14/15 automotive cockpit launcher, floating HUD, and optional Carlinkit Tbox native performance suite.

Originally built for Android AI Boxes (Carlinkit Tbox Ultra / SM6350 / Snapdragon head-unit boxes running Android 14/15 over OEM wired CarPlay), **TboxCockpitLauncher** replaces sluggish stock Tbox launchers with a high-contrast glare-ready cockpit HUD that any driver can brand for their own vehicle in seconds—complete with custom startup videos, animated GIF/WebP logos, or static splashes.

---

## Highlights

### 1. Fully Brandable for Any Vehicle (No Recompile Needed)
Open **Cfg → Branding & Startup Media** (or tap the brand header on the Home screen) to customize everything live on your car display:
- **Vehicle / Brand Name** (updates Home header, Gesture Shade, Split Menu, Apps Switcher, AV Sync Calibrator, Quick Curtain, and notification)
- **Cockpit Subtitle** (e.g., `COCKPIT • HUD`, `EA888 • HUD`, `S58 • HUD`, `SIM2K-260 • HUD`)
- **OEM Car Return Button Label** (e.g., `OEM`, `BMW`, `Kia`, `Honda`, `Audi`, `VW`)
- **Theme Accent Color**: 8 automotive color swatches (`Crimson`, `M-Blue`, `Racing Green`, `Amber Gold`, `Electric Cyan`, `Track Orange`, `Ultraviolet`, `Titanium`) plus custom `#RRGGBB` hex input with automatic WCAG text-contrast adaptation

### 2. Custom Startup Media Selection (Direct-Boot Ready)
Choose from four startup modes right inside **Branding & Startup Media**:
- **Custom File** — select any **video** (`.mp4`, `.mkv`, `.webm`, `.mov`, `.3gp`), **animated image** (`.gif`, `.webp`), or **static emblem/wallpaper** (`.png`, `.jpg`, `.jpeg`, `.webp`, `.bmp`) using either Android's System Picker or the built-in touch-friendly **`/sdcard` Media Browser** (scans `/sdcard/BootMedia`, `Download`, `Movies`, `Pictures`, `DCIM`, and `/sdcard`).
  - Selected files are copied atomically into Android's **Device-Encrypted (DE) storage**, so your startup animation plays immediately on cold boot (`LOCKED_BOOT_COMPLETED`) before `/sdcard` unlocks and never loses URI permissions across reboots.
  - Supports **Fill (Crop)** or **Fit (Letterbox)** scaling, optional startup video audio (automatically muted if music is already playing), configurable hold duration for images/GIFs, and a **one-tap Preview** button.
- **Branded Splash** *(default)* — high-contrast OLED startup splash using your custom Brand Name, Subtitle, and Accent Color.
- **Built-in Video** — automatically enabled if you bundle a video via `build.ps1 -BootMedia`.
- **Off** — skip the startup curtain completely.

### 3. Automotive Cockpit & Driving Ergonomics
- **Movable Floating Clock / Back / Menu Pill** — renders above the system status bar (via Accessibility overlay) with `◀ Back`, `☰ App Rail`, audio health indicator dot, and 12h/24h clock; drag anywhere on screen and persist position.
- **Collapsible Driver-Side Quick-Switch Rail** — 1-tap app launching, long-press adjacent launch, and programmable `SPLIT`, `HOME`, and `MENU` buttons.
- **Programmable Dual-Pane Split Screen & 3 Quick Presets** — 1-tap split-screen launching via Carlinkit's native `split.two.screen` host, hidden behind a clean transition curtain so the stock launcher never flashes.
- **Fullscreen Gesture Shade & Task Switcher** — swipe down from the top edge (or long-press the clock pill) for media transport, Hi-Fi audio reset, Wireless ADB toggle, AV Sync Calibrator, RaceBox GPS sheet, Tbox Settings, and OEM return.
- **Audio Guard** — detects leaked `MODE_IN_COMMUNICATION` / SCO voice mode after microphone sessions and restores clean 48 kHz Hi-Fi stereo (`MODE_NORMAL`).
- **RaceBox 25 Hz BLE → System GPS Bridge** — auto-connects to RaceBox Mini / Mini S / Micro over BLE, syncs native 25 Hz fixes into Android `gps` + `fused` mock providers with seamless zero-flap fallback to internal GNSS, and shows a live color-coded status-bar health dot next to Wi-Fi.
- **Interactive 60 Hz AV Sync Calibrator** — sample-accurate `AudioTrack.getTimestamp()` visual pendulum + click metronome for tuning CarPlay/head-unit audio latency live (`native/stinger_audio_hq`).
- **JSON Config Sync** — all settings mirror to `/sdcard/cockpit_launcher.json` (or existing `/sdcard/stinger_launcher.json` for seamless upgrades) for instant ADB backup or editing.

---

## Optional Rooted Carlinkit Tbox Native Modules (`native/`)

For rooted Android 15 Carlinkit Tbox units (using `/system` OverlayFS while leaving `/vendor` read-only untouched):

| Directory | Purpose |
| --- | --- |
| [`native/stinger_alt_audio/`](native/stinger_alt_audio/README.md) | **Dual-Channel CarPlay `AltAudio` (`streamType=101`)**: routes `USAGE_ASSISTANCE_NAVIGATION_GUIDANCE` alerts onto the OEM head unit's independent Navigation volume channel alongside 48 kHz lossless Media (`mainAudio`) with zero `AudioRecord` voice-channel hijack. |
| `native/stinger_audio_hq/` | 48 kHz Hi-Fi audio policy overrides, real-time HAL presentation-latency offset proxy (`stinger_audio_avsync.so`), and surgical WebRTC AEC/AGC echo patcher (`patch_sdsdk816_aec.py`). |
| `native/stinger_touchfix/` | AArch64 touchscreen smoothing / jitter & false-lift filter daemon for OEM capacitive touchscreens bridged over CarPlay. |
| `native/stinger_bootguard/` | Early-boot failsafe counter (`00_stinger_bootguard.rc`): automatically enters safe mode (`/dev/.stinger_safe_mode`) after repeated failed boots so native bind mounts can never soft-brick a Tbox. |
| [`native/stinger_console_off/`](native/stinger_console_off/README.md) | Stops Carlinkit's forced `/dev/ttyMSM0` shell before `system_server` starts to eliminate Android 15's *"Serial console enabled — Performance is impacted"* notification. |
| `native/stinger_wifi_prio/` | Optional home Wi-Fi priority steering script (configure SSID via `setprop persist.stinger.home_wifi_ssid "YourSSID"` — zero hardcoded credentials). |

---

## Building the APK

### Prerequisites
- Windows PowerShell 5.1+ (or PowerShell 7+)
- JDK 17+ (`JAVA_HOME` or `javac` on `PATH`)
- Android SDK with `platforms/android-35` (or API 34+) and `build-tools` (`ANDROID_HOME` or `%LOCALAPPDATA%\Android\Sdk`)

### Standard Build
```powershell
.\build.ps1
```
Outputs a zipaligned, v3-signed APK at `build\TboxCockpitLauncher.apk`.

### One-Command Build-Time Rebranding (Optional)
Want to customize the Android system app name, launcher icon, or bundle a default boot video right into the APK without modifying tracked source files?
```powershell
.\build.ps1 `
    -AppName "Golf R HUD" `
    -BootMedia "C:\path\to\golf_r_intro.mp4" `
    -AppIcon "C:\path\to\vw_r_badge.png" `
    -ApkName "GolfR-HUD.apk"
```

### Custom Keystore
```powershell
.\build.ps1 -Keystore "C:\path\to\my-release.jks" -KeyAlias "myalias" -KeyPass "mypass"
```

---

## Installing via ADB

```powershell
adb install -r .\build\TboxCockpitLauncher.apk

# Grant recommended automotive HUD permissions
adb shell appops set com.xtremission.stingerlauncher SYSTEM_ALERT_WINDOW allow
adb shell pm grant com.xtremission.stingerlauncher android.permission.WRITE_SECURE_SETTINGS
adb shell appops set com.xtremission.stingerlauncher android:mock_location allow
```

To push custom startup media to the Tbox for selection in **Branding & Startup Media → Browse /sdcard**:
```powershell
adb shell mkdir -p /sdcard/BootMedia
adb push my_car_intro.mp4 /sdcard/BootMedia/
```

---

## Running Unit Tests

### Java JVM Unit Tests (GPS Bridge + Branding & Startup Media)
```powershell
New-Item -ItemType Directory -Force -Path build\test_classes | Out-Null
javac -encoding UTF-8 --release 17 -d build\test_classes `
    src\com\xtremission\stingerlauncher\BrandTheme.java `
    src\com\xtremission\stingerlauncher\RaceBoxProtocol.java `
    src\com\xtremission\stingerlauncher\GpsSwitchController.java `
    tests\RaceBoxBridgeTests.java `
    tests\BrandingAndMediaTests.java
java -cp build\test_classes RaceBoxBridgeTests
java -cp build\test_classes BrandingAndMediaTests
```

### Native C Unit Tests
- `cd native\stinger_alt_audio; .\build.ps1` (6 FSM & protocol tests)
- `cd native\stinger_audio_hq; .\build_avsync.ps1` (6 AV-sync math tests)
- `cd native\stinger_touchfix; .\build.ps1` (touch filter synthetic & capture tests)

---

## License

[MIT](LICENSE)
