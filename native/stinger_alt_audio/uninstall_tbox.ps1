param(
    [Parameter(Mandatory=$true)]
    [string]$Device,
    [switch]$Reboot
)

$ErrorActionPreference = "Stop"
adb connect $Device | Out-Host

$cmd = @"
set -e
setprop persist.stinger.alt_audio 0
touch /data/local/tmp/stinger_alt_audio_disable
stop stinger_nav_capture 2>/dev/null || true
umount /system/bin/sd-reverse.sh 2>/dev/null || true
umount /vendor/lib/hw/audio.r_submix.default.so 2>/dev/null || true
umount /vendor/etc/r_submix_audio_policy_configuration.xml 2>/dev/null || true
mount -o rw,remount /system
rm -rf /system/etc/stinger_alt_audio
rm -f /system/lib/libstinger_alt_audio.so
rm -f /system/bin/stinger_alt_audio_bind.sh
rm -f /system/etc/init/stinger_alt_audio.rc
rm -f /data/local/tmp/stinger_alt_audio.status
sync
echo "Stinger AltAudio cleanly removed; stock sd-reverse.sh preserved."
"@ -replace "`r`n", "`n"

$cmd | adb -s $Device shell sh | Out-Host
if ($Reboot) {
    adb -s $Device reboot
}
