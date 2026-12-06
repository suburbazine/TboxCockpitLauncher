package com.xtremission.stingerlauncher;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.UserManager;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;

public class BootSequencer {
    private static final String TAG = "StingerBootSeq";
    public static final String ACTION_BOOT_SEQ_DONE = "com.xtremission.stingerlauncher.BOOT_SEQ_DONE";
    private static final long COLD_BOOT_UPTIME_WINDOW_MS = 180_000L;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile boolean sBootStarted = false;
    private static volatile boolean sBootSequenceLaunched = false;
    private static volatile boolean sBootFinished = false;
    private static volatile boolean sDeferredSpotifyResume = false;
    private static volatile Context sWaitingCtx = null;

    private static final Runnable UNLOCK_POLLER = () -> {
        Context c = sWaitingCtx;
        if (c != null && !sBootSequenceLaunched && !sBootFinished) {
            runOnceAfterBoot(c);
        }
    };

    public static boolean isUserUnlocked(Context ctx) {
        try {
            UserManager um = (UserManager) ctx.getSystemService(Context.USER_SERVICE);
            return um == null || um.isUserUnlocked();
        } catch (Exception e) {
            return false;
        }
    }

    public static boolean isBootLoadingActive(Context ctx) {
        if (sBootFinished) return false;
        if (SystemClock.elapsedRealtime() >= COLD_BOOT_UPTIME_WINDOW_MS) return false;
        try {
            if (ctx != null && BrandTheme.MODE_OFF.equals(BrandTheme.normalizeBootMediaMode(ConfigStore.load(ctx).bootMediaMode))) {
                return false;
            }
        } catch (Exception ignored) {}
        return true;
    }

    public static boolean isBootFinished() {
        return sBootFinished;
    }

    public static void runOnceAfterBoot(Context ctx) {
        if (ctx == null || sBootFinished) return;
        Context app = ctx.getApplicationContext();

        if (SystemClock.elapsedRealtime() > COLD_BOOT_UPTIME_WINDOW_MS) {
            sBootFinished = true;
            Log.i(TAG, "Uptime > 180s, skipping automatic boot sequence (can run manually from HUD)");
            return;
        }

        // Immediately raise the fullscreen boot loading media (unless disabled) so the half-loaded Home Menu is never visible
        if (!sBootStarted) {
            sBootStarted = true;
            ConfigStore earlyCfg = ConfigStore.load(app);
            if (!BrandTheme.MODE_OFF.equals(BrandTheme.normalizeBootMediaMode(earlyCfg.bootMediaMode))) {
                Log.i(TAG, "Cold boot detected (uptime=" + SystemClock.elapsedRealtime() + "ms) -> starting fullscreen startup media (" + earlyCfg.bootMediaMode + ")");
                HudOverlayService.showBootVideo(app, earlyCfg.bootMediaAudio, true, 28_000L);
            } else {
                Log.i(TAG, "Cold boot detected -> startup media disabled (OFF)");
            }
        }

        // Do not query PackageManager or mark sequence launched while in Direct Boot (user apps invisible!)
        if (!isUserUnlocked(app)) {
            Log.i(TAG, "User storage still locked (Direct Boot) -> holding loading video until USER_UNLOCKED");
            sWaitingCtx = app;
            MAIN.removeCallbacks(UNLOCK_POLLER);
            MAIN.postDelayed(UNLOCK_POLLER, 400);
            return;
        }

        if (sBootSequenceLaunched) return;
        sBootSequenceLaunched = true;
        sWaitingCtx = null;
        MAIN.removeCallbacks(UNLOCK_POLLER);

        Log.i(TAG, "User unlocked (uptime=" + SystemClock.elapsedRealtime() + "ms) -> starting deterministic boot staging behind loading video");
        HudOverlayService.reload(app);
        runInternal(app, true, true);
    }

    public static void runNow(Context ctx, boolean respectInitialDelay) {
        if (ctx == null) return;
        runInternal(ctx.getApplicationContext(), respectInitialDelay, false);
    }

