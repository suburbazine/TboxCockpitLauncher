#!/system/bin/sh
# Stinger AltAudio wrapper for stock /system/bin/sd-reverse.sh (Carlinkit Tbox Ultra X21-SC162-4)
# Identical to stock except sdCarplaySvc loads libstinger_alt_audio.so via LD_PRELOAD
# unless /data/local/tmp/stinger_alt_audio_disable exists.

#############################################
CHANNEL=sd_msm6350
EXE_PATH=/system/bin/
ALT_SHIM=/system/lib/libstinger_alt_audio.so
#############################################
logcat -G 20m
time=`getprop persist.sd.reverse.delay`
sleep $time
log -t sd-reverse -p i "sd-reverse sleep $time"

qpdata_frame=`cat /sys/devices/platform/soc/soc:qpdata_driver/qpdata_frame`
setprop ro.sd.qpdata_frame "$qpdata_frame"

disable_sdcarplay=`getprop persist.sdcarplay.reverse.disable`
product_mode=`cat /sys/devices/platform/soc/soc:qpdata_driver/cp_aa`
if [ $disable_sdcarplay = "1" ];then
setprop persist.carplay.auto 0
setprop persist.vendor.usb.config "diag,serial_cdev,rmnet,dpl,qdss,adb"
setprop vendor.qcom.main.start 1
echo 1132  > /sys/class/gpio/export
echo out > /sys/class/gpio/gpio1132/direction
echo 0   > /sys/class/gpio/gpio1132/value
sleep 1
echo "host" > /sys/devices/platform/soc/a600000.ssusb/mode
sleep 1
echo "peripheral" > /sys/devices/platform/soc/a600000.ssusb/mode
adb.sh
while true
do
	sleep 2
done
fi

gps=`getprop persist.local_car.gps`
if [ "$gps" ];then
    echo "no empty"
else
    echo "empty default use local gps data"
    setprop persist.local_car.gps 1
    setprop persist.origin_car.gps 0
fi

if [ $product_mode = "2000" ];then
	setprop persist.carplay.auto 2
	setprop persist.vendor.usb.config "autoReverseTemp"
	insmod /system/lib/modules/snd-aloop.ko
	$EXE_PATH/sd_mdnsd&
	$EXE_PATH/sdAutoReverse -c $CHANNEL
else
	setprop persist.carplay.auto 1
	setprop persist.vendor.usb.config "appleSvcTemp"
	setprop sys.suding.reverse.multi.touch 1
	insmod /system/lib/modules/usb_f_sd_ptp.ko
	insmod /system/lib/modules/usb_f_sd_hid.ko
	insmod /system/lib/modules/usb_f_sd_mux.ko
	insmod /system/lib/modules/usb_f_sd_uac1.ko
	insmod /system/lib/modules/usb_f_sd_vsc.ko

	mkdir /config/usb_gadget/g1/functions/ptp_sd.usb0
	mkdir /config/usb_gadget/g1/functions/audio_sd.usb0
	mkdir /config/usb_gadget/g1/functions/hid_sd.usb0
	mkdir /config/usb_gadget/g1/functions/mux_sd.usb0
	mkdir /config/usb_gadget/g1/functions/vsc_sd.usb0
	mkdir /config/usb_gadget/g1/configs/b.2 0770
	mkdir /config/usb_gadget/g1/configs/b.2/strings/0x409 0770
	mkdir /config/usb_gadget/g1/configs/b.3 0770
	mkdir /config/usb_gadget/g1/configs/b.3/strings/0x409 0770
	mkdir /config/usb_gadget/g1/configs/b.4 0770
	mkdir /config/usb_gadget/g1/configs/b.4/strings/0x409 0770

	echo "86364000">/proc/sys/net/core/rmem_max
	echo '1' > /config/usb_gadget/g1/configs/b.1/MaxPower

	$EXE_PATH/sd_mdnsd&
	if [ -f "$ALT_SHIM" ] && [ ! -f /dev/.stinger_safe_mode ] && [ ! -f /data/local/tmp/stinger_alt_audio_disable ]; then
		log -t StingerAltAudio -p i "Launching sdCarplaySvc with LD_PRELOAD=$ALT_SHIM"
		LD_PRELOAD="$ALT_SHIM" $EXE_PATH/sdCarplaySvc -c $CHANNEL
	else
		$EXE_PATH/sdCarplaySvc -c $CHANNEL
	fi
fi
