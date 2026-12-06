#!/system/bin/sh
# Stinger BootGuard — 3-strike boot-failure auto-recovery + USB ADB rescue pause
# Lives on /system/bin/stinger_bootguard.sh; state persists on unencrypted /metadata.
#
# Strike 1-2: Normal boot. Resets to 0 after sys.boot_completed=1 + audioserver healthy 15s.
# Strike 3:   Safe Mode (all Stinger mods bypassed) + 120s USB ADB Rescue Pause
#             (flips hardware USB mux gpio1132=0 + a600000.ssusb peripheral + adbd + GPIO LED strobe).
# Strike 4+:  Auto-disarms /system OverlayFS in /metadata/gsi/remount/ and reboots clean stock!

GUARD_DIR="/metadata/stinger_bootguard"
FAIL_FILE="$GUARD_DIR/fails"
FORCE_FILE="$GUARD_DIR/force_rescue"
LOG_FILE="$GUARD_DIR/last_rescue.log"
SAFE_FLAG="/dev/.stinger_safe_mode"
HOLD_FLAG="/dev/.stinger_hold"
CONT_FLAG="/dev/.stinger_continue"
PAUSE_SECS=120

log_msg() {
    mkdir -p "$GUARD_DIR" 2>/dev/null
    echo "[$(date '+%Y-%m-%d %H:%M:%S' 2>/dev/null || echo boot)] $*" >> "$LOG_FILE"
    log -t stinger_bootguard -p i "$*" 2>/dev/null
}

read_fails() {
    if [ -f "$FAIL_FILE" ]; then
        v=$(cat "$FAIL_FILE" 2>/dev/null | tr -dc '0-9')
        [ -n "$v" ] && echo "$v" || echo 0
    else
        echo 0
    fi
}

write_fails() {
    mkdir -p "$GUARD_DIR" 2>/dev/null
    echo "$1" > "$FAIL_FILE"
    sync
}

disarm_overlay() {
    log_msg "Disarming /system OverlayFS in /metadata/gsi/remount/"
    if [ -f /metadata/gsi/remount/scratch.status ]; then
        mv /metadata/gsi/remount/scratch.status /metadata/gsi/remount/scratch.disabl
    fi
    if [ -f /metadata/gsi/remount/lp_metadata ]; then
        mv /metadata/gsi/remount/lp_metadata /metadata/gsi/remount/lp_metadat_
    fi
    sync
}

gpio_out() {
    # $1=gpio_num $2=0|1
    if [ ! -d "/sys/class/gpio/gpio$1" ]; then
        echo "$1" > /sys/class/gpio/export 2>/dev/null
    fi
    echo out > "/sys/class/gpio/gpio$1/direction" 2>/dev/null
    echo "$2" > "/sys/class/gpio/gpio$1/value" 2>/dev/null
}

