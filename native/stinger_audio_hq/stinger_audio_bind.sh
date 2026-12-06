#!/system/bin/sh
# Stinger Audio HQ + AV Sync: bind-mount clean configs & thin HAL proxy (read-only /vendor untouched)
# Respects BootGuard safe mode (/dev/.stinger_safe_mode)
if [ -f /dev/.stinger_safe_mode ]; then
    exit 0
fi

CFG_DIR=/system/etc/stinger_audio

if [ -f "$CFG_DIR/audio_effects.xml" ] && [ -f /vendor/etc/audio_effects.xml ]; then
    if ! grep -q '/vendor/etc/audio_effects.xml' /proc/mounts; then
        mount -o bind "$CFG_DIR/audio_effects.xml" /vendor/etc/audio_effects.xml
    fi
fi

if [ -f "$CFG_DIR/audio_platform_info_lagoon_qrd.xml" ] && [ -f /vendor/etc/audio_platform_info_lagoon_qrd.xml ]; then
    if ! grep -q '/vendor/etc/audio_platform_info_lagoon_qrd.xml' /proc/mounts; then
        mount -o bind "$CFG_DIR/audio_platform_info_lagoon_qrd.xml" /vendor/etc/audio_platform_info_lagoon_qrd.xml
    fi
fi

# AV-sync HAL proxy: bind TWO independent source files so Linux MS_SHARED mount propagation
# can NEVER mirror the proxy onto audio.primary.default.so!
if [ -f "$CFG_DIR/enable_avsync_proxy" ] && [ -f "$CFG_DIR/stinger_audio_avsync.so" ] && [ -f "$CFG_DIR/audio.primary.lito.stock.so" ] && [ -f /vendor/lib/hw/audio.primary.lito.so ] && [ -f /vendor/lib/hw/audio.primary.default.so ]; then
    if ! grep -q '/vendor/lib/hw/audio.primary.default.so' /proc/mounts; then
        mount -o bind "$CFG_DIR/audio.primary.lito.stock.so" /vendor/lib/hw/audio.primary.default.so
        mount -o bind "$CFG_DIR/stinger_audio_avsync.so" /vendor/lib/hw/audio.primary.lito.so
    fi
fi

# Stinger Call Echo Fix: bind-mount patched sdsdk816 (WebRTC DelayAgnostic + ExtendedFilter AEC + clean AGC)
# Stock /system/bin/sdsdk816 remains untouched; BootGuard safe mode bypasses this automatically.
if [ -f "$CFG_DIR/sdsdk816.aecfix" ] && [ -f /system/bin/sdsdk816 ]; then
    if ! grep -q '/system/bin/sdsdk816' /proc/mounts; then
        mount -o bind "$CFG_DIR/sdsdk816.aecfix" /system/bin/sdsdk816
    fi
fi
