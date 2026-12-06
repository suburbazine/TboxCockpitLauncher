# Stinger Dual-Channel CarPlay AltAudio (`stinger_alt_audio`)

Splits Android Navigation audio (`USAGE_ASSISTANCE_NAVIGATION_GUIDANCE`) cleanly off the Carlinkit Tbox Ultra's single `TERT_MI2S_RX -> AFE_LOOPBACK_TX` Media pipe and streams it concurrently to the Kia Stinger Gen5 (`CK19`) over **CarPlay `AltAudio` (`streamType=101`)**, unlocking Kia's independent **Navigation / Voice Guidance** volume channel while Spotify/Media continues uninterrupted at 48 kHz lossless PCM on CarPlay `mainAudio` (`streamType=100`).

## Architecture (Zero `/vendor` Edits, Zero Binary Patching, Zero `AudioRecord`)
1. **Dedicated `AUDIO_DEVICE_OUT_BUS` Sink (`r_submix_audio_policy_configuration.xml` + `stinger_r_submix_tap.so`):**
   - Bind-mounted over `/vendor/etc/r_submix_audio_policy_configuration.xml` and `/vendor/lib/hw/audio.r_submix.default.so` (leaving read-only `/vendor` untouched and BootGuard-safe).
   - Attaches a dedicated `<devicePort tagName="Stinger Nav Out" type="AUDIO_DEVICE_OUT_BUS" role="sink" address="stinger_nav">` so Media/Spotify stays 100% on `Speaker` (48 kHz lossless `mainAudio`).
   - `stinger_r_submix_tap.so` (10 KB ARMv7a HAL v2.0) taps `out_write()` directly, resamples `48000 Hz → 44100 Hz` phase-continuously, paces with drift-free `CLOCK_MONOTONIC` (`clock_nanosleep`) + 40 ms pre-fill, and streams `SALT`-framed packets over Linux abstract Unix socket `@stinger_nav_alt`.
2. **Android 15 `system`-UID Policy Anchor (`NavAudioBridgeMain.java` -> `stinger_nav_capture.dex`):**
   - Runs as `user system` (`UID 1000`, `seclabel u:r:init:s0`) via `app_process`.
   - Registers an Android 15 dynamic `AudioPolicy` (`ROUTE_FLAG_RENDER`, `device=0x01000000`, `address="stinger_nav"`) matching `USAGE_ASSISTANCE_NAVIGATION_GUIDANCE` (`12`) with **zero `AudioRecord`** — so `RecordingActivityMonitor` / `SudingMediaFocusControl` never hijacks CarPlay to 24 kHz Voice mode.