enable_usb_adb() {
    # Stop Carlinkit CarPlay USB hijackers during rescue pause
    stop sd-reverse 2>/dev/null
    stop sd-link 2>/dev/null
    killall sdCarplaySvc sdAutoReverse 2>/dev/null

    setprop persist.carplay.auto 0
    setprop service.adb.tcp.port 55555
    setprop persist.adb.tcp.port 55555

    # Clean CarPlay extra USB configs (b.2..b.4) if present
    if [ -d /config/usb_gadget/g1 ]; then
        echo "" > /config/usb_gadget/g1/UDC 2>/dev/null
        rm -f /config/usb_gadget/g1/configs/b.1/f* \
              /config/usb_gadget/g1/configs/b.2/f* \
              /config/usb_gadget/g1/configs/b.3/f* \
              /config/usb_gadget/g1/configs/b.4/f* 2>/dev/null
        rmdir /config/usb_gadget/g1/configs/b.2/strings/0x409 /config/usb_gadget/g1/configs/b.2 2>/dev/null
        rmdir /config/usb_gadget/g1/configs/b.3/strings/0x409 /config/usb_gadget/g1/configs/b.3 2>/dev/null
        rmdir /config/usb_gadget/g1/configs/b.4/strings/0x409 /config/usb_gadget/g1/configs/b.4 2>/dev/null
        echo 0x18d1 > /config/usb_gadget/g1/idVendor 2>/dev/null
        echo 0x4ee7 > /config/usb_gadget/g1/idProduct 2>/dev/null
        echo "StingerRescue" > /config/usb_gadget/g1/strings/0x409/product 2>/dev/null
        echo "adb" > /config/usb_gadget/g1/configs/b.1/strings/0x409/configuration 2>/dev/null
        if [ -d /config/usb_gadget/g1/functions/ffs.adb ]; then
            ln -s /config/usb_gadget/g1/functions/ffs.adb /config/usb_gadget/g1/configs/b.1/f1 2>/dev/null
        fi
    fi

    # Carlinkit X21-SC162 hardware USB mux -> peripheral ADB mode (from native sd-reverse.sh)
    gpio_out 1132 0
    sleep 1
    echo "host" > /sys/devices/platform/soc/a600000.ssusb/mode 2>/dev/null
    sleep 1
    echo "peripheral" > /sys/devices/platform/soc/a600000.ssusb/mode 2>/dev/null

    setprop sys.usb.configfs 1
    setprop sys.usb.config adb
    start adbd

    # Wait up to 8s for adbd to mount functionfs endpoints
    i=0
    while [ "$i" -lt 16 ]; do
        [ "$(getprop sys.usb.ffs.ready)" = "1" ] && break
        sleep 0.5
        i=$((i + 1))
    done

    UDC=$(getprop sys.usb.controller)
    [ -z "$UDC" ] && UDC=$(ls /sys/class/udc 2>/dev/null | head -n 1)
    if [ -n "$UDC" ] && [ -f /config/usb_gadget/g1/UDC ]; then
        echo "$UDC" > /config/usb_gadget/g1/UDC 2>/dev/null
        setprop sys.usb.state adb
    fi
}

case "$1" in
preboot)
    mkdir -p "$GUARD_DIR" 2>/dev/null
    COUNT=$(read_fails)
    FORCED=0
    if [ -f "$FORCE_FILE" ]; then
        FORCED=1
        rm -f "$FORCE_FILE"
        COUNT=2
    fi
    NEXT=$((COUNT + 1))
    write_fails "$NEXT"
    log_msg "preboot: strike=$NEXT (forced=$FORCED)"

    if [ "$NEXT" -ge 4 ]; then
        log_msg "STRIKE $NEXT (>=4): Safe-mode failed to boot; auto-disarming OverlayFS and rebooting stock!"
        disarm_overlay
        write_fails 0
        reboot
        exit 0
    fi

    if [ "$NEXT" -ge 3 ]; then
        touch "$SAFE_FLAG"
        setprop stinger.rescue 1
        setprop persist.sdcarplay.reverse.disable 1
        log_msg "STRIKE $NEXT: SAFE MODE + USB ADB RESCUE PAUSE ARMED (all Stinger mods bypassed)"
    fi
    ;;

