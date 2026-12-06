package com.xtremission.stingerlauncher;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.AudioManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.KeyEvent;
import android.widget.Toast;

public class AppLauncher {
    private static final String TAG = "StingerLauncher";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile boolean sQuickstepWarmed = false;

    public static boolean launchPackage(Context ctx, String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        HudOverlayService.closeShade(ctx);
        PackageManager pm = ctx.getPackageManager();
        Intent intent = pm.getLaunchIntentForPackage(pkg);
        if (intent == null) {
            return false;
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
                | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        try {
            ctx.startActivity(intent);
            return true;
        } catch (Exception e) {
            Log.e(TAG, "Failed launching " + pkg, e);
            return false;
        }
    }

    public static boolean launchAdjacent(Context ctx, String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        HudOverlayService.closeShade(ctx);
        PackageManager pm = ctx.getPackageManager();
        Intent intent = pm.getLaunchIntentForPackage(pkg);
        if (intent == null) return false;
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT
                | Intent.FLAG_ACTIVITY_MULTIPLE_TASK);
        try {
            ctx.startActivity(intent);
            return true;
        } catch (Exception e) {
            Log.e(TAG, "Failed adjacent launch " + pkg, e);
            return false;
        }
    }

    public static void ensureQuickstepSplitHost(Context ctx, String leftPkg, String rightPkg) {
        ensureQuickstepSplitHost(ctx, leftPkg, rightPkg, null);
    }

    public static void ensureQuickstepSplitHost(Context ctx, String leftPkg, String rightPkg, Runnable onReady) {
        final Context app = ctx.getApplicationContext();
        final boolean ownsCurtain = (onReady == null);

        // Fast path (for manual button taps): QuickstepLauncher might still be alive right now.
        // Try sending split.two.screen directly first; if split activates within 450ms -> zero flash!
        // If QuickstepLauncher was destroyed in the background, automatically wake it behind a clean dark curtain.
        if (ownsCurtain && sQuickstepWarmed) {
            final long probeStart = SystemClock.uptimeMillis();
            sendNativeSplitBroadcast(app, leftPkg, rightPkg);
            MAIN.postDelayed(() -> {
                StingerAccessibilityService acc = StingerAccessibilityService.getInstance();
                boolean activated = acc != null
                        && acc.isSplitScreenActive()
                        && (acc.wasPackageActivatedSince(leftPkg, probeStart)
                        || acc.wasPackageActivatedSince(rightPkg, probeStart));
                if (activated) {
                    Log.i(TAG, "Fast-path split.two.screen succeeded without Quickstep wake");
                } else {
                    Log.w(TAG, "QuickstepLauncher receiver inactive (evicted in background) -> waking split host");
                    sQuickstepWarmed = false;
                    wakeQuickstepAndSplit(app, leftPkg, rightPkg, null, true);
                }
            }, 450);
            return;
        }

        wakeQuickstepAndSplit(app, leftPkg, rightPkg, onReady, ownsCurtain);
    }

    private static void wakeQuickstepAndSplit(Context ctx, String leftPkg, String rightPkg, Runnable onReady, boolean ownsCurtain) {
        // Cover screen cleanly while QuickstepLauncher.onCreate() registers its split.two.screen receiver
        if (ownsCurtain) {
            HudOverlayService.showQuickCurtain(ctx, "LAUNCHING SPLIT SCREEN...", 6000L);
        }
        try {
            Intent qs = new Intent();
            qs.setClassName("com.android.launcher3", "com.android.launcher3.uioverrides.QuickstepLauncher");
            qs.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_NO_ANIMATION
                    | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS);
            ctx.startActivity(qs);
            sQuickstepWarmed = true;
        } catch (Exception e) {
            Log.w(TAG, "Could not wake QuickstepLauncher split host: " + e.getMessage());
            sendNativeSplitBroadcast(ctx, leftPkg, rightPkg);
            MAIN.postDelayed(() -> {
                if (onReady != null) onReady.run();
                if (ownsCurtain) HudOverlayService.hideCurtain(ctx);
            }, 1000);
            return;
        }