3. **`sdCarplaySvc` `LD_PRELOAD` Shim (`/system/lib/libstinger_alt_audio.so`):**
   - Loaded into 32-bit `sdCarplaySvc` via BootGuard-safe bind mount of `sd-reverse-wrapper.sh` over `/system/bin/sd-reverse.sh` (stock file untouched); calls `unsetenv("LD_PRELOAD")` immediately in its constructor so 64-bit `/system/bin/sh` children inherit a clean environment.
   - Fork-safe (`getpid()` check) so the worker thread starts inside the ~41-thread CarPlay child, intercepts `carplay_reverse_audio_start(0, ...)` for live params, chunks `carplay_reverse_audio_push_frame` to `<= 960 B` (below `libSdBridge.so`'s 1480 B stack buffer), and opens/closes concurrent CarPlay `AltAudio` (`type=3`, `streamType=101`, `ext=1`) with automatic Kia native duck/unduck.

## Runtime Control Properties (Live, No Reboot Needed)
| Property | Values | Meaning |
|---|---|---|
| `persist.stinger.alt_audio` | `0` / `1` / `2` | `0`=Off (stock routing), `1`=Safe Dry-Run (`LOOP_BACK_RENDER` + log only), `2`=Live CarPlay `AltAudio` split |
| `persist.stinger.alt_duck` | `0` / `1` | `0`=No explicit CarPlay `duckAudio` cmd (Kia native `AltAudio` mixing / Android ducking), `1`=Send `duckAudio(180ms)` / `unduckAudio(250ms)` |
| `persist.stinger.alt_holdoff_ms` | `150..2000` (default `450`) | Silence holdoff before closing `AltAudio` |
| `persist.stinger.alt_ext_flag` | `1` / `0` (default `1`) | `1`=use `carplay_reverse_audio_start_ext(..., 1)` (`turns` flag), `0`=plain `start(3, ...)` |
| `persist.stinger.alt_usages` | CSV (default `12`) | Android `AudioAttributes` usages routed to `AltAudio` (`12`=Navigation, `4`=Alarm) |

Emergency kill-switch (instant rollback on next boot without uninstalling):
```sh
adb shell touch /data/local/tmp/stinger_alt_audio_disable
```

## Build & Host Unit Test
```powershell
.\build.ps1
```

## Verified Live Tbox Ultra (`LSCH68001` / Android 15) + Kia Stinger (`CK19`) Engineering Facts
- **Kia `CK19` `AltAudio` format:** Explicitly advertises `AltAudio_NULLoutputFormat: 0x800` (`44100 Hz / 16-bit / Stereo`) on `streamType=101` (`audioType=3`, `turns controller`) concurrently alongside `mainAudio` (`streamType=100`, `48000 Hz` Media). Opening `type=3` with `ext=1` automatically sends Kia's native duck/unduck requests (`duck request ref count:1` / `unduck request ref count:1`).
- **Bionic linker namespace (`(default)`):** 32-bit `/system/bin/sdCarplaySvc` cannot `LD_PRELOAD` from `/system/etc/...`; `libstinger_alt_audio.so` MUST live in `/system/lib/libstinger_alt_audio.so`.
- **32-bit → 64-bit child `exec` hazard (`CRITICAL`):** `sdCarplaySvc` is 32-bit ARMv7a, while `/system/bin/sh` is 64-bit `aarch64`. The constructor MUST call `unsetenv("LD_PRELOAD")` immediately so `sdCarplaySvc`'s `system()`/`popen()` USB role-switch commands never inherit the 32-bit preload.
- **Forked supervisor model:** `sdCarplaySvc` launches a 1-thread parent that `fork()`s the ~41-thread CarPlay worker child. Never start threads or bind `@stinger_nav_alt` in `__attribute__((constructor))`; lazily start on first `libSdBridge.so` call gated by `getpid()`.
- **Verified Thumb-2 `libSdBridge.so` ABI & 1480-byte `push_frame` stack limit:**
  - `carplay_reverse_server_init(void *ctx)` (1 arg), `carplay_reverse_server_stop(void *ctx)` (1 arg)
  - `carplay_reverse_audio_start(int type, void *ctx, int latency_ms, int rate, int bits, int ch)` (6 args)
  - `carplay_reverse_audio_start_ext(..., int ext_flag)` (7 args)
  - `carplay_reverse_audio_push_frame(void *handle, const void *pcm, int byte_len)` (3 args) — allocates a **1480-byte (`0x5c8`) local stack buffer** for `audio_convert_noff`; chunk every push to `<= 960 B` (`240` stereo frames) to prevent `__stack_chk_fail`.
- **Drift-free real-time pacing:** `usleep(10000)` drifts ~8–10% slow and starves Kia's 44.1 kHz `AltAudio` buffer; always pace with absolute `CLOCK_MONOTONIC` (`clock_nanosleep`) + ~40 ms initial pre-fill.
- **`SudingMediaFocusControl` `AudioRecord` voice-channel trap:** Calling `AudioRecord.startRecording()` (even on `REMOTE_SUBMIX`) fires `RecordingActivityMonitor`, causing Carlinkit's `SudingMediaFocusControl` to hijack `suding.rplay.audio` from `1` (48 kHz Media) → `3` (24 kHz Voice). Capture Navigation PCM at the `audio.r_submix.default.so` output HAL (`out_write`) with **zero `AudioRecord`**!
- **Serial console warning fix (`/system/etc/init/stinger_console_off.rc`):** Carlinkit's stock `init.rc` starts `service console /system/bin/sh` even on `ro.debuggable=0`; `on post-fs -> stop console` eliminates Android 15's *"Serial console enabled — Performance is impacted"* notification cleanly before `system_server` boots.
- **USB attach after soft `adb reboot`:** Kia Gen5 may stay in `udc=addressed` after a soft reboot; a quick physical USB unplug/replug (or avoiding reboots via `setprop ctl.restart sd-reverse` once the shim is installed) reconnects cleanly.

## Step-by-Step In-Car Verification Checklist
1. **Install in Safe Dry-Run Mode (`persist.stinger.alt_audio=1`):**
   ```powershell
   .\install_tbox.ps1 -Device 192.168.1.100:55555 -InitialMode 1 -Reboot
   ```
2. **Verify Intercepted Params & Android 15 `AudioPolicy` Capture (while Spotify plays + tap Test Co-Pilot in OpenRadar):**
   ```powershell
   adb -s 192.168.1.100:55555 logcat -d -s StingerAltAudio StingerNavCapture
   adb -s 192.168.1.100:55555 shell cat /data/local/tmp/stinger_alt_audio.status
   ```
   Confirm `have_media_params=1`, `AudioPolicy REGISTERED`, and `dryrun_frames > 0`.
3. **Test Live CarPlay `AltAudio` Pipe Directly (Independent of Android AudioPolicy):**
   ```powershell
   adb -s 192.168.1.100:55555 shell setprop persist.stinger.alt_audio 2
   adb -s 192.168.1.100:55555 shell /system/etc/stinger_alt_audio/alt_audio_selftest 880 1500
   ```
   Turn the Kia volume knob during the 880 Hz tone — Kia Gen5 should display its **Navigation / Voice Guidance** volume slider while Spotify stays on **Media**!
4. **Test OpenRadar Co-Pilot + Ducking Preference:**
   - Tap **Test Co-Pilot** in OpenRadar while Spotify plays.
   - Try `setprop persist.stinger.alt_duck 1` vs `0` to pick whether Kia's Harman Kardon DSP or Android ducks Spotify during Navigation alerts.
5. **Instant Uninstall (if ever needed):**
   ```powershell
   .\uninstall_tbox.ps1 -Device 192.168.1.100:55555 -Reboot
   ```
