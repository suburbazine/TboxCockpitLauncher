import os
import difflib
import xml.etree.ElementTree as ET

base = r"c:\Google Antigravity\Kia Gen5 Navigation\StingerLauncher\native\stinger_audio_hq"
bkp = os.path.join(base, "backup")

# 1. Modified /system/build.prop (LF endings):
#    - Studio-grade 256-tap Kaiser sinc resampler (44.1 -> 48 kHz flat to ~21 kHz)
#    - Low-latency primary PCM_FLOAT playback path (~15 ms vs 145 ms deep_buffer)
with open(os.path.join(bkp, "system_build.prop"), "rb") as f:
    bp = f.read().replace(b"\r\n", b"\n").decode("utf-8")

marker = "# Stinger Audio HQ"
if marker not in bp:
    if not bp.endswith("\n"):
        bp += "\n"
    bp += (
        "\n# Stinger Audio HQ: Studio-grade 44.1 -> 48 kHz float Kaiser sinc resampler\n"
        "af.resampler.quality=7\n"
        "ro.audio.resampler.psd.enable_at_samplerate=44100\n"
        "ro.audio.resampler.psd.halflength=128\n"
        "ro.audio.resampler.psd.stopband=100\n"
        "ro.audio.resampler.psd.cutoff_percent=95\n"
        "ro.audio.resampler.psd.tbwcheat=0\n"
        "# Stinger AV Sync: Route media/video through low-latency PCM_FLOAT mixer (~15 ms vs 145 ms deep_buffer)\n"
        "audio.deep_buffer.media=false\n"
        "audio.offload.video=false\n"
    )
with open(os.path.join(base, "system_build.prop"), "wb") as f:
    f.write(bp.encode("utf-8"))

# 2. Modified audio_effects.xml (disable music_helper libvolumelistener on music stream ONLY)
with open(os.path.join(bkp, "vendor_audio_effects.xml"), "rb") as f:
    ae = f.read().replace(b"\r\n", b"\n").decode("utf-8")

old_music = (
    '        <stream type="music">\n'
    '            <apply effect="music_helper"/>\n'
    "        </stream>"
)
new_music = (
    "        <!-- Stinger Audio HQ: disabled music_helper (libvolumelistener.so) "
    "to stop phone-speaker VOL_CAL -->"
)
assert old_music in ae, "music_helper block not found!"
ae_new = ae.replace(old_music, new_music, 1)
with open(os.path.join(base, "audio_effects.xml"), "wb") as f:
    f.write(ae_new.encode("utf-8"))

# 3. Modified audio_platform_info_lagoon_qrd.xml (remap SND_DEVICE_OUT_SPEAKER acdb_id 14 -> 10 flat stereo)
with open(os.path.join(bkp, "audio_platform_info_lagoon_qrd.xml"), "rb") as f:
    pi = f.read().replace(b"\r\n", b"\n").decode("utf-8")

old_spkr = '<device name="SND_DEVICE_OUT_SPEAKER" acdb_id="14"/>'
new_spkr = (
    '<device name="SND_DEVICE_OUT_SPEAKER" acdb_id="10"/> '
    "<!-- Stinger Audio HQ: was 14 (mono phone speaker w/ IIR); 10 = flat 2ch stereo -->"
)
assert old_spkr in pi, "SND_DEVICE_OUT_SPEAKER acdb_id=14 not found!"
pi_new = pi.replace(old_spkr, new_spkr, 1)
with open(os.path.join(base, "audio_platform_info_lagoon_qrd.xml"), "wb") as f:
    f.write(pi_new.encode("utf-8"))

# 4. stinger_audio_bind.sh (idempotent bind mounts in on post-fs before audio services start)
bind_sh = """#!/system/bin/sh
# Stinger Audio HQ + AV Sync: bind-mount clean configs & thin HAL proxy (read-only /vendor untouched)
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

if [ -f "$CFG_DIR/stinger_audio_avsync.so" ] && [ -f /vendor/lib/hw/audio.primary.lito.so ] && [ -f /vendor/lib/hw/audio.primary.default.so ]; then
    if ! grep -q '/vendor/lib/hw/audio.primary.default.so' /proc/mounts; then
        mount -o bind /vendor/lib/hw/audio.primary.lito.so /vendor/lib/hw/audio.primary.default.so
        mount -o bind "$CFG_DIR/stinger_audio_avsync.so" /vendor/lib/hw/audio.primary.lito.so
    fi
fi
"""
with open(os.path.join(base, "stinger_audio_bind.sh"), "wb") as f:
    f.write(bind_sh.encode("utf-8"))

# 5. stinger_audio_hq.rc (bind mounts in post-fs, init AV-sync offset file in post-fs-data)
rc = """# Stinger Audio HQ + AV Sync: resampler, flat stereo ACDB, and live AV-sync HAL proxy
on post-fs
    setprop af.resampler.quality 7
    setprop audio.deep_buffer.media false
    setprop audio.offload.video false
    exec u:r:init:s0 -- /system/bin/sh /system/bin/stinger_audio_bind.sh

on post-fs-data
    exec u:r:init:s0 -- /system/bin/sh -c "if [ ! -f /data/local/tmp/stinger_avsync_ms ]; then echo 0 > /data/local/tmp/stinger_avsync_ms; fi; chmod 0666 /data/local/tmp/stinger_avsync_ms"
"""
with open(os.path.join(base, "stinger_audio_hq.rc"), "wb") as f:
    f.write(rc.encode("utf-8"))

ET.fromstring(ae_new)
ET.fromstring(pi_new)
print("XML validation PASSED and all 5 config/boot files updated cleanly!")
