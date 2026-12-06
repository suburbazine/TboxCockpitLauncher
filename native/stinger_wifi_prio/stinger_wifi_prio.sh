#!/system/bin/sh
if [ -f /dev/.stinger_safe_mode ]; then exit 0; fi
# stinger_wifi_prio.sh - Keeps your preferred home Wi-Fi network as top priority
# whenever it is in usable range (>= -78 dBm), even while connected to a stronger
# in-car hotspot.
#
# Configure your preferred SSID via:
#   setprop persist.stinger.home_wifi_ssid "YourHomeSSID"
# Zero hardcoded credentials: reads the already-saved PSK directly from Android's
# WifiConfigStore.xml in memory only at the moment a switch is required.

TARGET_SSID="$(getprop persist.stinger.home_wifi_ssid 2>/dev/null)"
MIN_RSSI=-78
STORE="/data/misc/apexdata/com.android.wifi/WifiConfigStore.xml"
LOG_TAG="StingerWifiPrio"

if [ -z "$TARGET_SSID" ]; then
    log -t "$LOG_TAG" -p i "persist.stinger.home_wifi_ssid not set; Wi-Fi priority steering idle."
    exit 0
fi

log_i() {
    log -t "$LOG_TAG" -p i "$1"
}

# Wait for WifiService to come online after boot
while true; do
    if cmd wifi status >/dev/null 2>&1; then
        break
    fi
    sleep 3
done

# Allow Android's native WifiNetworkSelector to evaluate higher-priority networks
# even while already associated with a strong in-car hotspot.
cmd wifi set-network-selection-config disabled disabled -a 1 >/dev/null 2>&1
log_i "Initialized: target='$TARGET_SSID' min_rssi=${MIN_RSSI}dBm (sufficiency check disabled)"

# Read saved PreSharedKey for TARGET_SSID directly from Android's WifiConfigStore.xml
get_saved_psk() {
    awk -v target="$TARGET_SSID" '
        /<Network>/ { in_net=1; matched=0; psk="" }
        in_net && index($0, "name=\"SSID\">&quot;" target "&quot;") > 0 { matched=1 }
        in_net && index($0, "name=\"PreSharedKey\"") > 0 {
            line=$0
            sub(/.*name="PreSharedKey">/, "", line)
            sub(/<\/string>.*/, "", line)
            gsub(/^&quot;|&quot;$/, "", line)
            gsub(/&amp;/, "\\&", line)
            gsub(/&lt;/, "<", line)
            gsub(/&gt;/, ">", line)
            gsub(/&apos;/, "\047", line)
            gsub(/&quot;/, "\"", line)
            psk=line
        }
        /<\/Network>/ {
            if (in_net && matched && psk != "") {
                print psk
                exit
            }
            in_net=0
        }
    ' "$STORE" 2>/dev/null
}

# Return strongest visible RSSI (integer dBm) for TARGET_SSID from latest scan results, or empty
get_target_best_rssi() {
    cmd wifi list-scan-results 2>/dev/null | awk -v target="$TARGET_SSID" '
        NR > 1 {
            # Columns: BSSID  Freq  RSSI(0:RSSI)  Age(sec)  SSID...  [Flags]
            # Extract integer RSSI before "("
            rssi=$3
            sub(/\(.*/, "", rssi)
            if (rssi !~ /^-[0-9]+$/) next
            # Match exact SSID between Age ($4) and Flags ([...)
            line=$0
            sub(/^[ \t]*[^ \t]+[ \t]+[^ \t]+[ \t]+[^ \t]+[ \t]+[^ \t]+[ \t]+/, "", line)
            sub(/[ \t]+\[.*$/, "", line)
            sub(/[ \t]+$/, "", line)
            if (line == target) {
                v = rssi + 0
                if (!found || v > best) {
                    best = v
                    found = 1
                }
            }
        }
        END {
            if (found) print best
        }
    '
}

scan_ticks=0
last_switch_epoch=0

while true; do
    status_out="$(cmd wifi status 2>/dev/null)"

    # If Wi-Fi is disabled, do nothing
    case "$status_out" in
        *"Wifi is disabled"*)
            sleep 30
            continue
            ;;
    esac

    # Already on target SSID -> 0% idle overhead, no disruption
    case "$status_out" in
        *"Wifi is connected to \"$TARGET_SSID\""*)
            scan_ticks=0
            sleep 25
            continue
            ;;
    esac

    # Not currently on target SSID: periodically trigger a fresh scan when needed
    scan_ticks=$((scan_ticks + 1))
    if [ $((scan_ticks % 2)) -eq 1 ]; then
        cmd wifi start-scan >/dev/null 2>&1
        sleep 3
    fi

    best_rssi="$(get_target_best_rssi)"
    if [ -n "$best_rssi" ] && [ "$best_rssi" -ge "$MIN_RSSI" ]; then
        now_epoch="$(date +%s)"
        elapsed=$((now_epoch - last_switch_epoch))
        # 45s cooldown between switch attempts to prevent flapping if AP is rebooting
        if [ "$elapsed" -ge 45 ]; then
            psk="$(get_saved_psk)"
            if [ -n "$psk" ]; then
                log_i "Detected '$TARGET_SSID' at ${best_rssi} dBm while on another network -> steering to '$TARGET_SSID'"
                cmd wifi connect-network "$TARGET_SSID" wpa2 "$psk" -r auto >/dev/null 2>&1
                psk=""
                last_switch_epoch="$now_epoch"
                sleep 12
                continue
            else
                log_i "Detected '$TARGET_SSID' at ${best_rssi} dBm, but no saved PSK found in WifiConfigStore"
            fi
        fi
    fi

    sleep 15
done
