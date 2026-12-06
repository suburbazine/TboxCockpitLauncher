package com.xtremission.stingerlauncher;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

public class BootReceiver extends BroadcastReceiver {
    private static final String TAG = "StingerBootRx";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        Log.i(TAG, "Received action: " + action);
        if (Intent.ACTION_LOCKED_BOOT_COMPLETED.equals(action)) {
            HudOverlayService.start(context);
            BootSequencer.runOnceAfterBoot(context);
        } else if (Intent.ACTION_USER_UNLOCKED.equals(action) || Intent.ACTION_BOOT_COMPLETED.equals(action)) {
            HudOverlayService.reload(context);
            BootSequencer.runOnceAfterBoot(context);
        } else if ("com.xtremission.stingerlauncher.RUN_BOOT_SEQ".equals(action)) {
            HudOverlayService.start(context);
            BootSequencer.runNow(context, false);
        } else if ("com.xtremission.stingerlauncher.RELOAD_CONFIG".equals(action)) {
            HudOverlayService.reload(context);
        } else if ("com.xtremission.stingerlauncher.GPS_PAUSE".equals(action)) {
            HudOverlayService.pauseGpsBridge(context);
        } else if ("com.xtremission.stingerlauncher.GPS_RESUME".equals(action)) {
            HudOverlayService.resumeGpsBridge(context);
        } else if ("com.xtremission.stingerlauncher.GPS_STATUS".equals(action)) {
            HudOverlayService.logGpsStatus(context);
        }
    }
}
