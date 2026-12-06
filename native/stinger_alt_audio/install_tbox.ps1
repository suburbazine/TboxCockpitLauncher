param(
    [Parameter(Mandatory=$true)]
    [string]$Device,
    [ValidateSet(0, 1, 2)]
    [int]$InitialMode = 1,
    [switch]$Reboot
)

$ErrorActionPreference = "Stop"
$dir = Split-Path -Parent $MyInvocation.MyCommand.Path
$outDir = Join-Path $dir "build"
$stageDir = Join-Path $outDir "stage"

$required = @(
    (Join-Path $outDir "libstinger_alt_audio.so"),
    (Join-Path $outDir "stinger_r_submix_tap.so"),
    (Join-Path $outDir "alt_audio_selftest"),
    (Join-Path $outDir "stinger_nav_capture.dex"),
    (Join-Path $stageDir "sd-reverse-wrapper.sh"),
    (Join-Path $stageDir "stinger_alt_audio_bind.sh"),
    (Join-Path $stageDir "stinger_alt_audio.rc"),
    (Join-Path $stageDir "r_submix_audio_policy_configuration.xml")
)
foreach ($f in $required) {
    if (-not (Test-Path $f)) {
        throw "Missing build artifact: $f (run .\build.ps1 first)"
    }
}

Write-Host "Connecting to Tbox at $Device..."
adb connect $Device | Out-Host
$state = (adb -s $Device get-state 2>&1).Trim()
if ($state -ne "device") { throw "ADB device $Device not ready ($state)" }

Write-Host "Verifying root & /system OverlayFS mount..."
adb -s $Device shell "id; mount | grep ' /system '" | Out-Host

Write-Host "Staging files into /data/local/tmp/stinger_alt_stage..."
adb -s $Device shell "mkdir -p /data/local/tmp/stinger_alt_stage"
adb -s $Device push (Join-Path $outDir "libstinger_alt_audio.so")     /data/local/tmp/stinger_alt_stage/ | Out-Host
adb -s $Device push (Join-Path $outDir "stinger_r_submix_tap.so")     /data/local/tmp/stinger_alt_stage/ | Out-Host
adb -s $Device push (Join-Path $outDir "alt_audio_selftest")          /data/local/tmp/stinger_alt_stage/ | Out-Host
adb -s $Device push (Join-Path $outDir "stinger_nav_capture.dex")     /data/local/tmp/stinger_alt_stage/ | Out-Host
adb -s $Device push (Join-Path $stageDir "sd-reverse-wrapper.sh")     /data/local/tmp/stinger_alt_stage/ | Out-Host
adb -s $Device push (Join-Path $stageDir "stinger_alt_audio_bind.sh") /data/local/tmp/stinger_alt_stage/ | Out-Host
adb -s $Device push (Join-Path $stageDir "stinger_alt_audio.rc")      /data/local/tmp/stinger_alt_stage/ | Out-Host
adb -s $Device push (Join-Path $stageDir "r_submix_audio_policy_configuration.xml") /data/local/tmp/stinger_alt_stage/ | Out-Host

Write-Host "Installing into /system OverlayFS (leaving /vendor read-only untouched)..."
$installCmd = @"
set -e
mount -o rw,remount /system
mkdir -p /system/etc/stinger_alt_audio
rm -f /system/lib/libstinger_alt_audio.so /system/etc/stinger_alt_audio/stinger_r_submix_tap.so /system/etc/stinger_alt_audio/alt_audio_selftest
cp /data/local/tmp/stinger_alt_stage/libstinger_alt_audio.so     /system/lib/libstinger_alt_audio.so
cp /data/local/tmp/stinger_alt_stage/stinger_r_submix_tap.so     /system/etc/stinger_alt_audio/
cp /data/local/tmp/stinger_alt_stage/alt_audio_selftest          /system/etc/stinger_alt_audio/
cp /data/local/tmp/stinger_alt_stage/stinger_nav_capture.dex     /system/etc/stinger_alt_audio/
cp /data/local/tmp/stinger_alt_stage/sd-reverse-wrapper.sh       /system/etc/stinger_alt_audio/
cp /data/local/tmp/stinger_alt_stage/stinger_alt_audio_bind.sh   /system/bin/stinger_alt_audio_bind.sh
cp /data/local/tmp/stinger_alt_stage/stinger_alt_audio.rc        /system/etc/init/stinger_alt_audio.rc
cp /data/local/tmp/stinger_alt_stage/r_submix_audio_policy_configuration.xml /system/etc/stinger_alt_audio/

