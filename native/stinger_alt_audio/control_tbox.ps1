param(
    [Parameter(Mandatory=$true)]
    [ValidateSet("status", "off", "dryrun", "live", "selftest", "logs")]
    [string]$Action,
    [Parameter(Mandatory=$true)]
    [string]$Device,
    [ValidateSet(-1, 0, 1)]
    [int]$Duck = -1,
    [int]$FreqHz = 880,
    [int]$DurationMs = 1500
)

$ErrorActionPreference = "Stop"
adb connect $Device | Out-Null

if ($Duck -ge 0) {
    adb -s $Device shell "setprop persist.stinger.alt_duck $Duck" | Out-Host
    Write-Host "Set persist.stinger.alt_duck=$Duck"
}

switch ($Action) {
    "status" {
        adb -s $Device shell "echo '=== PROPS ==='; getprop persist.stinger.alt_audio; getprop persist.stinger.alt_duck; getprop persist.stinger.alt_holdoff_ms; getprop sys.suding.rplay.connected; echo '=== SERVICES ==='; ps -ef | grep -E 'sdCarplaySvc|NavAudioBridgeMain' | grep -v grep; echo '=== STATUS FILE ==='; cat /data/local/tmp/stinger_alt_audio.status 2>/dev/null || echo '(no status file yet)'" | Out-Host
    }
    "off" {
        adb -s $Device shell "setprop persist.stinger.alt_audio 0" | Out-Host
        Write-Host "AltAudio set to 0 (Disabled / stock Android routing restored live)."
    }
    "dryrun" {
        adb -s $Device shell "rm -f /data/local/tmp/stinger_alt_audio_disable; setprop persist.stinger.alt_audio 1" | Out-Host
        Write-Host "AltAudio set to 1 (Safe Dry-Run observe mode)."
    }
    "live" {
        adb -s $Device shell "rm -f /data/local/tmp/stinger_alt_audio_disable; setprop persist.stinger.alt_audio 2" | Out-Host
        Write-Host "AltAudio set to 2 (LIVE CarPlay AltAudio streamType=101 Navigation channel)."
    }
    "selftest" {
        Write-Host "Streaming ${FreqHz} Hz for ${DurationMs} ms directly into @stinger_nav_alt..."
        adb -s $Device shell "/system/etc/stinger_alt_audio/alt_audio_selftest $FreqHz $DurationMs" | Out-Host
    }
    "logs" {
        adb -s $Device logcat -d -s StingerAltAudio StingerNavCapture | Select-Object -Last 80 | Out-Host
    }
}