        // Wait until QuickstepLauncher finishes onCreate() and registers Launcher$22 (typically 500-1500ms).
        // Poll accessibility top package every 150ms up to 2.8s, fire split.two.screen, verify split took foreground,
        // retry once if needed, and lift the curtain cleanly!
        final long startMs = SystemClock.uptimeMillis();
        final Runnable[] poller = new Runnable[1];
        poller[0] = () -> {
            long elapsed = SystemClock.uptimeMillis() - startMs;
            StingerAccessibilityService acc = StingerAccessibilityService.getInstance();
            String top = (acc != null) ? acc.getCurrentTopPackage() : "";
            boolean hostReady = "com.android.launcher3".equals(top) && elapsed >= 500;
            boolean timedOut = elapsed >= 2800;

            if (hostReady || timedOut) {
                MAIN.postDelayed(() -> {
                    final long bcastTs = SystemClock.uptimeMillis();
                    sendNativeSplitBroadcast(ctx, leftPkg, rightPkg);
                    waitForSplitForeground(ctx, leftPkg, rightPkg, bcastTs, false, onReady, ownsCurtain);
                }, 320);
            } else {
                MAIN.postDelayed(poller[0], 150);
            }
        };
        MAIN.postDelayed(poller[0], 300);
    }

    private static void waitForSplitForeground(
            Context ctx, String leftPkg, String rightPkg,
            long bcastTs, boolean retried, Runnable onReady, boolean ownsCurtain) {
        final Runnable[] check = new Runnable[1];
        check[0] = () -> {
            long elapsed = SystemClock.uptimeMillis() - bcastTs;
            StingerAccessibilityService acc = StingerAccessibilityService.getInstance();
            String cur = (acc != null) ? acc.getCurrentTopPackage() : "";
            boolean targetActivated = acc != null
                    && (acc.wasPackageActivatedSince(leftPkg, bcastTs)
                    || acc.wasPackageActivatedSince(rightPkg, bcastTs));
            boolean inSplit = !"com.android.launcher3".equals(cur)
                    && (targetActivated || (acc != null && acc.isSplitScreenActive()));

            if (inSplit && elapsed >= 550) {
                Log.i(TAG, "Split-screen verified active in " + elapsed + "ms (top=" + cur + ")");
                if (onReady != null) onReady.run();
                if (ownsCurtain) HudOverlayService.hideCurtain(ctx);
                return;
            }
            if (!retried && elapsed >= 1200) {
                Log.w(TAG, "Split not yet foreground after " + elapsed + "ms (top=" + cur + "); retrying broadcast");
                long retryTs = SystemClock.uptimeMillis();
                sendNativeSplitBroadcast(ctx, leftPkg, rightPkg);
                waitForSplitForeground(ctx, leftPkg, rightPkg, retryTs, true, onReady, ownsCurtain);
                return;
            }
            if (elapsed >= 1800) {
                if (onReady != null) onReady.run();
                if (ownsCurtain) HudOverlayService.hideCurtain(ctx);
                return;
            }
            MAIN.postDelayed(check[0], 200);
        };
        MAIN.postDelayed(check[0], 350);
    }

    private static void sendNativeSplitBroadcast(Context ctx, String leftPkg, String rightPkg) {
        Log.i(TAG, "Broadcasting native split.two.screen: left=" + leftPkg + " right=" + rightPkg);
        Intent split = new Intent("com.android.intent.ext.main.split.two.screen");
        split.putExtra("setting_key_split_screen_l", leftPkg);
        split.putExtra("setting_key_split_screen_r", rightPkg);
        ctx.sendBroadcast(split);
    }

    public static void toggleSplitScreen(Context ctx) {
        // Native com.android.intent.ext.main.open.splitscreen is a protected system broadcast (Permission Denial).
        // Open Stinger's native fullscreen Split Picker Menu instead so the driver can split ANY 2 apps reliably!
        HudOverlayService.openSplitPicker(ctx);
    }

    public static void launchSplitPair(Context ctx, String leftPkg, String rightPkg) {
        launchSplitPair(ctx, leftPkg, rightPkg, null);
    }

    public static void launchSplitPair(Context ctx, String leftPkg, String rightPkg, Runnable onReady) {
        HudOverlayService.closeShade(ctx);
        PackageManager pm = ctx.getPackageManager();
        boolean leftOk = ConfigStore.isInstalled(pm, leftPkg);
        boolean rightOk = ConfigStore.isInstalled(pm, rightPkg);
        if (!leftOk && !rightOk) {
            if (onReady == null) {
                Toast.makeText(ctx, "Split apps not installed yet", Toast.LENGTH_SHORT).show();
            } else {
                onReady.run();
            }
            return;
        }
        if (leftOk && !rightOk) {
            launchPackage(ctx, leftPkg);
            if (onReady != null) MAIN.postDelayed(onReady, 1000);
            return;
        }
        if (!leftOk) {
            launchPackage(ctx, rightPkg);
            if (onReady != null) MAIN.postDelayed(onReady, 1000);
            return;
        }

        // Native Tbox Android 15 dual-pane split via SdLauncher3's SplitScreenManager
        // (hidden behind fullscreen Stinger loading video so stock launcher never flashes!)
        ensureQuickstepSplitHost(ctx, leftPkg, rightPkg, onReady);
    }

    public static void sendMediaKey(Context ctx, int keyCode, String targetPackage) {
        AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        int effectiveCode = keyCode;
        if (keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE && am != null) {
            // Use explicit idempotent PLAY or PAUSE so it can never toggle back on itself
            effectiveCode = am.isMusicActive()
                    ? KeyEvent.KEYCODE_MEDIA_PAUSE
                    : KeyEvent.KEYCODE_MEDIA_PLAY;
        }

        long now = SystemClock.uptimeMillis();
        KeyEvent down = new KeyEvent(now, now, KeyEvent.ACTION_DOWN, effectiveCode, 0);
        KeyEvent up = new KeyEvent(now, now + 40, KeyEvent.ACTION_UP, effectiveCode, 0);

        // Dispatch ONCE via AudioManager to the active MediaSession (prevents double-fire on Pause/Next/Prev!).
        // Only fall back to targeted broadcast for idempotent KEYCODE_MEDIA_PLAY when waking a cold player.
        if (am != null) {
            am.dispatchMediaKeyEvent(down);
            am.dispatchMediaKeyEvent(up);
            if (effectiveCode == KeyEvent.KEYCODE_MEDIA_PLAY
                    && targetPackage != null && !targetPackage.isEmpty()) {
                MAIN.postDelayed(() -> {
                    if (!am.isMusicActive()) {
                        sendTargetedMediaBroadcast(ctx, KeyEvent.KEYCODE_MEDIA_PLAY, targetPackage);
                    }
                }, 250);
            }
        } else if (targetPackage != null && !targetPackage.isEmpty()) {
            sendTargetedMediaBroadcast(ctx, effectiveCode, targetPackage);
        }
    }

    private static void sendTargetedMediaBroadcast(Context ctx, int keyCode, String targetPackage) {
        try {
            long now = SystemClock.uptimeMillis();
            KeyEvent down = new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0);
            KeyEvent up = new KeyEvent(now, now + 40, KeyEvent.ACTION_UP, keyCode, 0);

            Intent bDown = new Intent(Intent.ACTION_MEDIA_BUTTON);
            bDown.setPackage(targetPackage);
            bDown.putExtra(Intent.EXTRA_KEY_EVENT, down);
            ctx.sendBroadcast(bDown);

            Intent bUp = new Intent(Intent.ACTION_MEDIA_BUTTON);
            bUp.setPackage(targetPackage);
            bUp.putExtra(Intent.EXTRA_KEY_EVENT, up);
            ctx.sendBroadcast(bUp);
        } catch (Exception e) {
            Log.w(TAG, "Targeted media broadcast failed: " + e.getMessage());
        }
    }

    public static void resumeSpotifyWithRetry(Context ctx) {
        AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        int[] delays = new int[]{1200, 3000, 5500};
        for (int delay : delays) {
            MAIN.postDelayed(() -> {
                if (am != null && am.isMusicActive()) {
                    Log.i(TAG, "Spotify/music already playing, skipping retry");
                    return;
                }
                Log.i(TAG, "Sending targeted PLAY to Spotify");
                sendMediaKey(ctx, KeyEvent.KEYCODE_MEDIA_PLAY, "com.spotify.music");
            }, delay);
        }
    }

    public static void resetAudioToHiFi(Context ctx, boolean showToast) {
        AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return;
        try {
            int before = am.getMode();
            am.stopBluetoothSco();
            am.setBluetoothScoOn(false);
            am.setMode(AudioManager.MODE_NORMAL);
            am.setSpeakerphoneOn(false);
            Log.i(TAG, "Reset AudioManager mode " + before + " -> MODE_NORMAL");
            if (showToast) {
                Toast.makeText(ctx, "Audio reset to Hi-Fi (MODE_NORMAL)", Toast.LENGTH_SHORT).show();
            }
        } catch (Exception e) {
            Log.e(TAG, "Audio reset failed", e);
        }
    }

    public static void returnToKiaOem(Context ctx) {
        try {
            Intent i = new Intent("com.android.intent.ICON_AUTO_OEM");
            ctx.sendBroadcast(i);
        } catch (Exception e) {
            Log.w(TAG, "OEM broadcast failed", e);
        }
        try {
            Intent i2 = ctx.getPackageManager().getLaunchIntentForPackage("com.suding.speedplay");
            if (i2 != null) {
                i2.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(i2);
            }
        } catch (Exception ignored) {}
    }

    public static void openTboxSettings(Context ctx) {
        if (!launchPackage(ctx, "com.suding.settings")) {
            Intent i = new Intent(android.provider.Settings.ACTION_SETTINGS);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
        }
    }
}