rescue)
    [ -f "$SAFE_FLAG" ] || exit 0
    log_msg "rescue: entering ${PAUSE_SECS}s USB ADB rescue pause (CarPlay mux paused, mods bypassed)"

    # Wait for configfs + ffs.adb created by init.qcom.usb.rc on boot
    w=0
    while [ "$w" -lt 20 ] && [ ! -d /config/usb_gadget/g1/functions/ffs.adb ]; do
        sleep 0.5
        w=$((w + 1))
    done

    # Take over GPIO LEDs for rapid rescue strobe (base=1124: rled=1141, gled=1136, carplay=1135, led1=1131)
    stop led 2>/dev/null
    enable_usb_adb
    log_msg "rescue: USB ADB active (18d1:4ee7, UDC=$(cat /config/usb_gadget/g1/UDC 2>/dev/null)) + TCP 55555"

    elapsed=0
    toggle=0
    while true; do
        [ -f "$CONT_FLAG" ] && break
        if [ ! -f "$HOLD_FLAG" ] && [ "$elapsed" -ge $((PAUSE_SECS * 2)) ]; then
            break
        fi

        # Fast visual rescue strobe on Tbox hardware GPIO LEDs
        if [ "$toggle" -eq 0 ]; then
            gpio_out 1141 1
            gpio_out 1131 1
            gpio_out 1135 0
            gpio_out 1136 0
            toggle=1
        else
            gpio_out 1141 0
            gpio_out 1131 0
            gpio_out 1135 1
            gpio_out 1136 1
            toggle=0
        fi

        # Re-enforce USB ADB if anything unbound UDC or stopped adbd
        if ! pidof adbd >/dev/null 2>&1; then
            start adbd
        fi

        sleep 0.5
        elapsed=$((elapsed + 1))
        # elapsed counts 0.5s ticks; PAUSE_SECS*2 ticks = PAUSE_SECS seconds
        if [ ! -f "$HOLD_FLAG" ] && [ "$elapsed" -ge $((PAUSE_SECS * 2)) ]; then
            break
        fi
    done

    rm -f "$CONT_FLAG" "$HOLD_FLAG"
    setprop persist.sdcarplay.reverse.disable 0
    setprop persist.carplay.auto 1
    log_msg "rescue: pause ended after $((elapsed / 2))s; restoring normal LED & CarPlay service (safe-mode remains active for this boot)"
    start led 2>/dev/null
    start sd-reverse 2>/dev/null
    ;;

boot_ok)
    # Wait 15s to confirm Android + audioserver remain healthy after boot_completed=1
    sleep 15
    if [ "$(getprop sys.boot_completed)" = "1" ] && pidof audioserver >/dev/null 2>&1; then
        PREV=$(read_fails)
        write_fails 0
        # Always restore CarPlay reverse flag after a rescue boot completes cleanly
        if [ -f "$SAFE_FLAG" ]; then
            setprop persist.sdcarplay.reverse.disable 0
            setprop persist.carplay.auto 1
            log_msg "boot_ok: safe-mode boot verified healthy (strikes=$PREV -> 0). Next reboot tries normal mode."
        else
            [ "$PREV" != "0" ] && log_msg "boot_ok: normal boot verified healthy (strikes=$PREV -> 0)"
        fi
    else
        log_msg "boot_ok: health check failed (boot_completed=$(getprop sys.boot_completed), audioserver=$(pidof audioserver))"
    fi
    ;;

status)
    echo "fails=$(read_fails)"
    echo "safe_mode=$([ -f "$SAFE_FLAG" ] && echo YES || echo NO)"
    echo "rescue_prop=$(getprop stinger.rescue)"
    echo "hold=$([ -f "$HOLD_FLAG" ] && echo YES || echo NO)"
    echo "usb_state=$(getprop sys.usb.state) config=$(getprop sys.usb.config) udc=$(cat /config/usb_gadget/g1/UDC 2>/dev/null)"
    echo "--- last_rescue.log (tail 15) ---"
    tail -n 15 "$LOG_FILE" 2>/dev/null
    ;;

hold)
    touch "$HOLD_FLAG"
    echo "Rescue pause HELD indefinitely. Run 'stinger_bootguard.sh resume' or 'reboot' when done."
    ;;

resume)
    rm -f "$HOLD_FLAG"
    touch "$CONT_FLAG"
    echo "Resuming from rescue pause..."
    ;;

clear)
    write_fails 0
    rm -f "$FORCE_FILE" "$SAFE_FLAG" "$HOLD_FLAG"
    setprop persist.sdcarplay.reverse.disable 0
    setprop persist.carplay.auto 1
    echo "BootGuard strikes reset to 0."
    ;;

force)
    mkdir -p "$GUARD_DIR" 2>/dev/null
    touch "$FORCE_FILE"
    sync
    echo "Armed force_rescue: next boot will enter Strike-3 USB ADB Rescue Pause."
    ;;

disarm)
    disarm_overlay
    write_fails 0
    echo "OverlayFS disarmed. Ready for clean stock reboot."
    ;;

*)
    echo "Usage: stinger_bootguard.sh {preboot|rescue|boot_ok|status|hold|resume|clear|force|disarm}"
    exit 1
    ;;
esac
exit 0