chmod 0755 /system/etc/stinger_alt_audio
chmod 0644 /system/lib/libstinger_alt_audio.so
chmod 0644 /system/etc/stinger_alt_audio/stinger_r_submix_tap.so
chmod 0755 /system/etc/stinger_alt_audio/alt_audio_selftest
chmod 0644 /system/etc/stinger_alt_audio/stinger_nav_capture.dex
chmod 0755 /system/etc/stinger_alt_audio/sd-reverse-wrapper.sh
chmod 0755 /system/bin/stinger_alt_audio_bind.sh
chmod 0644 /system/etc/init/stinger_alt_audio.rc
chmod 0644 /system/etc/stinger_alt_audio/r_submix_audio_policy_configuration.xml

chcon u:object_r:system_lib_file:s0 /system/lib/libstinger_alt_audio.so 2>/dev/null || chcon u:object_r:system_file:s0 /system/lib/libstinger_alt_audio.so 2>/dev/null || true
chcon u:object_r:vendor_file:s0 /system/etc/stinger_alt_audio/stinger_r_submix_tap.so 2>/dev/null || chcon u:object_r:system_file:s0 /system/etc/stinger_alt_audio/stinger_r_submix_tap.so 2>/dev/null || true
chcon u:object_r:vendor_configs_file:s0 /system/etc/stinger_alt_audio/r_submix_audio_policy_configuration.xml 2>/dev/null || chcon u:object_r:system_file:s0 /system/etc/stinger_alt_audio/r_submix_audio_policy_configuration.xml 2>/dev/null || true
chcon u:object_r:system_file:s0 /system/etc/stinger_alt_audio/stinger_nav_capture.dex /system/etc/init/stinger_alt_audio.rc 2>/dev/null || true
chcon u:object_r:system_file:s0 /system/etc/stinger_alt_audio/alt_audio_selftest /system/etc/stinger_alt_audio/sd-reverse-wrapper.sh /system/bin/stinger_alt_audio_bind.sh 2>/dev/null || true

setprop persist.stinger.alt_audio $InitialMode
setprop persist.stinger.alt_duck 0
setprop persist.stinger.alt_no_record 1
setprop persist.stinger.alt_rate 44100
rm -f /data/local/tmp/stinger_alt_audio_disable
rm -rf /data/local/tmp/stinger_alt_stage
sync
ls -la /system/etc/stinger_alt_audio /system/bin/stinger_alt_audio_bind.sh /system/etc/init/stinger_alt_audio.rc
"@ -replace "`r`n", "`n"

$installCmd | adb -s $Device shell sh | Out-Host
if ($LASTEXITCODE -ne 0) { throw "Install shell script failed ($LASTEXITCODE)" }
Write-Host ""
Write-Host "Installed cleanly with persist.stinger.alt_audio=$InitialMode (1 = safe dry-run observe mode)."
Write-Host "Next steps after reboot:"
Write-Host "  1) Verify logs:  adb -s $Device logcat -d -s StingerAltAudio StingerNavCapture"
Write-Host "  2) Check status: adb -s $Device shell cat /data/local/tmp/stinger_alt_audio.status"
Write-Host "  3) Live test:    adb -s $Device shell setprop persist.stinger.alt_audio 2"
Write-Host "  4) Tone test:    adb -s $Device shell /system/etc/stinger_alt_audio/alt_audio_selftest 880 1200"

if ($Reboot) {
    Write-Host "Rebooting Tbox..."
    adb -s $Device reboot
}
