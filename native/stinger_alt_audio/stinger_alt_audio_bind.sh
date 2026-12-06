#!/system/bin/sh
# Stinger AltAudio: BootGuard-safe bind-mount for sd-reverse.sh (stock /system/bin/sd-reverse.sh preserved)
if [ -f /dev/.stinger_safe_mode ]; then
    log -t StingerAltAudio -p i "BootGuard safe mode active; leaving stock sd-reverse.sh untouched"
    exit 0
fi

ALT_DIR=/system/etc/stinger_alt_audio

if [ -f /data/local/tmp/stinger_alt_audio_disable ]; then
    log -t StingerAltAudio -p i "Kill-switch present; leaving stock sd-reverse.sh untouched"
    exit 0
fi

if [ -f "$ALT_DIR/sd-reverse-wrapper.sh" ] && [ -f /system/bin/sd-reverse.sh ]; then
    if ! grep -q '/system/bin/sd-reverse.sh' /proc/mounts; then
        mount -o bind "$ALT_DIR/sd-reverse-wrapper.sh" /system/bin/sd-reverse.sh
        log -t StingerAltAudio -p i "Bind-mounted sd-reverse-wrapper.sh -> /system/bin/sd-reverse.sh"
        # If early-init already spawned stock sd-reverse before post-fs, restart it cleanly onto the wrapper
        if [ "$(getprop init.svc.sd-reverse)" = "running" ]; then
            log -t StingerAltAudio -p i "Restarting early-init sd-reverse onto bind-mounted wrapper"
            setprop ctl.restart sd-reverse
        fi
    fi
fi

# Zero-AudioRecord Navigation HAL tap: bind-mount over /vendor/lib/hw/audio.r_submix.default.so
# (leaves read-only /vendor untouched and bypasses SudingMediaFocusControl voice hijack)
if [ -f "$ALT_DIR/stinger_r_submix_tap.so" ] && [ -f /vendor/lib/hw/audio.r_submix.default.so ]; then
    if ! grep -q '/vendor/lib/hw/audio.r_submix.default.so' /proc/mounts; then
        mount -o bind "$ALT_DIR/stinger_r_submix_tap.so" /vendor/lib/hw/audio.r_submix.default.so
        log -t StingerAltAudio -p i "Bind-mounted stinger_r_submix_tap.so -> /vendor/lib/hw/audio.r_submix.default.so"
    fi
fi

if [ -f "$ALT_DIR/r_submix_audio_policy_configuration.xml" ] && [ -f /vendor/etc/r_submix_audio_policy_configuration.xml ]; then
    if ! grep -q '/vendor/etc/r_submix_audio_policy_configuration.xml' /proc/mounts; then
        mount -o bind "$ALT_DIR/r_submix_audio_policy_configuration.xml" /vendor/etc/r_submix_audio_policy_configuration.xml
        log -t StingerAltAudio -p i "Bind-mounted r_submix_audio_policy_configuration.xml -> /vendor/etc/r_submix_audio_policy_configuration.xml"
    fi
fi
