# Android 15 Serial Console Performance Warning Fix (Carlinkit Tbox Ultra)

Carlinkit Android 15 (`LSCH68001` / SM6350) firmware starts `service console /system/bin/sh` on `/dev/ttyMSM0` even on `ro.debuggable=0` user builds, which causes AOSP `ActivityManagerService.showConsoleNotificationIfActive()` to raise a persistent *"Serial console enabled — Performance is impacted"* notification on every boot.

## Install (Rooted Tbox / `/system` OverlayFS)

```sh
adb push stinger_console_off.rc /data/local/tmp/stinger_console_off.rc
adb shell 'mount -o rw,remount /system && tr -d "\r" < /data/local/tmp/stinger_console_off.rc > /system/etc/init/stinger_console_off.rc && chmod 0644 /system/etc/init/stinger_console_off.rc && chcon u:object_r:system_file:s0 /system/etc/init/stinger_console_off.rc && rm -f /data/local/tmp/stinger_console_off.rc && sync'
```

## Verify After Reboot

```sh
adb shell getprop init.svc.console
# Expected: stopped
```