    private static void runInternal(Context ctx, boolean respectInitialDelay, boolean isColdBoot) {
        ConfigStore cfg = ConfigStore.load(ctx);
        cfg.save(ctx);
        PackageManager pm = ctx.getPackageManager();
        if (cfg.audioGuardEnabled) {
            AppLauncher.resetAudioToHiFi(ctx, false);
        }

        // Ensure fullscreen loading media covers all app staging cleanly (unless mode is OFF)
        boolean startupMediaEnabled = !BrandTheme.MODE_OFF.equals(BrandTheme.normalizeBootMediaMode(cfg.bootMediaMode));
        if (startupMediaEnabled) {
            if (isColdBoot) {
                HudOverlayService.showBootVideo(ctx, cfg.bootMediaAudio, true, 28_000L);
            } else {
                HudOverlayService.showBootVideo(ctx, false, false, 15_000L);
            }
        }

        boolean spotifyInstalled = ConfigStore.isInstalled(pm, "com.spotify.music");
        boolean deferSpotifyAudio = isColdBoot && startupMediaEnabled && cfg.autoResumeSpotify && spotifyInstalled;
        sDeferredSpotifyResume = deferSpotifyAudio;

        int cursorMs = respectInitialDelay ? Math.max(500, cfg.bootInitialDelayMs) : 250;
        String leftPkg = cfg.getEffectiveSplitLeft(ctx);
        String rightPkg = cfg.getEffectiveSplitRight(ctx);

        // 1. Pre-warm Spotify behind the loading video so MediaSession & UI are ready immediately
        if (cfg.autoResumeSpotify && spotifyInstalled) {
            final int startAt = cursorMs;
            final boolean resumeNow = !deferSpotifyAudio;
            MAIN.postDelayed(() -> {
                Log.i(TAG, "[BootSeq] Pre-warming Spotify (resumeNow=" + resumeNow + ")");
                AppLauncher.launchPackage(ctx, "com.spotify.music");
                if (resumeNow) {
                    AppLauncher.resumeSpotifyWithRetry(ctx);
                }
            }, startAt);
            cursorMs += 1500;
        }

        // 2. Stage any other autoStart apps (Module Master V2, Sunnylink, etc.) behind the loading video
        List<ConfigStore.AppSlot> extras = new ArrayList<>();
        for (ConfigStore.AppSlot slot : cfg.railApps) {
            if (!slot.autoStart) continue;
            if (!ConfigStore.isInstalled(pm, slot.packageName)) continue;
            if (slot.packageName.equals(leftPkg) || slot.packageName.equals(rightPkg) || slot.packageName.equals("com.spotify.music")) {
                continue;
            }
            extras.add(slot);
        }
        for (ConfigStore.AppSlot slot : extras) {
            final String pkg = slot.packageName;
            final int startAt = cursorMs;
            MAIN.postDelayed(() -> {
                Log.i(TAG, "[BootSeq] Auto-starting background/rail app: " + pkg);
                AppLauncher.launchPackage(ctx, pkg);
            }, startAt);
            cursorMs += Math.max(800, slot.bootDelayMs);
        }

        // 3. Final landing screen: programmed Split Left | Split Right pair
        if (cfg.autoSplitOnBoot && leftPkg != null && rightPkg != null && !leftPkg.equals(rightPkg)) {
            final int splitAt = cursorMs;
            final String l = leftPkg;
            final String r = rightPkg;
            MAIN.postDelayed(() -> {
                Log.i(TAG, "[BootSeq] Landing into split-screen: " + l + " | " + r);
                AppLauncher.launchSplitPair(ctx, l, r, () -> markBootStagingComplete(ctx, isColdBoot));
            }, splitAt);
        } else if (leftPkg != null) {
            final int launchAt = cursorMs;
            final String l = leftPkg;
            MAIN.postDelayed(() -> {
                AppLauncher.launchPackage(ctx, l);
                MAIN.postDelayed(() -> markBootStagingComplete(ctx, isColdBoot), 1200);
            }, launchAt);
        } else {
            final int doneAt = cursorMs + 600;
            MAIN.postDelayed(() -> markBootStagingComplete(ctx, isColdBoot), doneAt);
        }
    }

    private static void markBootStagingComplete(Context ctx, boolean isColdBoot) {
        Log.i(TAG, "[BootSeq] Staging complete (coldBoot=" + isColdBoot + ") -> notifying Home & signaling loading video ready");
        sBootFinished = true;
        notifyHomeBootDone(ctx);
        HudOverlayService.markBootReady(ctx);
    }

    public static void onCurtainDismissed(Context ctx) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext();
        if (!sBootFinished && isUserUnlocked(app)) {
            sBootFinished = true;
        }
        notifyHomeBootDone(app);
        if (sDeferredSpotifyResume) {
            sDeferredSpotifyResume = false;
            Log.i(TAG, "[BootSeq] Loading video dismissed -> resuming Spotify playback cleanly");
            AppLauncher.resumeSpotifyWithRetry(app);
        }
    }

    private static void notifyHomeBootDone(Context ctx) {
        try {
            Intent done = new Intent(ACTION_BOOT_SEQ_DONE);
            done.setPackage(ctx.getPackageName());
            ctx.sendBroadcast(done);
        } catch (Exception ignored) {}
    }
}
