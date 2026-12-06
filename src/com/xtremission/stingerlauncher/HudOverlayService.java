package com.xtremission.stingerlauncher;

import android.Manifest;
import android.app.ActivityManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.content.res.AssetFileDescriptor;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.ImageDecoder;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.AnimatedImageDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.AudioRecordingConfiguration;
import android.media.MediaPlayer;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.TransportInfo;
import android.net.Uri;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.os.UserManager;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.GridLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;

public class HudOverlayService extends Service {
    private static final String TAG = "StingerHud";
    private static final String CHANNEL_ID = "stinger_hud_channel";
    public static final String ACTION_RELOAD = "com.xtremission.stingerlauncher.HUD_RELOAD";
    public static final String ACTION_TOGGLE_RAIL = "com.xtremission.stingerlauncher.HUD_TOGGLE_RAIL";
    public static final String ACTION_OPEN_SHADE = "com.xtremission.stingerlauncher.HUD_OPEN_SHADE";
    public static final String ACTION_CLOSE_SHADE = "com.xtremission.stingerlauncher.HUD_CLOSE_SHADE";
    public static final String ACTION_OPEN_SPLIT_PICKER = "com.xtremission.stingerlauncher.HUD_OPEN_SPLIT_PICKER";
    public static final String ACTION_OPEN_APPS_SWITCHER = "com.xtremission.stingerlauncher.HUD_OPEN_APPS_SWITCHER";
    public static final String ACTION_SHOW_CURTAIN = "com.xtremission.stingerlauncher.HUD_SHOW_CURTAIN";
    public static final String ACTION_HIDE_CURTAIN = "com.xtremission.stingerlauncher.HUD_HIDE_CURTAIN";
    public static final String ACTION_BOOT_READY = "com.xtremission.stingerlauncher.HUD_BOOT_READY";
    public static final String ACTION_TOGGLE_ADB = "com.xtremission.stingerlauncher.HUD_TOGGLE_ADB";
    public static final String ACTION_IME_VISIBLE = "com.xtremission.stingerlauncher.HUD_IME_VISIBLE";
    public static final String ACTION_GPS_PAUSE = "com.xtremission.stingerlauncher.HUD_GPS_PAUSE";
    public static final String ACTION_GPS_RESUME = "com.xtremission.stingerlauncher.HUD_GPS_RESUME";
    public static final String ACTION_GPS_STATUS = "com.xtremission.stingerlauncher.HUD_GPS_STATUS";
    public static final String ACTION_OPEN_GPS_SHEET = "com.xtremission.stingerlauncher.HUD_OPEN_GPS_SHEET";
    public static final String ACTION_PREVIEW_BOOT_MEDIA = "com.xtremission.stingerlauncher.HUD_PREVIEW_BOOT_MEDIA";

    private WindowManager wm;
    private WindowManager activeOverlayWm;
    private boolean usingA11yOverlay = false;
    private AudioManager audioManager;
    private ConnectivityManager cm;
    private WifiManager wifiManager;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private ConfigStore cfg;
    private GpsBridgeManager gpsBridge;
    private GpsBridgeManager.Snapshot latestGpsSnapshot;

    // Persistent windows
    private View clockView;
    private WindowManager.LayoutParams clockLp;
    private TextView pillBackBtn;
    private TextView burgerIcon;
    private TextView clockText;
    private View audioDot;

    // Status bar GPS health dot (anchored top-right next to Wi-Fi symbol)
    private FrameLayout gpsDotContainer;
    private View gpsDotCircle;
    private WindowManager.LayoutParams gpsDotLp;

    private View railView;
    private WindowManager.LayoutParams railLp;
    private View topGestureStrip;
    private View shadeBackdrop;
    private TextView shadeGpsChip;
    private View splitPickerBackdrop;
    private View appsSwitcherBackdrop;
    private View gpsSheetBackdrop;
    private View curtainView;
    private WindowManager curtainWm;
    private MediaPlayer curtainPlayer;
    private AnimatedImageDrawable curtainAnimDrawable;
    private boolean curtainPlayAudio = false;
    private boolean curtainWaitForFirstPass = false;
    private boolean curtainBootReady = false;
    private boolean curtainPreviewMode = false;
    private boolean curtainHoldSatisfied = false;
    private int curtainPassCount = 0;
    private long curtainTapWindowStart = 0L;
    private int curtainTapCount = 0;

    private boolean shadeOpen = false;
    private boolean splitPickerOpen = false;
    private boolean appsSwitcherOpen = false;
    private boolean gpsSheetOpen = false;
    private boolean railExpanded = false;

    // Live view handles for the RaceBox GPS Sheet
    private TextView gpsSheetStatusBadge;
    private TextView gpsSheetDetailLine;
    private TextView gpsSheetRateLine;
    private TextView gpsSheetAlertBanner;
    private TextView gpsSheetBridgeBtn;
    private TextView gpsSheetRateBtn;
    private TextView gpsSheetFusedBtn;
    private TextView gpsSheetDotToggleBtn;
    private TextView gpsSheetDotPosText;
    private TextView gpsSheetScanBtn;
    private LinearLayout gpsSheetDevicesList;
    private boolean imeVisible = false;
    private boolean micActive = false;
    private int activeRecCount = 0;
    private boolean onHomeWifi = false;
    private boolean adbBootPulsed = false;
    private boolean networkCallbackRegistered = false;
    private final Runnable curtainTimeout = this::hideBootCurtain;
    private final Runnable curtainMinHoldComplete = this::onCurtainHoldElapsed;
    private final Runnable railAutoHide = () -> setRailExpanded(false);

    private final BroadcastReceiver timeReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent != null && Intent.ACTION_TIMEZONE_CHANGED.equals(intent.getAction())) {
                TimeZone.setDefault(null);
            }
            updateClockText();
        }
    };

    private final AudioManager.AudioRecordingCallback recordingCallback = new AudioManager.AudioRecordingCallback() {
        @Override
        public void onRecordingConfigChanged(List<AudioRecordingConfiguration> configs) {
            int count = (configs == null) ? 0 : configs.size();
            boolean wasActive = micActive;
            activeRecCount = count;
            micActive = count > 0;
            handler.post(() -> {
                updateAudioDot();
                if (wasActive && !micActive && cfg != null && cfg.audioGuardEnabled) {
                    // Wait 1.2s after mic closes; if mode leaked into IN_COMMUNICATION, restore Hi-Fi MODE_NORMAL
                    handler.postDelayed(() -> {
                        if (!micActive && audioManager != null && audioManager.getMode() != AudioManager.MODE_NORMAL) {
                            Log.w(TAG, "AudioGuard: detected leaked audio mode " + audioManager.getMode() + ", resetting to MODE_NORMAL");
                            AppLauncher.resetAudioToHiFi(HudOverlayService.this, false);
                            updateAudioDot();
                        }
                    }, 1200);
                }
            });
        }
    };

    public static void start(Context ctx) {
        Intent i = new Intent(ctx, HudOverlayService.class);
        try {
            ctx.startForegroundService(i);
        } catch (Exception e) {
            Log.e(TAG, "Failed to start HudOverlayService", e);
        }
    }

    public static void reload(Context ctx) {
        Intent i = new Intent(ctx, HudOverlayService.class);
        i.setAction(ACTION_RELOAD);
        try {
            ctx.startForegroundService(i);
        } catch (Exception ignored) {}
    }

    public static void toggleRail(Context ctx) {
        Intent i = new Intent(ctx, HudOverlayService.class);
        i.setAction(ACTION_TOGGLE_RAIL);
        try {
            ctx.startForegroundService(i);
        } catch (Exception ignored) {}
    }

    public static void closeShade(Context ctx) {
        Intent i = new Intent(ctx, HudOverlayService.class);
        i.setAction(ACTION_CLOSE_SHADE);
        try {
            ctx.startService(i);
        } catch (Exception ignored) {}
    }

    public static void openSplitPicker(Context ctx) {
        Intent i = new Intent(ctx, HudOverlayService.class);
        i.setAction(ACTION_OPEN_SPLIT_PICKER);
        try {
            ctx.startForegroundService(i);
        } catch (Exception ignored) {}
    }

    public static void showCurtain(Context ctx, String message) {
        showQuickCurtain(ctx, message, 6000L);
    }

    public static void showQuickCurtain(Context ctx, String message, long timeoutMs) {
        Intent i = new Intent(ctx, HudOverlayService.class);
        i.setAction(ACTION_SHOW_CURTAIN);
        i.putExtra("video_mode", false);
        i.putExtra("msg", message);
        i.putExtra("timeout_ms", timeoutMs);
        try {
            ctx.startForegroundService(i);
        } catch (Exception ignored) {}
    }

    public static void showBootVideo(Context ctx, boolean playAudio, boolean waitForFirstPass, long timeoutMs) {
        Intent i = new Intent(ctx, HudOverlayService.class);
        i.setAction(ACTION_SHOW_CURTAIN);
        i.putExtra("video_mode", true);
        i.putExtra("play_audio", playAudio);
        i.putExtra("wait_first_pass", waitForFirstPass);
        i.putExtra("timeout_ms", timeoutMs);
        try {
            ctx.startForegroundService(i);
        } catch (Exception ignored) {}
    }

    public static void markBootReady(Context ctx) {
        Intent i = new Intent(ctx, HudOverlayService.class);
        i.setAction(ACTION_BOOT_READY);
        try {
            ctx.startService(i);
        } catch (Exception ignored) {}
    }

    public static void hideCurtain(Context ctx) {
        Intent i = new Intent(ctx, HudOverlayService.class);
        i.setAction(ACTION_HIDE_CURTAIN);
        try {
            ctx.startService(i);
        } catch (Exception ignored) {}
    }

    public static void setImeVisible(Context ctx, boolean visible) {
        Intent i = new Intent(ctx, HudOverlayService.class);
        i.setAction(ACTION_IME_VISIBLE);
        i.putExtra("visible", visible);
        try {
            ctx.startService(i);
        } catch (Exception ignored) {}
    }

    public static void pauseGpsBridge(Context ctx) {
        Intent i = new Intent(ctx, HudOverlayService.class);
        i.setAction(ACTION_GPS_PAUSE);
        try {
            ctx.startService(i);
        } catch (Exception ignored) {}
    }

    public static void resumeGpsBridge(Context ctx) {
        Intent i = new Intent(ctx, HudOverlayService.class);
        i.setAction(ACTION_GPS_RESUME);
        try {
            ctx.startForegroundService(i);
        } catch (Exception ignored) {}
    }

    public static void logGpsStatus(Context ctx) {
        Intent i = new Intent(ctx, HudOverlayService.class);
        i.setAction(ACTION_GPS_STATUS);
        try {
            ctx.startService(i);
        } catch (Exception ignored) {}
    }

    public static void openGpsSheet(Context ctx) {
        Intent i = new Intent(ctx, HudOverlayService.class);
        i.setAction(ACTION_OPEN_GPS_SHEET);
        try {
            ctx.startForegroundService(i);
        } catch (Exception ignored) {}
    }

    public static void previewBootMedia(Context ctx) {
        Intent i = new Intent(ctx, HudOverlayService.class);
        i.setAction(ACTION_PREVIEW_BOOT_MEDIA);
        try {
            ctx.startForegroundService(i);
        } catch (Exception ignored) {}
    }

    private final ConnectivityManager.NetworkCallback wifiCallback =
            new ConnectivityManager.NetworkCallback(ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO) {
                @Override
                public void onAvailable(Network network) {
                    handler.postDelayed(() -> evaluateCurrentWifi(network, null, null), 800);
                }

                @Override
                public void onCapabilitiesChanged(Network network, NetworkCapabilities nc) {
                    handler.post(() -> evaluateCurrentWifi(network, nc, null));
                }

                @Override
                public void onLinkPropertiesChanged(Network network, LinkProperties lp) {
                    handler.post(() -> evaluateCurrentWifi(network, null, lp));
                }

                @Override
                public void onLost(Network network) {
                    handler.post(() -> handleWifiState(false, "disconnected"));
                }
            };

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        TimeZone.setDefault(null);
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        audioManager = (AudioManager) getSystemService(AUDIO_SERVICE);
        cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        wifiManager = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        cfg = ConfigStore.load(this);

        startForegroundNotification();

        IntentFilter tf = new IntentFilter();
        tf.addAction(Intent.ACTION_TIME_TICK);
        tf.addAction(Intent.ACTION_TIME_CHANGED);
        tf.addAction(Intent.ACTION_TIMEZONE_CHANGED);
        registerReceiver(timeReceiver, tf);

        if (audioManager != null) {
            try {
                audioManager.registerAudioRecordingCallback(recordingCallback, handler);
            } catch (Exception e) {
                Log.w(TAG, "AudioRecordingCallback registration failed: " + e.getMessage());
            }
        }

        if (cm != null) {
            try {
                NetworkRequest req = new NetworkRequest.Builder()
                        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                        .build();
                cm.registerNetworkCallback(req, wifiCallback);
                networkCallbackRegistered = true;
            } catch (Exception e) {
                Log.w(TAG, "Wi-Fi NetworkCallback registration failed: " + e.getMessage());
            }
        }

        // Periodic boot checks so Home-Wi-Fi ADB, Accessibility & RaceBox GPS Bridge self-heal after unlock
        handler.postDelayed(() -> {
            ensureAccessibilityRegistered();
            evaluateCurrentWifi(null, null, null);
            ensureGpsBridgeStarted();
        }, 3000);
        handler.postDelayed(() -> {
            evaluateCurrentWifi(null, null, null);
            ensureGpsBridgeStarted();
        }, 10000);

        ensureGpsBridgeStarted();

        if (Settings.canDrawOverlays(this)) {
            buildOverlays();
        } else {
            Log.w(TAG, "SYSTEM_ALERT_WINDOW not yet granted");
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && intent.getAction() != null) {
            String act = intent.getAction();
            if (ACTION_RELOAD.equals(act)) {
                cfg = ConfigStore.load(this);
                startForegroundNotification();
                ensureGpsBridgeStarted();
                if (gpsBridge != null) {
                    gpsBridge.applyConfig(cfg);
                }
                if (Settings.canDrawOverlays(this)) {
                    rebuildOverlays();
                }
                evaluateCurrentWifi(null, null, null);
            } else if (ACTION_TOGGLE_RAIL.equals(act)) {
                if (cfg != null && cfg.railPinned) {
                    cfg.railPinned = false;
                    cfg.save(this);
                    setRailExpanded(false);
                } else {
                    setRailExpanded(!railExpanded);
                }
            } else if (ACTION_OPEN_SHADE.equals(act)) {
                setRailExpanded(false);
                if (splitPickerOpen) closeSplitPicker();
                if (appsSwitcherOpen) closeAppSwitcher();
                if (gpsSheetOpen) closeGpsSheet();
                if (!shadeOpen) openGestureShade();
            } else if (ACTION_CLOSE_SHADE.equals(act)) {
                if (shadeOpen) closeGestureShade();
                if (splitPickerOpen) closeSplitPicker();
                if (appsSwitcherOpen) closeAppSwitcher();
                if (gpsSheetOpen) closeGpsSheet();
                setRailExpanded(false);
            } else if (ACTION_OPEN_SPLIT_PICKER.equals(act)) {
                setRailExpanded(false);
                if (shadeOpen) closeGestureShade();
                if (appsSwitcherOpen) closeAppSwitcher();
                if (gpsSheetOpen) closeGpsSheet();
                if (!splitPickerOpen) openSplitPickerUi();
            } else if (ACTION_OPEN_APPS_SWITCHER.equals(act)) {
                setRailExpanded(false);
                if (shadeOpen) closeGestureShade();
                if (splitPickerOpen) closeSplitPicker();
                if (gpsSheetOpen) closeGpsSheet();
                if (!appsSwitcherOpen) openAppSwitcherUi();
            } else if (ACTION_OPEN_GPS_SHEET.equals(act)) {
                setRailExpanded(false);
                if (shadeOpen) closeGestureShade();
                if (splitPickerOpen) closeSplitPicker();
                if (appsSwitcherOpen) closeAppSwitcher();
                ensureGpsBridgeStarted();
                if (!gpsSheetOpen) openGpsSheetUi();
            } else if (ACTION_GPS_PAUSE.equals(act)) {
                if (cfg != null) {
                    cfg.gpsBridgeEnabled = false;
                    cfg.save(this);
                }
                if (gpsBridge != null) {
                    gpsBridge.pauseBridge();
                }
                Toast.makeText(this, "RaceBox GPS Bridge paused (System GPS)", Toast.LENGTH_SHORT).show();
            } else if (ACTION_GPS_RESUME.equals(act)) {
                if (cfg != null) {
                    cfg.gpsBridgeEnabled = true;
                    cfg.save(this);
                }
                ensureGpsBridgeStarted();
                if (gpsBridge != null) {
                    gpsBridge.resumeBridge(cfg);
                }
                Toast.makeText(this, "RaceBox GPS Bridge resumed", Toast.LENGTH_SHORT).show();
            } else if (ACTION_GPS_STATUS.equals(act)) {
                ensureGpsBridgeStarted();
                if (gpsBridge != null) {
                    gpsBridge.logStatus();
                }
            } else if (ACTION_SHOW_CURTAIN.equals(act)) {
                boolean videoMode = intent.getBooleanExtra("video_mode", true);
                long timeoutMs = intent.getLongExtra("timeout_ms", 16_000L);
                if (videoMode) {
                    boolean playAudio = intent.getBooleanExtra("play_audio", false);
                    boolean waitFirstPass = intent.getBooleanExtra("wait_first_pass", false);
                    showBootCurtain(playAudio, waitFirstPass, timeoutMs, false);
                } else {
                    showQuickCurtainUi(intent.getStringExtra("msg"), timeoutMs);
                }
            } else if (ACTION_PREVIEW_BOOT_MEDIA.equals(act)) {
                cfg = ConfigStore.load(this);
                hideBootCurtain();
                showBootCurtain(cfg.bootMediaAudio, true, 22_000L, true);
            } else if (ACTION_BOOT_READY.equals(act)) {
                onBootReady();
            } else if (ACTION_HIDE_CURTAIN.equals(act)) {
                hideBootCurtain();
            } else if (ACTION_TOGGLE_ADB.equals(act)) {
                toggleWirelessAdbManual();
            } else if (ACTION_IME_VISIBLE.equals(act)) {
                imeVisible = intent.getBooleanExtra("visible", false);
                applyRailVisibility();
            }
        } else if (clockView == null && Settings.canDrawOverlays(this)) {
            buildOverlays();
        }
        return START_STICKY;
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (Settings.canDrawOverlays(this)) {
            rebuildOverlays();
        }
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        try { unregisterReceiver(timeReceiver); } catch (Exception ignored) {}
        if (audioManager != null) {
            try { audioManager.unregisterAudioRecordingCallback(recordingCallback); } catch (Exception ignored) {}
        }
        if (cm != null && networkCallbackRegistered) {
            try { cm.unregisterNetworkCallback(wifiCallback); } catch (Exception ignored) {}
            networkCallbackRegistered = false;
        }
        if (gpsBridge != null) {
            gpsBridge.shutdown();
            gpsBridge = null;
        }
        hideBootCurtain();
        removeAllOverlays();
    }

    private boolean isUserUnlockedSafe() {
        try {
            UserManager um = (UserManager) getSystemService(USER_SERVICE);
            return um == null || um.isUserUnlocked();
        } catch (Exception e) {
            return false;
        }
    }

    private void ensureGpsBridgeStarted() {
        if (!isUserUnlockedSafe()) return;
        if (gpsBridge == null) {
            gpsBridge = new GpsBridgeManager(this, snapshot -> handler.post(() -> {
                latestGpsSnapshot = snapshot;
                updateGpsStatusDot();
                updateShadeGpsChip();
                if (gpsSheetOpen) {
                    refreshGpsSheetUi();
                }
            }));
            gpsBridge.start(cfg);
        }
    }

    private String brandName() {
        return cfg != null ? cfg.getBrandName() : BrandTheme.DEFAULT_BRAND_NAME;
    }

    private String brandPrefix() {
        return cfg != null ? cfg.getBrandMenuPrefix() : BrandTheme.menuPrefix(BrandTheme.DEFAULT_BRAND_NAME);
    }

    private String vehicleSubtitle() {
        return cfg != null ? cfg.getVehicleSubtitle() : BrandTheme.DEFAULT_VEHICLE_SUBTITLE;
    }

    private String oemLabel() {
        return cfg != null ? cfg.getOemButtonLabel() : BrandTheme.DEFAULT_OEM_BUTTON_LABEL;
    }

    private int accentColor() {
        return cfg != null ? cfg.getAccentColor() : BrandTheme.DEFAULT_ACCENT_COLOR;
    }

    private int accentBright() {
        return cfg != null ? cfg.getAccentBright() : BrandTheme.brightAccent(BrandTheme.DEFAULT_ACCENT_COLOR);
    }

    private int accentBorder() {
        return cfg != null ? cfg.getAccentBorder() : BrandTheme.borderAccent(BrandTheme.DEFAULT_ACCENT_COLOR);
    }

    private int accentDarkTint() {
        return cfg != null ? cfg.getAccentDarkTint() : BrandTheme.darkTintAccent(BrandTheme.DEFAULT_ACCENT_COLOR);
    }

    private int accentLightTint() {
        return cfg != null ? cfg.getAccentLightTint() : BrandTheme.lightTintAccent(BrandTheme.DEFAULT_ACCENT_COLOR);
    }

    private int accentDarkInk() {
        return cfg != null ? cfg.getAccentDarkInk() : BrandTheme.darkInkAccent(BrandTheme.DEFAULT_ACCENT_COLOR);
    }

    private int onAccentText() {
        return cfg != null ? cfg.getOnAccentTextColor() : Color.WHITE;
    }

    private void startForegroundNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, brandName() + " Overlay", NotificationManager.IMPORTANCE_MIN);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        Notification n = new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle(brandName() + " Active")
                .setContentText("Persistent clock, app rail, audio guard & RaceBox GPS bridge")
                .setSmallIcon(R.drawable.ic_stinger_logo)
                .setOngoing(true)
                .build();
        int fgsTypes = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE;
        if (isUserUnlockedSafe()) {
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                    || checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
                fgsTypes |= ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION;
            }
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) {
                fgsTypes |= ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE;
            }
        }
        try {
            startForeground(101, n, fgsTypes);
        } catch (SecurityException se) {
            Log.w(TAG, "FGS upgrade fallback to SPECIAL_USE: " + se.getMessage());
            startForeground(101, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        }
    }

    private boolean isNightTheme() {
        if (cfg != null) {
            if ("DARK".equalsIgnoreCase(cfg.themeMode)) return true;
            if ("DAY".equalsIgnoreCase(cfg.themeMode)) return false;
        }
        int uiMode = getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        return uiMode != Configuration.UI_MODE_NIGHT_NO;
    }

    private int px(int dp) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp, getResources().getDisplayMetrics()));
    }

    private void rebuildOverlays() {
        removeAllOverlays();
        buildOverlays();
    }

    private void removeAllOverlays() {
        safeRemove(shadeBackdrop); shadeBackdrop = null; shadeGpsChip = null; shadeOpen = false;
        safeRemove(splitPickerBackdrop); splitPickerBackdrop = null; splitPickerOpen = false;
        safeRemove(appsSwitcherBackdrop); appsSwitcherBackdrop = null; appsSwitcherOpen = false;
        safeRemove(gpsSheetBackdrop); gpsSheetBackdrop = null; gpsSheetOpen = false;
        if (gpsBridge != null) gpsBridge.setDetailedTelemetryActive(false);
        safeRemove(railView); railView = null; railLp = null;
        safeRemove(clockView); clockView = null; clockLp = null; pillBackBtn = null;
        safeRemove(gpsDotContainer); gpsDotContainer = null; gpsDotCircle = null; gpsDotLp = null;
        safeRemove(topGestureStrip); topGestureStrip = null;
    }

    private void safeRemove(View v) {
        if (v == null) return;
        if (activeOverlayWm != null) {
            try { activeOverlayWm.removeViewImmediate(v); return; } catch (Exception ignored) {}
        }
        if (wm != null && wm != activeOverlayWm) {
            try { wm.removeViewImmediate(v); } catch (Exception ignored) {}
        }
    }

    private void resolveOverlayWindowManager() {
        StingerAccessibilityService a11y = StingerAccessibilityService.getInstance();
        if (a11y != null) {
            WindowManager awm = (WindowManager) a11y.getSystemService(WINDOW_SERVICE);
            if (awm != null) {
                activeOverlayWm = awm;
                usingA11yOverlay = true;
                return;
            }
        }
        activeOverlayWm = wm;
        usingA11yOverlay = false;
    }

    private void safeAddOverlay(View v, WindowManager.LayoutParams lp) {
        if (activeOverlayWm == null) resolveOverlayWindowManager();
        try {
            activeOverlayWm.addView(v, lp);
        } catch (Exception e) {
            if (usingA11yOverlay && wm != null) {
                Log.w(TAG, "TYPE_ACCESSIBILITY_OVERLAY addView failed (" + e.getMessage() + "), falling back to TYPE_APPLICATION_OVERLAY");
                usingA11yOverlay = false;
                activeOverlayWm = wm;
                lp.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
                wm.addView(v, lp);
            } else {
                throw e;
            }
        }
    }

    private void safeUpdateOverlay(View v, WindowManager.LayoutParams lp) {
        if (v == null || lp == null) return;
        WindowManager target = (activeOverlayWm != null) ? activeOverlayWm : wm;
        if (target != null) {
            try { target.updateViewLayout(v, lp); } catch (Exception ignored) {}
        }
    }

    private int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private int getPillWidthPx() {
        if (clockView != null) {
            if (clockView.getWidth() > 0) return clockView.getWidth();
            if (clockView.getMeasuredWidth() > 0) return clockView.getMeasuredWidth();
        }
        return px(185);
    }

    private void repositionRailRelativeToClock() {
        if (railView == null || railLp == null || clockLp == null) return;
        int screenW = getResources().getDisplayMetrics().widthPixels;
        int screenH = getResources().getDisplayMetrics().heightPixels;
        int pillW = getPillWidthPx();
        int pillH = clockLp.height;
        int railW = railLp.width;
        int railH = railLp.height;

        // Open rail on whichever screen edge the clock pill is closer to
        boolean onRight = (clockLp.x + pillW / 2) > (screenW / 2);
        railLp.x = onRight ? Math.max(0, screenW - railW) : 0;

        // Place vertically so the rail never overlaps the clock pill
        boolean overlapsRailHoriz = onRight
                ? (clockLp.x + pillW > screenW - railW - px(4))
                : (clockLp.x < railW + px(4));
        if (overlapsRailHoriz) {
            int belowY = clockLp.y + pillH + px(4);
            if (belowY + railH <= screenH) {
                railLp.y = belowY;
            } else if (clockLp.y - px(4) >= railH) {
                railLp.y = clockLp.y - px(4) - railH;
            } else {
                // Pill is mid-edge -> open rail on the opposite vertical half or adjacent horizontally
                railLp.x = onRight ? Math.max(0, clockLp.x - railW - px(4)) : Math.min(screenW - railW, clockLp.x + pillW + px(4));
                railLp.y = clamp(clockLp.y, px(6), Math.max(px(6), screenH - railH));
            }
        } else {
            railLp.y = px(8);
        }
        safeUpdateOverlay(railView, railLp);
    }

    private WindowManager.LayoutParams overlayParams(int w, int h, int gravity, int x, int y, boolean focusable) {
        int flags = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS;
        if (!focusable) {
            flags |= WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL;
        }
        int type = usingA11yOverlay
                ? WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
                : WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                w, h,
                type,
                flags,
                PixelFormat.TRANSLUCENT
        );
        lp.gravity = gravity;
        lp.x = x;
        lp.y = y;
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        return lp;
    }

    private void buildOverlays() {
        resolveOverlayWindowManager();
        Log.i(TAG, "buildOverlays using " + (usingA11yOverlay ? "TYPE_ACCESSIBILITY_OVERLAY (above StatusBar)" : "TYPE_APPLICATION_OVERLAY"));

        boolean dark = isNightTheme();
        int bgPill = dark ? 0xF5070A10 : 0xF5FFFFFF;
        final int borderPill = dark ? 0xFF566785 : 0xFF64748B;
        int txtPrimary = dark ? 0xFFFFFFFF : 0xFF0A0E17;

        int screenW = getResources().getDisplayMetrics().widthPixels;
        int screenH = getResources().getDisplayMetrics().heightPixels;
        final int pillH = px(48);

        // 1. Invisible Top-Edge Swipe-Down Gesture Trigger Strip (added FIRST so movable clock pill sits ABOVE it!)
        View strip = new View(this);
        strip.setBackgroundColor(Color.TRANSPARENT);
        strip.setOnTouchListener(new View.OnTouchListener() {
            float downY = 0f;
            float downX = 0f;
            boolean triggered = false;

            @Override
            public boolean onTouch(View v, MotionEvent ev) {
                switch (ev.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downY = ev.getRawY();
                        downX = ev.getRawX();
                        triggered = false;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        if (!triggered && (ev.getRawY() - downY) > px(18)) {
                            triggered = true;
                            openGestureShade();
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        triggered = false;
                        return true;
                }
                return false;
            }
        });
        topGestureStrip = strip;
        safeAddOverlay(topGestureStrip, overlayParams(px(440), px(26), Gravity.TOP | Gravity.START, px(180), 0, false));

        // 2. Quick-Switch Rail (auto-positioned relative to movable clock pill)
        buildLeftRail(dark);

        // 3. Movable Persistent Back + Burger + Clock Pill (added LAST = highest Z-order on Display 0!)
        LinearLayout clockBox = new LinearLayout(this);
        clockBox.setOrientation(LinearLayout.HORIZONTAL);
        clockBox.setGravity(Gravity.CENTER_VERTICAL);
        clockBox.setPadding(px(6), px(4), px(9), px(4));
        final GradientDrawable clockBg = new GradientDrawable();
        clockBg.setColor(bgPill);
        clockBg.setCornerRadius(px(12));
        clockBg.setStroke(px(2), borderPill);
        clockBox.setBackground(clockBg);

        final int btnNormalBg = dark ? 0xFF1A2333 : 0xFFE2E8F0;
        final int btnNormalStroke = dark ? 0xFF334155 : 0xFFCBD5E1;

        pillBackBtn = new TextView(this);
        pillBackBtn.setText("◀");
        pillBackBtn.setTextColor(txtPrimary);
        pillBackBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f);
        pillBackBtn.setTypeface(Typeface.DEFAULT_BOLD);
        pillBackBtn.setGravity(Gravity.CENTER);
        pillBackBtn.setIncludeFontPadding(false);
        final GradientDrawable backBg = new GradientDrawable();
        backBg.setColor(btnNormalBg);
        backBg.setCornerRadius(px(8));
        backBg.setStroke(px(1), btnNormalStroke);
        pillBackBtn.setBackground(backBg);
        LinearLayout.LayoutParams backLp = new LinearLayout.LayoutParams(px(44), px(38));
        backLp.setMargins(0, 0, px(5), 0);
        clockBox.addView(pillBackBtn, backLp);

        burgerIcon = new TextView(this);
        burgerIcon.setText("☰");
        burgerIcon.setTextColor(txtPrimary);
        burgerIcon.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f);
        burgerIcon.setTypeface(Typeface.DEFAULT_BOLD);
        burgerIcon.setGravity(Gravity.CENTER);
        burgerIcon.setIncludeFontPadding(false);
        GradientDrawable burgerBg = new GradientDrawable();
        burgerBg.setColor(btnNormalBg);
        burgerBg.setCornerRadius(px(8));
        burgerBg.setStroke(px(1), btnNormalStroke);
        burgerIcon.setBackground(burgerBg);
        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(px(44), px(38));
        bLp.setMargins(0, 0, px(7), 0);
        clockBox.addView(burgerIcon, bLp);

        audioDot = new View(this);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(px(8), px(8));
        dotLp.setMargins(0, 0, px(5), 0);
        audioDot.setLayoutParams(dotLp);
        clockBox.addView(audioDot);

        clockText = new TextView(this);
        clockText.setTextColor(txtPrimary);
        clockText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f);
        clockText.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        clockText.setFontFeatureSettings("tnum");
        clockText.setIncludeFontPadding(false);
        clockText.setSingleLine(true);
        clockBox.addView(clockText);

        clockView = clockBox;
        updateClockText();
        updateAudioDot();
        clockBox.measure(
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                View.MeasureSpec.makeMeasureSpec(pillH, View.MeasureSpec.EXACTLY));
        int measuredPillW = Math.max(px(140), clockBox.getMeasuredWidth());

        int initX = clamp(cfg != null ? cfg.clockX : 0, 0, Math.max(0, screenW - measuredPillW));
        int initY = clamp(cfg != null ? cfg.clockY : 0, 0, Math.max(0, screenH - pillH));
        clockLp = overlayParams(WindowManager.LayoutParams.WRAP_CONTENT, pillH, Gravity.TOP | Gravity.START, initX, initY, false);

        // Automotive Tap / Drag-to-Move / Long-Press handler:
        // - Tap on ◀ (drift <= 20dp)     -> System Back (or collapse rail if expanded)
        // - Tap on ☰/clock (drift <= 20dp)-> Toggle quick-switch app rail
        // - Drift > 20dp while held       -> Smooth drag anywhere on screen (cyan border) & persist position
        // - Hold still >= 700ms           -> Open fullscreen Stinger Menu
        final int dragThresholdPx = px(20);
        final int backTxtNormal = txtPrimary;
        clockBox.setOnTouchListener(new View.OnTouchListener() {
            float downRawX = 0f;
            float downRawY = 0f;
            int startWinX = 0;
            int startWinY = 0;
            boolean tracking = false;
            boolean dragging = false;
            boolean longFired = false;
            boolean pressedBack = false;

            private void resetVisualState() {
                clockBg.setStroke(px(2), borderPill);
                backBg.setColor(btnNormalBg);
                backBg.setStroke(px(1), btnNormalStroke);
                if (pillBackBtn != null) pillBackBtn.setTextColor(backTxtNormal);
            }

            final Runnable longHoldTask = () -> {
                if (tracking && !dragging && !longFired) {
                    longFired = true;
                    resetVisualState();
                    setRailExpanded(false);
                    openGestureShade();
                }
            };

            @Override
            public boolean onTouch(View v, MotionEvent ev) {
                switch (ev.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downRawX = ev.getRawX();
                        downRawY = ev.getRawY();
                        startWinX = clockLp.x;
                        startWinY = clockLp.y;
                        tracking = true;
                        dragging = false;
                        longFired = false;
                        int backBoundary = (pillBackBtn != null && pillBackBtn.getRight() > 0)
                                ? (pillBackBtn.getRight() + px(3))
                                : px(52);
                        pressedBack = ev.getX() <= backBoundary;
                        if (pressedBack) {
                            backBg.setColor(accentColor());
                            backBg.setStroke(px(1), accentBorder());
                            if (pillBackBtn != null) pillBackBtn.setTextColor(onAccentText());
                        } else {
                            clockBg.setStroke(px(3), accentBright());
                        }
                        handler.removeCallbacks(longHoldTask);
                        handler.postDelayed(longHoldTask, 700);
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        if (tracking && !longFired) {
                            float dx = ev.getRawX() - downRawX;
                            float dy = ev.getRawY() - downRawY;
                            if (!dragging && Math.hypot(dx, dy) > dragThresholdPx) {
                                dragging = true;
                                handler.removeCallbacks(longHoldTask);
                                resetVisualState();
                                clockBg.setStroke(px(3), 0xFF38BDF8);
                                if (railExpanded) setRailExpanded(false);
                            }
                            if (dragging) {
                                int curW = getResources().getDisplayMetrics().widthPixels;
                                int curH = getResources().getDisplayMetrics().heightPixels;
                                int curPillW = getPillWidthPx();
                                clockLp.x = clamp(Math.round(startWinX + dx), 0, Math.max(0, curW - curPillW));
                                clockLp.y = clamp(Math.round(startWinY + dy), 0, Math.max(0, curH - pillH));
                                safeUpdateOverlay(clockView, clockLp);
                            }
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                        handler.removeCallbacks(longHoldTask);
                        resetVisualState();
                        if (tracking) {
                            if (dragging) {
                                if (cfg != null) {
                                    cfg.clockX = clockLp.x;
                                    cfg.clockY = clockLp.y;
                                    cfg.save(HudOverlayService.this);
                                }
                                repositionRailRelativeToClock();
                            } else if (!longFired) {
                                if (pressedBack) {
                                    if (railExpanded) {
                                        setRailExpanded(false);
                                    } else {
                                        StingerAccessibilityService acc = StingerAccessibilityService.getInstance();
                                        if (acc != null) {
                                            Log.i(TAG, "Pill Back button tapped -> GLOBAL_ACTION_BACK");
                                            acc.goBack();
                                        } else {
                                            Toast.makeText(HudOverlayService.this, "Enable HUD Accessibility for Back", Toast.LENGTH_SHORT).show();
                                        }
                                    }
                                } else {
                                    repositionRailRelativeToClock();
                                    if (cfg != null && cfg.railPinned) {
                                        cfg.railPinned = false;
                                        cfg.save(HudOverlayService.this);
                                        setRailExpanded(false);
                                    } else {
                                        setRailExpanded(!railExpanded);
                                    }
                                }
                            }
                        }
                        tracking = false;
                        dragging = false;
                        pressedBack = false;
                        return true;
                    case MotionEvent.ACTION_CANCEL:
                        handler.removeCallbacks(longHoldTask);
                        resetVisualState();
                        tracking = false;
                        dragging = false;
                        pressedBack = false;
                        return true;
                }
                return false;
            }
        });

        safeAddOverlay(clockView, clockLp);

        // 4. Status Bar Colored GPS Health Dot (non-touchable, above StatusBar right next to Wi-Fi symbol)
        buildGpsStatusDot();

        repositionRailRelativeToClock();
        applyChromeVisibility();
    }

    private int getStatusBarHeightPx() {
        int resId = getResources().getIdentifier("status_bar_height", "dimen", "android");
        if (resId > 0) {
            int h = getResources().getDimensionPixelSize(resId);
            if (h > 0) return h;
        }
        return px(24);
    }

    private void buildGpsStatusDot() {
        int sizeDp = (cfg != null) ? cfg.gpsDotSizeDp : 10;
        int dotPx = px(sizeDp);
        int boxPx = dotPx + px(4);

        FrameLayout box = new FrameLayout(this);
        View circle = new View(this);
        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(dotPx, dotPx, Gravity.CENTER);
        box.addView(circle, clp);

        int rightPx = px(cfg != null ? cfg.gpsDotRightDp : 72);
        int topPx = (cfg != null && cfg.gpsDotTopDp >= 0)
                ? px(cfg.gpsDotTopDp)
                : Math.max(px(1), (getStatusBarHeightPx() - boxPx) / 2);

        WindowManager.LayoutParams lp = overlayParams(boxPx, boxPx, Gravity.TOP | Gravity.END, rightPx, topPx, false);
        lp.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;

        gpsDotContainer = box;
        gpsDotCircle = circle;
        gpsDotLp = lp;
        updateGpsStatusDot();
        safeAddOverlay(gpsDotContainer, gpsDotLp);
    }

    private void updateGpsDotLayout() {
        if (gpsDotContainer == null || gpsDotLp == null || cfg == null) return;
        int dotPx = px(cfg.gpsDotSizeDp);
        int boxPx = dotPx + px(4);
        gpsDotLp.width = boxPx;
        gpsDotLp.height = boxPx;
        gpsDotLp.x = px(cfg.gpsDotRightDp);
        gpsDotLp.y = (cfg.gpsDotTopDp >= 0)
                ? px(cfg.gpsDotTopDp)
                : Math.max(px(1), (getStatusBarHeightPx() - boxPx) / 2);
        if (gpsDotCircle != null) {
            gpsDotCircle.setLayoutParams(new FrameLayout.LayoutParams(dotPx, dotPx, Gravity.CENTER));
        }
        safeUpdateOverlay(gpsDotContainer, gpsDotLp);
        applyChromeVisibility();
    }

    private static int colorForHealth(GpsSwitchController.HealthState health) {
        if (health == null) return 0xFFEF4444;
        switch (health) {
            case BT_LOCKED:  return 0xFF00D4FF; // Cyan/Blue: RaceBox BT GPS locked
            case SYS_LOCKED: return 0xFF22C55E; // Green: System GPS locked
            case DEGRADED:   return 0xFFF59E0B; // Amber: Acquiring / Degraded
            case NO_FIX:
            default:         return 0xFFEF4444; // Red: No GPS fix
        }
    }

    private void updateGpsStatusDot() {
        if (gpsDotCircle == null) return;
        GpsSwitchController.HealthState h = (latestGpsSnapshot != null)
                ? latestGpsSnapshot.health
                : GpsSwitchController.HealthState.NO_FIX;
        GradientDrawable gd = new GradientDrawable();
        gd.setShape(GradientDrawable.OVAL);
        gd.setColor(colorForHealth(h));
        gd.setStroke(Math.max(1, px(1)), 0xCC000000);
        gpsDotCircle.setBackground(gd);
    }

    private void buildLeftRail(boolean dark) {
        int bgRail = dark ? 0xF0090C12 : 0xF2F1F5F9;
        int borderRail = dark ? 0xFF475569 : 0xFF94A3B8;
        int btnBg = dark ? 0xFF212B3D : 0xFFFFFFFF;
        int txtCol = dark ? 0xFFFFFFFF : 0xFF0F172A;

        LinearLayout rail = new LinearLayout(this);
        rail.setOrientation(LinearLayout.VERTICAL);
        rail.setGravity(Gravity.CENTER_HORIZONTAL);
        rail.setPadding(px(4), px(4), px(4), px(4));
        GradientDrawable rBg = new GradientDrawable();
        rBg.setColor(bgRail);
        rBg.setCornerRadii(new float[]{0, 0, px(10), px(10), px(10), px(10), 0, 0});
        rBg.setStroke(px(2), borderRail);
        rail.setBackground(rBg);

        PackageManager pm = getPackageManager();
        int maxApps = Math.min(cfg.railApps.size(), 5);
        for (int i = 0; i < maxApps; i++) {
            final ConfigStore.AppSlot slot = cfg.railApps.get(i);
            rail.addView(makeRailAppButton(pm, slot, btnBg, txtCol));
        }

        // Spacer
        View spacer = new View(this);
        spacer.setLayoutParams(new LinearLayout.LayoutParams(1, 0, 1f));
        rail.addView(spacer);

        // 1-Tap Programmed Split button (long-press opens Split Picker Menu to reprogram)
        View railSplitBtn = makeRailActionButton("SPLIT", accentColor(), accentBorder(), onAccentText(), v -> {
            setRailExpanded(false);
            String left = cfg.getEffectiveSplitLeft(this);
            String right = cfg.getEffectiveSplitRight(this);
            AppLauncher.launchSplitPair(this, left, right);
        });
        railSplitBtn.setOnLongClickListener(v -> {
            setRailExpanded(false);
            openSplitPickerUi();
            return true;
        });
        rail.addView(railSplitBtn);

        // Home button
        rail.addView(makeRailActionButton("HOME", dark ? 0xFF28354B : 0xFFD9E1EE, dark ? 0xFF64748B : 0xFF94A3B8, txtCol, v -> {
            setRailExpanded(false);
            closeGestureShade();
            Intent home = new Intent(this, HomeActivity.class);
            home.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            startActivity(home);
        }));

        // Quick menu button
        rail.addView(makeRailActionButton("MENU", dark ? 0xFF28354B : 0xFFE2E8F0, dark ? 0xFF64748B : 0xFF94A3B8, txtCol, v -> {
            setRailExpanded(false);
            openGestureShade();
        }));

        railView = rail;
        railLp = overlayParams(px(68), px(380), Gravity.TOP | Gravity.START, 0, px(50), false);
        safeAddOverlay(railView, railLp);
    }

    private View makeRailAppButton(PackageManager pm, ConfigStore.AppSlot slot, int bgCol, int txtCol) {
        FrameLayout box = new FrameLayout(this);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(px(58), px(44));
        lp.setMargins(0, 0, 0, px(4));
        box.setLayoutParams(lp);

        boolean installed = ConfigStore.isInstalled(pm, slot.packageName);
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(installed ? bgCol : 0xFF1E293B);
        gd.setCornerRadius(px(8));
        gd.setStroke(px(2), installed ? slot.accentColor : 0xFF52637D);
        box.setBackground(gd);

        Drawable icon = null;
        if (installed) {
            try { icon = pm.getApplicationIcon(slot.packageName); } catch (Exception ignored) {}
        }

        if (icon != null) {
            ImageView iv = new ImageView(this);
            iv.setImageDrawable(icon);
            FrameLayout.LayoutParams ilp = new FrameLayout.LayoutParams(px(34), px(34), Gravity.CENTER);
            iv.setLayoutParams(ilp);
            box.addView(iv);
        } else {
            TextView tv = new TextView(this);
            tv.setText(slot.badge);
            tv.setTextColor(installed ? txtCol : 0xFFE2E8F0);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
            tv.setTypeface(Typeface.DEFAULT_BOLD);
            tv.setGravity(Gravity.CENTER);
            box.addView(tv);
        }

        box.setOnClickListener(v -> {
            setRailExpanded(false);
            if (!AppLauncher.launchPackage(this, slot.packageName)) {
                Toast.makeText(this, slot.label + " not installed yet", Toast.LENGTH_SHORT).show();
            }
        });
        box.setOnLongClickListener(v -> {
            setRailExpanded(false);
            if (!AppLauncher.launchAdjacent(this, slot.packageName)) {
                Toast.makeText(this, slot.label + " not installed", Toast.LENGTH_SHORT).show();
            }
            return true;
        });
        return box;
    }

    private View makeRailActionButton(String label, int bgCol, int strokeCol, int txtCol, View.OnClickListener click) {
        TextView tv = new TextView(this);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(px(58), px(40));
        lp.setMargins(0, px(4), 0, 0);
        tv.setLayoutParams(lp);
        tv.setText(label);
        tv.setTextColor(txtCol);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setGravity(Gravity.CENTER);
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(bgCol);
        gd.setCornerRadius(px(8));
        if (strokeCol != 0) gd.setStroke(px(1), strokeCol);
        tv.setBackground(gd);
        tv.setOnClickListener(click);
        return tv;
    }

    private void setRailExpanded(boolean expanded) {
        handler.removeCallbacks(railAutoHide);
        railExpanded = expanded;
        applyRailVisibility();
        if (expanded && (cfg == null || !cfg.railPinned)) {
            handler.postDelayed(railAutoHide, 6000);
        }
    }

    private boolean isCurtainActive() {
        return curtainView != null;
    }

    private void applyChromeVisibility() {
        boolean hideChrome = isCurtainActive() || shadeOpen || splitPickerOpen || appsSwitcherOpen || gpsSheetOpen;
        if (clockView != null) {
            clockView.setVisibility(hideChrome ? View.GONE : View.VISIBLE);
        }
        if (topGestureStrip != null) {
            topGestureStrip.setVisibility(hideChrome ? View.GONE : View.VISIBLE);
        }
        if (gpsDotContainer != null) {
            // Keep the status-bar dot visible during gpsSheetOpen so position nudging updates live next to Wi-Fi!
            boolean showDot = (cfg == null || cfg.gpsDotEnabled)
                    && !isCurtainActive() && !splitPickerOpen && !appsSwitcherOpen && !shadeOpen;
            gpsDotContainer.setVisibility(showDot ? View.VISIBLE : View.GONE);
        }
        applyRailVisibility();
    }

    private void applyRailVisibility() {
        boolean show = ((cfg != null && cfg.railPinned) || railExpanded)
                && !imeVisible && !isCurtainActive() && !shadeOpen && !splitPickerOpen && !appsSwitcherOpen && !gpsSheetOpen;
        if (railView != null) {
            railView.setVisibility(show ? View.VISIBLE : View.GONE);
        }
        if (burgerIcon != null) {
            boolean dark = isNightTheme();
            burgerIcon.setTextColor(show ? accentBright() : (dark ? 0xFFFFFFFF : 0xFF0A0E17));
        }
    }

    private void updateClockText() {
        if (clockText == null) return;
        boolean use24h = (cfg != null && cfg.clock24h) || android.text.format.DateFormat.is24HourFormat(this);
        String pattern = use24h ? "HH:mm" : "h:mm";
        SimpleDateFormat sdf = new SimpleDateFormat(pattern, Locale.US);
        sdf.setTimeZone(TimeZone.getDefault());
        clockText.setText(sdf.format(new Date()));
    }

    private void updateAudioDot() {
        if (audioDot == null) return;
        int mode = (audioManager != null) ? audioManager.getMode() : AudioManager.MODE_NORMAL;
        boolean degraded = micActive || mode != AudioManager.MODE_NORMAL;
        GradientDrawable dot = new GradientDrawable();
        dot.setShape(GradientDrawable.OVAL);
        dot.setColor(degraded ? 0xFFFF9800 : 0xFF22C55E);
        audioDot.setBackground(dot);
    }

    private void openGestureShade() {
        if (shadeOpen || isCurtainActive() || !Settings.canDrawOverlays(this)) return;
        setRailExpanded(false);
        shadeOpen = true;
        applyChromeVisibility();
        boolean dark = isNightTheme();

        // Fullscreen container that intercepts upward swipe anywhere (even starting on a button) + Back key
        FrameLayout backdrop = new FrameLayout(this) {
            float downY = 0f;

            @Override
            public boolean onInterceptTouchEvent(MotionEvent ev) {
                switch (ev.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downY = ev.getRawY();
                        break;
                    case MotionEvent.ACTION_MOVE:
                        if ((downY - ev.getRawY()) > px(36)) {
                            closeGestureShade();
                            return true;
                        }
                        break;
                }
                return super.onInterceptTouchEvent(ev);
            }

            @Override
            public boolean dispatchKeyEvent(KeyEvent event) {
                if (event.getKeyCode() == KeyEvent.KEYCODE_BACK && event.getAction() == KeyEvent.ACTION_UP) {
                    closeGestureShade();
                    return true;
                }
                return super.dispatchKeyEvent(event);
            }
        };
        backdrop.setBackgroundColor(dark ? 0xFC070B12 : 0xFCF4F7FB);

        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(px(16), px(12), px(16), px(10));
        panel.setClickable(true);

        int txtPrimary = dark ? 0xFFFFFFFF : 0xFF0A0E17;
        int txtMuted = dark ? 0xFFCBD5E1 : 0xFF334155;
        int cardBg = dark ? 0xFF1E293B : 0xFFE2E8F0;

        // Top accent stripe
        View accentLine = new View(this);
        accentLine.setBackgroundColor(accentColor());
        LinearLayout.LayoutParams acLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, px(3));
        acLp.setMargins(0, 0, 0, px(10));
        panel.addView(accentLine, acLp);

        // Header bar (edge-to-edge)
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(px(4), 0, px(4), px(12));

        TextView title = new TextView(this);
        title.setText(brandPrefix() + " MENU");
        title.setTextColor(accentBright());
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f);
        title.setTypeface(Typeface.create("sans-serif-condensed", Typeface.BOLD));
        title.setMaxLines(1);
        title.setEllipsize(TextUtils.TruncateAt.END);
        header.addView(title, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView avSyncChip = new TextView(this);
        int curSync = AvSyncActivity.readOffsetMs();
        avSyncChip.setText(curSync == 0 ? "⏱ AV Sync" : ("⏱ " + (curSync > 0 ? "+" : "") + curSync + "ms"));
        avSyncChip.setTextColor(Color.WHITE);
        avSyncChip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        avSyncChip.setTypeface(Typeface.DEFAULT_BOLD);
        avSyncChip.setPadding(px(14), px(7), px(14), px(7));
        GradientDrawable syncBg = new GradientDrawable();
        syncBg.setColor(0xFF0284C7);
        syncBg.setCornerRadius(px(9));
        syncBg.setStroke(px(1), 0xFF38BDF8);
        avSyncChip.setBackground(syncBg);
        LinearLayout.LayoutParams syncLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        syncLp.setMargins(0, 0, px(12), 0);
        avSyncChip.setOnClickListener(v -> {
            closeGestureShade();
            Intent i = new Intent(this, AvSyncActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(i);
        });
        header.addView(avSyncChip, syncLp);

        shadeGpsChip = new TextView(this);
        shadeGpsChip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        shadeGpsChip.setTypeface(Typeface.DEFAULT_BOLD);
        shadeGpsChip.setMaxLines(1);
        shadeGpsChip.setPadding(px(10), px(7), px(10), px(7));
        LinearLayout.LayoutParams gpsLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        gpsLp.setMargins(0, 0, px(10), 0);
        shadeGpsChip.setOnClickListener(v -> {
            closeGestureShade();
            openGpsSheetUi();
        });
        updateShadeGpsChip();
        header.addView(shadeGpsChip, gpsLp);

        int mode = (audioManager != null) ? audioManager.getMode() : AudioManager.MODE_NORMAL;
        boolean audioOk = !micActive && mode == AudioManager.MODE_NORMAL;
        TextView audioStatus = new TextView(this);
        audioStatus.setText(audioOk ? "HI-FI STEREO" : ("VOICE MODE (" + mode + ")"));
        audioStatus.setTextColor(audioOk ? 0xFF4ADE80 : 0xFFFFB020);
        audioStatus.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        audioStatus.setTypeface(Typeface.DEFAULT_BOLD);
        audioStatus.setPadding(px(12), px(7), px(12), px(7));
        GradientDrawable asBg = new GradientDrawable();
        asBg.setColor(audioOk ? 0x2222C55E : 0x33FF9800);
        asBg.setCornerRadius(px(9));
        asBg.setStroke(px(1), audioOk ? 0xFF22C55E : 0xFFFF9800);
        audioStatus.setBackground(asBg);
        LinearLayout.LayoutParams asLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        asLp.setMargins(0, 0, px(12), 0);
        header.addView(audioStatus, asLp);

        TextView closeBtn = new TextView(this);
        closeBtn.setText("✕");
        closeBtn.setTextColor(Color.WHITE);
        closeBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f);
        closeBtn.setTypeface(Typeface.DEFAULT_BOLD);
        closeBtn.setGravity(Gravity.CENTER);
        closeBtn.setIncludeFontPadding(false);
        GradientDrawable closeBg = new GradientDrawable();
        closeBg.setColor(dark ? 0xFF334155 : 0xFF475569);
        closeBg.setCornerRadius(px(9));
        closeBg.setStroke(px(1), 0x66FFFFFF);
        closeBtn.setBackground(closeBg);
        closeBtn.setOnClickListener(v -> closeGestureShade());
        header.addView(closeBtn, new LinearLayout.LayoutParams(px(46), px(38)));
        panel.addView(header);

        // Row 1: Navigation & Split
        LinearLayout row1 = makeShadeRow();
        row1.addView(makeShadeBtn("◀ Back", cardBg, txtPrimary, v -> {
            closeGestureShade();
            handler.postDelayed(() -> {
                StingerAccessibilityService a = StingerAccessibilityService.getInstance();
                if (a != null) a.goBack();
            }, 130);
        }));
        row1.addView(makeShadeBtn("⌂ Home", cardBg, txtPrimary, v -> {
            closeGestureShade();
            Intent home = new Intent(this, HomeActivity.class);
            home.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            startActivity(home);
        }));
        View appsBtn = makeShadeBtn("▢ Apps", cardBg, txtPrimary, v -> {
            closeGestureShade();
            triggerRecentsOrAppSwitcher();
        });
        appsBtn.setOnLongClickListener(v -> {
            closeGestureShade();
            openAppSwitcherUi();
            return true;
        });
        row1.addView(appsBtn);
        String splitLShort = ConfigStore.getShortAppLabel(this, cfg.getEffectiveSplitLeft(this));
        String splitRShort = ConfigStore.getShortAppLabel(this, cfg.getEffectiveSplitRight(this));
        TextView split2Btn = (TextView) makeShadeBtn("◫ " + splitLShort + "+" + splitRShort, accentColor(), onAccentText(), v -> {
            closeGestureShade();
            AppLauncher.launchSplitPair(this, cfg.getEffectiveSplitLeft(this), cfg.getEffectiveSplitRight(this));
        });
        split2Btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        split2Btn.setOnLongClickListener(v -> {
            closeGestureShade();
            openSplitPickerUi();
            return true;
        });
        row1.addView(split2Btn);
        row1.addView(makeShadeBtn("⊟ Split", cardBg, txtPrimary, v -> {
            closeGestureShade();
            openSplitPickerUi();
        }));
        panel.addView(row1);

        // Row 2: Media, Audio Guard & Wireless ADB
        LinearLayout row2 = makeShadeRow();
        row2.addView(makeShadeBtn("⏮ Prev", cardBg, txtPrimary, v -> AppLauncher.sendMediaKey(this, KeyEvent.KEYCODE_MEDIA_PREVIOUS, "com.spotify.music")));
        boolean playingNow = audioManager != null && audioManager.isMusicActive();
        TextView playBtn = (TextView) makeShadeBtn(playingNow ? "⏸ Pause" : "▶ Play", 0xFF1DB954, Color.WHITE, null);
        playBtn.setOnClickListener(v -> {
            boolean wasPlaying = audioManager != null && audioManager.isMusicActive();
            AppLauncher.sendMediaKey(this, wasPlaying ? KeyEvent.KEYCODE_MEDIA_PAUSE : KeyEvent.KEYCODE_MEDIA_PLAY, "com.spotify.music");
            playBtn.setText(wasPlaying ? "▶ Play" : "⏸ Pause");
        });
        row2.addView(playBtn);
        row2.addView(makeShadeBtn("⏭ Next", cardBg, txtPrimary, v -> AppLauncher.sendMediaKey(this, KeyEvent.KEYCODE_MEDIA_NEXT, "com.spotify.music")));
        row2.addView(makeShadeBtn("🔊 Hi-Fi", 0xFF2563EB, Color.WHITE, v -> {
            AppLauncher.resetAudioToHiFi(this, true);
            updateAudioDot();
            closeGestureShade();
        }));
        boolean adbOn = isWirelessAdbEnabled();
        row2.addView(makeShadeBtn(adbOn ? "ADB ON" : "ADB OFF", adbOn ? 0xFF0D9488 : cardBg, adbOn ? Color.WHITE : txtPrimary, v -> {
            toggleWirelessAdbManual();
            closeGestureShade();
        }));
        panel.addView(row2);

        // Row 3: System & HUD Controls
        LinearLayout row3 = makeShadeRow();
        row3.addView(makeShadeBtn(cfg.railPinned ? "☰ Auto" : "☰ Pin", cardBg, txtPrimary, v -> {
            cfg.railPinned = !cfg.railPinned;
            cfg.save(this);
            setRailExpanded(false);
            closeGestureShade();
        }));
        row3.addView(makeShadeBtn("↻ Boot", cardBg, txtPrimary, v -> {
            closeGestureShade();
            BootSequencer.runNow(this, false);
        }));
        row3.addView(makeShadeBtn("⚙ Cfg", cardBg, txtPrimary, v -> {
            closeGestureShade();
            Intent i = new Intent(this, HomeActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            i.putExtra("open_config", true);
            startActivity(i);
        }));
        row3.addView(makeShadeBtn("⚙ Tbox", cardBg, txtPrimary, v -> {
            closeGestureShade();
            AppLauncher.openTboxSettings(this);
        }));
        row3.addView(makeShadeBtn("🚗 " + oemLabel(), dark ? accentDarkTint() : accentLightTint(), dark ? accentBorder() : accentDarkInk(), v -> {
            closeGestureShade();
            AppLauncher.returnToKiaOem(this);
        }));
        panel.addView(row3);

        // Dismiss hint
        TextView hint = new TextView(this);
        hint.setText("Swipe up anywhere or tap ✕ to close");
        hint.setTextColor(txtMuted);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        hint.setTypeface(Typeface.DEFAULT_BOLD);
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(0, px(2), 0, 0);
        panel.addView(hint);

        FrameLayout.LayoutParams plp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.FILL);
        backdrop.addView(panel, plp);

        shadeBackdrop = backdrop;
        WindowManager.LayoutParams slp = overlayParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                Gravity.TOP | Gravity.START, 0, 0, true);
        slp.flags |= WindowManager.LayoutParams.FLAG_FULLSCREEN;
        safeAddOverlay(shadeBackdrop, slp);
    }

    private void closeGestureShade() {
        safeRemove(shadeBackdrop);
        shadeBackdrop = null;
        shadeGpsChip = null;
        shadeOpen = false;
        applyChromeVisibility();
    }

    private void updateShadeGpsChip() {
        if (shadeGpsChip == null) return;
        GpsBridgeManager.Snapshot s = (latestGpsSnapshot != null)
                ? latestGpsSnapshot
                : (gpsBridge != null ? gpsBridge.getSnapshotSync() : null);
        GpsSwitchController.HealthState h = (s != null) ? s.health : GpsSwitchController.HealthState.NO_FIX;
        int accent = colorForHealth(h);
        String txt;
        if (s != null && s.bridgeEnabled && !s.mockPermitted) {
            txt = "● GPS MOCK!";
            accent = 0xFFF59E0B;
        } else if (s != null && h == GpsSwitchController.HealthState.BT_LOCKED) {
            int hz = (int) Math.round(s.injectHz > 0.5 ? s.injectHz : s.btRxHz);
            txt = hz > 0 ? ("● BT " + hz + "Hz") : "● BT GPS";
        } else if (h == GpsSwitchController.HealthState.SYS_LOCKED) {
            txt = "● SYS GPS";
        } else if (h == GpsSwitchController.HealthState.DEGRADED) {
            txt = "● GPS WAIT";
        } else {
            txt = "● NO GPS";
        }
        shadeGpsChip.setText(txt);
        shadeGpsChip.setTextColor(accent);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor((accent & 0x00FFFFFF) | 0x26000000);
        bg.setCornerRadius(px(9));
        bg.setStroke(px(1), accent);
        shadeGpsChip.setBackground(bg);
    }

    // ==================== RACEBOX BT GPS BRIDGE SHEET ====================

    private void openGpsSheetUi() {
        if (gpsSheetOpen || isCurtainActive() || !Settings.canDrawOverlays(this)) return;
        if (shadeOpen) closeGestureShade();
        if (splitPickerOpen) closeSplitPicker();
        if (appsSwitcherOpen) closeAppSwitcher();
        setRailExpanded(false);
        ensureGpsBridgeStarted();
        if (gpsBridge != null) {
            gpsBridge.setDetailedTelemetryActive(true);
            latestGpsSnapshot = gpsBridge.getSnapshotSync();
        }
        gpsSheetOpen = true;
        applyChromeVisibility();

        final boolean dark = isNightTheme();
        int txtPrimary = dark ? 0xFFFFFFFF : 0xFF0A0E17;
        int txtMuted = dark ? 0xFFCBD5E1 : 0xFF334155;
        int cardBg = dark ? 0xFF151E2E : 0xFFE2E8F0;
        int cardBorder = dark ? 0xFF334155 : 0xFF94A3B8;

        // Leave top status bar uncovered so the user can watch the GPS health dot align next to the Wi-Fi symbol live!
        int sbHeight = getStatusBarHeightPx();

        FrameLayout backdrop = new FrameLayout(this) {
            @Override
            public boolean dispatchKeyEvent(KeyEvent event) {
                if (event.getKeyCode() == KeyEvent.KEYCODE_BACK && event.getAction() == KeyEvent.ACTION_UP) {
                    closeGpsSheet();
                    return true;
                }
                return super.dispatchKeyEvent(event);
            }
        };
        backdrop.setBackgroundColor(Color.TRANSPARENT);

        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackgroundColor(dark ? 0xFA070B12 : 0xFAF4F7FB);
        panel.setPadding(px(14), px(8), px(14), px(10));
        panel.setClickable(true);

        // Top accent bar
        View accentLine = new View(this);
        accentLine.setBackgroundColor(0xFF00D4FF);
        LinearLayout.LayoutParams acLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, px(3));
        acLp.setMargins(0, 0, 0, px(8));
        panel.addView(accentLine, acLp);

        // Header
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(px(2), 0, px(2), px(8));

        TextView title = new TextView(this);
        title.setText("RACEBOX GPS BRIDGE");
        title.setTextColor(0xFF00D4FF);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18.5f);
        title.setTypeface(Typeface.create("sans-serif-condensed", Typeface.BOLD));
        header.addView(title, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        gpsSheetStatusBadge = new TextView(this);
        gpsSheetStatusBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        gpsSheetStatusBadge.setTypeface(Typeface.DEFAULT_BOLD);
        gpsSheetStatusBadge.setPadding(px(10), px(5), px(10), px(5));
        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        sbLp.setMargins(0, 0, px(10), 0);
        header.addView(gpsSheetStatusBadge, sbLp);

        TextView closeBtn = new TextView(this);
        closeBtn.setText("✕");
        closeBtn.setTextColor(Color.WHITE);
        closeBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f);
        closeBtn.setTypeface(Typeface.DEFAULT_BOLD);
        closeBtn.setGravity(Gravity.CENTER);
        closeBtn.setIncludeFontPadding(false);
        GradientDrawable closeBg = new GradientDrawable();
        closeBg.setColor(dark ? 0xFF334155 : 0xFF475569);
        closeBg.setCornerRadius(px(9));
        closeBg.setStroke(px(1), 0x66FFFFFF);
        closeBtn.setBackground(closeBg);
        closeBtn.setOnClickListener(v -> closeGpsSheet());
        header.addView(closeBtn, new LinearLayout.LayoutParams(px(44), px(36)));
        panel.addView(header);

        // Telemetry strip
        LinearLayout teleBox = new LinearLayout(this);
        teleBox.setOrientation(LinearLayout.VERTICAL);
        teleBox.setPadding(px(12), px(7), px(12), px(7));
        GradientDrawable tBg = new GradientDrawable();
        tBg.setColor(cardBg);
        tBg.setCornerRadius(px(10));
        tBg.setStroke(px(1), cardBorder);
        teleBox.setBackground(tBg);
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tLp.setMargins(0, 0, 0, px(8));

        gpsSheetDetailLine = new TextView(this);
        gpsSheetDetailLine.setTextColor(txtPrimary);
        gpsSheetDetailLine.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        gpsSheetDetailLine.setTypeface(Typeface.DEFAULT_BOLD);
        teleBox.addView(gpsSheetDetailLine);

        gpsSheetRateLine = new TextView(this);
        gpsSheetRateLine.setTextColor(txtMuted);
        gpsSheetRateLine.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        gpsSheetRateLine.setPadding(0, px(2), 0, 0);
        teleBox.addView(gpsSheetRateLine);

        gpsSheetAlertBanner = new TextView(this);
        gpsSheetAlertBanner.setTextColor(0xFFFFD166);
        gpsSheetAlertBanner.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        gpsSheetAlertBanner.setTypeface(Typeface.DEFAULT_BOLD);
        gpsSheetAlertBanner.setPadding(0, px(4), 0, 0);
        gpsSheetAlertBanner.setVisibility(View.GONE);
        gpsSheetAlertBanner.setOnClickListener(v -> handleGpsAlertTap());
        teleBox.addView(gpsSheetAlertBanner);
        panel.addView(teleBox, tLp);

        // Core toggle row: BT Bridge ON/OFF | Rate Sync | Fused Provider
        LinearLayout ctrlRow = new LinearLayout(this);
        ctrlRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams crLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, px(40));
        crLp.setMargins(0, 0, 0, px(6));

        gpsSheetBridgeBtn = makeGpsCtrlBtn("", v -> {
            if (cfg == null) return;
            cfg.gpsBridgeEnabled = !cfg.gpsBridgeEnabled;
            cfg.save(this);
            if (gpsBridge != null) gpsBridge.applyConfig(cfg);
            refreshGpsSheetUi();
        });
        ctrlRow.addView(gpsSheetBridgeBtn, gpsRowWeightLp(1.1f, 0, px(6)));

        gpsSheetRateBtn = makeGpsCtrlBtn("", v -> {
            if (cfg == null) return;
            // Cycle: 0 (Sync Native RaceBox) -> 10 Hz -> 5 Hz -> 1 Hz -> 0 (Sync Native)
            int cur = cfg.gpsInjectHz;
            if (cur <= 0) cfg.gpsInjectHz = 10;
            else if (cur >= 10) cfg.gpsInjectHz = 5;
            else if (cur >= 5) cfg.gpsInjectHz = 1;
            else cfg.gpsInjectHz = 0;
            cfg.save(this);
            if (gpsBridge != null) gpsBridge.applyConfig(cfg);
            refreshGpsSheetUi();
        });
        ctrlRow.addView(gpsSheetRateBtn, gpsRowWeightLp(1.2f, 0, px(6)));

        gpsSheetFusedBtn = makeGpsCtrlBtn("", v -> {
            if (cfg == null) return;
            cfg.gpsMockFused = !cfg.gpsMockFused;
            cfg.save(this);
            if (gpsBridge != null) gpsBridge.applyConfig(cfg);
            refreshGpsSheetUi();
        });
        ctrlRow.addView(gpsSheetFusedBtn, gpsRowWeightLp(0.9f, 0, 0));
        panel.addView(ctrlRow, crLp);

        // Two-column bottom section: Left = RaceBox Scan/Select | Right = Status Bar Dot Alignment (by Wi-Fi)
        LinearLayout cols = new LinearLayout(this);
        cols.setOrientation(LinearLayout.HORIZONTAL);
        panel.addView(cols, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // Left column: RaceBox BLE device picker
        LinearLayout leftCol = new LinearLayout(this);
        leftCol.setOrientation(LinearLayout.VERTICAL);
        leftCol.setPadding(px(10), px(8), px(10), px(8));
        GradientDrawable lcBg = new GradientDrawable();
        lcBg.setColor(cardBg);
        lcBg.setCornerRadius(px(10));
        lcBg.setStroke(px(1), cardBorder);
        leftCol.setBackground(lcBg);

        LinearLayout scanHdr = new LinearLayout(this);
        scanHdr.setOrientation(LinearLayout.HORIZONTAL);
        scanHdr.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams shLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, px(38));
        shLp.setMargins(0, 0, 0, px(6));

        gpsSheetScanBtn = makeGpsCtrlBtn("Scan RaceBox", v -> {
            if (gpsBridge != null) {
                gpsBridge.startManualScan(10_000L);
                Toast.makeText(this, "Scanning for RaceBox Mini / Micro...", Toast.LENGTH_SHORT).show();
                refreshGpsSheetUi();
            }
        });
        scanHdr.addView(gpsSheetScanBtn, gpsRowWeightLp(1.2f, 0, px(6)));

        TextView autoAnyBtn = makeGpsCtrlBtn("Auto Any", v -> {
            if (cfg == null) return;
            cfg.raceBoxAddress = "";
            cfg.raceBoxName = "";
            cfg.gpsAutoConnectAny = true;
            cfg.gpsBridgeEnabled = true;
            cfg.save(this);
            if (gpsBridge != null) gpsBridge.applyConfig(cfg);
            Toast.makeText(this, "Auto-connect to any nearby RaceBox", Toast.LENGTH_SHORT).show();
            refreshGpsSheetUi();
        });
        styleGpsBtn(autoAnyBtn, dark ? 0xFF28354B : 0xFFCBD5E1, 0xFF64748B, txtPrimary);
        scanHdr.addView(autoAnyBtn, gpsRowWeightLp(0.9f, 0, 0));
        leftCol.addView(scanHdr, shLp);

        ScrollView devScroll = new ScrollView(this);
        gpsSheetDevicesList = new LinearLayout(this);
        gpsSheetDevicesList.setOrientation(LinearLayout.VERTICAL);
        devScroll.addView(gpsSheetDevicesList);
        leftCol.addView(devScroll, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout.LayoutParams lColLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1.15f);
        lColLp.setMargins(0, 0, px(8), 0);
        cols.addView(leftCol, lColLp);

        // Right column: Status Bar Dot positioning by Wi-Fi symbol
        LinearLayout rightCol = new LinearLayout(this);
        rightCol.setOrientation(LinearLayout.VERTICAL);
        rightCol.setPadding(px(10), px(8), px(10), px(8));
        GradientDrawable rcBg = new GradientDrawable();
        rcBg.setColor(cardBg);
        rcBg.setCornerRadius(px(10));
        rcBg.setStroke(px(1), cardBorder);
        rightCol.setBackground(rcBg);

        LinearLayout dotHdr = new LinearLayout(this);
        dotHdr.setOrientation(LinearLayout.HORIZONTAL);
        dotHdr.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams dhLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, px(34));
        dhLp.setMargins(0, 0, 0, px(4));

        gpsSheetDotToggleBtn = makeGpsCtrlBtn("", v -> {
            if (cfg == null) return;
            cfg.gpsDotEnabled = !cfg.gpsDotEnabled;
            cfg.save(this);
            applyChromeVisibility();
            refreshGpsSheetUi();
        });
        dotHdr.addView(gpsSheetDotToggleBtn, gpsRowWeightLp(1f, 0, px(6)));

        TextView resetYBtn = makeGpsCtrlBtn("Auto Y", v -> {
            if (cfg == null) return;
            cfg.gpsDotTopDp = -1;
            cfg.save(this);
            updateGpsDotLayout();
            refreshGpsSheetUi();
        });
        styleGpsBtn(resetYBtn, dark ? 0xFF28354B : 0xFFCBD5E1, 0xFF64748B, txtPrimary);
        dotHdr.addView(resetYBtn, gpsRowWeightLp(0.8f, 0, 0));
        rightCol.addView(dotHdr, dhLp);

        gpsSheetDotPosText = new TextView(this);
        gpsSheetDotPosText.setTextColor(txtMuted);
        gpsSheetDotPosText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        gpsSheetDotPosText.setTypeface(Typeface.DEFAULT_BOLD);
        gpsSheetDotPosText.setGravity(Gravity.CENTER);
        gpsSheetDotPosText.setPadding(0, 0, 0, px(6));
        rightCol.addView(gpsSheetDotPosText);

        LinearLayout nudgeRow = new LinearLayout(this);
        nudgeRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams nrLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, px(38));
        nrLp.setMargins(0, 0, 0, px(4));

        int nBg = dark ? 0xFF28354B : 0xFFCBD5E1;
        TextView btnLeft = makeGpsCtrlBtn("◀", v -> nudgeGpsDot(4, 0));
        TextView btnRight = makeGpsCtrlBtn("▶", v -> nudgeGpsDot(-4, 0));
        TextView btnUp = makeGpsCtrlBtn("▲", v -> nudgeGpsDot(0, -2));
        TextView btnDown = makeGpsCtrlBtn("▼", v -> nudgeGpsDot(0, 2));
        styleGpsBtn(btnLeft, nBg, 0xFF64748B, txtPrimary);
        styleGpsBtn(btnRight, nBg, 0xFF64748B, txtPrimary);
        styleGpsBtn(btnUp, nBg, 0xFF64748B, txtPrimary);
        styleGpsBtn(btnDown, nBg, 0xFF64748B, txtPrimary);
        nudgeRow.addView(btnLeft, gpsRowWeightLp(1f, 0, px(4)));
        nudgeRow.addView(btnRight, gpsRowWeightLp(1f, 0, px(4)));
        nudgeRow.addView(btnUp, gpsRowWeightLp(1f, 0, px(4)));
        nudgeRow.addView(btnDown, gpsRowWeightLp(1f, 0, 0));
        rightCol.addView(nudgeRow, nrLp);

        TextView legend = new TextView(this);
        legend.setText("● Blue: RaceBox   ● Green: System\n● Amber: Wait/Weak   ● Red: No Fix");
        legend.setTextColor(txtMuted);
        legend.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        legend.setGravity(Gravity.CENTER);
        rightCol.addView(legend);

        cols.addView(rightCol, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.85f));

        FrameLayout.LayoutParams plp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.TOP);
        plp.topMargin = sbHeight + px(2);
        backdrop.addView(panel, plp);

        gpsSheetBackdrop = backdrop;
        WindowManager.LayoutParams slp = overlayParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                Gravity.TOP | Gravity.START, 0, 0, true);
        safeAddOverlay(gpsSheetBackdrop, slp);
        refreshGpsSheetUi();
    }

    private void closeGpsSheet() {
        safeRemove(gpsSheetBackdrop);
        gpsSheetBackdrop = null;
        gpsSheetOpen = false;
        gpsSheetStatusBadge = null;
        gpsSheetDetailLine = null;
        gpsSheetRateLine = null;
        gpsSheetAlertBanner = null;
        gpsSheetBridgeBtn = null;
        gpsSheetRateBtn = null;
        gpsSheetFusedBtn = null;
        gpsSheetDotToggleBtn = null;
        gpsSheetDotPosText = null;
        gpsSheetScanBtn = null;
        gpsSheetDevicesList = null;
        if (gpsBridge != null) gpsBridge.setDetailedTelemetryActive(false);
        applyChromeVisibility();
    }

    private void nudgeGpsDot(int deltaRightDp, int deltaTopDp) {
        if (cfg == null) return;
        cfg.gpsDotRightDp = clamp(cfg.gpsDotRightDp + deltaRightDp, 0, 400);
        if (deltaTopDp != 0) {
            int curTopDp = cfg.gpsDotTopDp;
            if (curTopDp < 0) {
                float density = getResources().getDisplayMetrics().density;
                int autoPx = Math.max(px(1), (getStatusBarHeightPx() - px(cfg.gpsDotSizeDp + 4)) / 2);
                curTopDp = Math.round(autoPx / Math.max(1f, density));
            }
            cfg.gpsDotTopDp = clamp(curTopDp + deltaTopDp, 0, 120);
        }
        cfg.save(this);
        updateGpsDotLayout();
        refreshGpsSheetUi();
    }

    private void handleGpsAlertTap() {
        GpsBridgeManager.Snapshot s = latestGpsSnapshot;
        if (s != null && (!s.btPermitted || !s.locationPermitted)) {
            closeGpsSheet();
            Intent i = new Intent(this, HomeActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            i.putExtra("request_gps_perms", true);
            startActivity(i);
            return;
        }
        if (s != null && !s.mockPermitted) {
            if (gpsBridge != null) gpsBridge.retryMockPermission();
            try {
                Intent dev = new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS);
                dev.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(dev);
                closeGpsSheet();
            } catch (Exception e) {
                Toast.makeText(this, "Grant mock_location via ADB or Developer Options", Toast.LENGTH_LONG).show();
            }
        }
    }

    private void refreshGpsSheetUi() {
        if (!gpsSheetOpen || cfg == null) return;
        GpsBridgeManager.Snapshot s = (latestGpsSnapshot != null)
                ? latestGpsSnapshot
                : (gpsBridge != null ? gpsBridge.getSnapshotSync() : null);
        boolean dark = isNightTheme();
        int txtPrimary = dark ? 0xFFFFFFFF : 0xFF0A0E17;
        int offBg = dark ? 0xFF28354B : 0xFFCBD5E1;

        GpsSwitchController.HealthState h = (s != null) ? s.health : GpsSwitchController.HealthState.NO_FIX;
        int hColor = colorForHealth(h);
        if (gpsSheetStatusBadge != null) {
            String badge;
            switch (h) {
                case BT_LOCKED:  badge = "● RACEBOX BT"; break;
                case SYS_LOCKED: badge = "● SYSTEM GPS"; break;
                case DEGRADED:   badge = "● ACQUIRING"; break;
                default:         badge = "● NO FIX"; break;
            }
            gpsSheetStatusBadge.setText(badge);
            gpsSheetStatusBadge.setTextColor(hColor);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor((hColor & 0x00FFFFFF) | 0x26000000);
            bg.setCornerRadius(px(8));
            bg.setStroke(px(1), hColor);
            gpsSheetStatusBadge.setBackground(bg);
        }

        if (gpsSheetDetailLine != null && s != null) {
            String src = (s.activeSource == GpsSwitchController.ActiveSource.RACEBOX_BT) ? "RaceBox BT" : "System GPS";
            String acc = Double.isFinite(s.hAccMeters) ? String.format(Locale.US, "%.1fm", s.hAccMeters) : "--";
            double mph = s.speedMps * 2.23693629;
            String bat = "";
            if (s.btState == GpsSwitchController.BtLinkState.CONNECTED) {
                if (s.batteryPct >= 0) bat = "  •  Bat " + s.batteryPct + "%" + (s.charging ? "⚡" : "");
                else if (Double.isFinite(s.inputVolts)) bat = String.format(Locale.US, "  •  %.1fV", s.inputVolts);
            }
            gpsSheetDetailLine.setText(String.format(Locale.US,
                    "Active: %s  •  %d sats  •  ±%s  •  %.0f mph%s",
                    src, s.satellites, acc, mph, bat));
        }

        if (gpsSheetRateLine != null && s != null) {
            String modeLbl = (s.configuredMaxHz <= 0) ? "Sync Native" : (s.configuredMaxHz + " Hz cap");
            String btLbl = (s.btState == GpsSwitchController.BtLinkState.CONNECTED)
                    ? s.deviceLabel : s.btState.name();
            gpsSheetRateLine.setText(String.format(Locale.US,
                    "BT: %s (%.1f Hz)  →  Android GPS: %.1f Hz [%s]  •  Sys: %.1f Hz",
                    btLbl, s.btRxHz,
                    (s.activeSource == GpsSwitchController.ActiveSource.RACEBOX_BT ? s.injectHz : s.sysRxHz),
                    modeLbl, s.sysRxHz));
        }

        if (gpsSheetAlertBanner != null && s != null) {
            if (!s.btPermitted || !s.locationPermitted) {
                gpsSheetAlertBanner.setText("⚠ Tap here to grant Bluetooth & Location permissions");
                gpsSheetAlertBanner.setVisibility(View.VISIBLE);
            } else if (s.bridgeEnabled && !s.mockPermitted) {
                gpsSheetAlertBanner.setText("⚠ Tap to select " + brandName() + " as Mock Location App (or grant via ADB)");
                gpsSheetAlertBanner.setVisibility(View.VISIBLE);
            } else if (!TextUtils.isEmpty(s.lastError)) {
                gpsSheetAlertBanner.setText("⚠ " + s.lastError);
                gpsSheetAlertBanner.setVisibility(View.VISIBLE);
            } else {
                gpsSheetAlertBanner.setVisibility(View.GONE);
            }
        }

        if (gpsSheetBridgeBtn != null) {
            gpsSheetBridgeBtn.setText(cfg.gpsBridgeEnabled ? "BT Bridge: ON" : "BT Bridge: PAUSED");
            styleGpsBtn(gpsSheetBridgeBtn,
                    cfg.gpsBridgeEnabled ? 0xFF0284C7 : offBg,
                    cfg.gpsBridgeEnabled ? 0xFF38BDF8 : 0xFF64748B,
                    cfg.gpsBridgeEnabled ? Color.WHITE : txtPrimary);
        }

        if (gpsSheetRateBtn != null) {
            String rateLbl = (cfg.gpsInjectHz <= 0) ? "Rate: SYNC (Native)" : ("Rate: " + cfg.gpsInjectHz + " Hz");
            gpsSheetRateBtn.setText(rateLbl);
            styleGpsBtn(gpsSheetRateBtn,
                    cfg.gpsInjectHz <= 0 ? 0xFF0D9488 : offBg,
                    cfg.gpsInjectHz <= 0 ? 0xFF2DD4BF : 0xFF64748B,
                    cfg.gpsInjectHz <= 0 ? Color.WHITE : txtPrimary);
        }

        if (gpsSheetFusedBtn != null) {
            gpsSheetFusedBtn.setText(cfg.gpsMockFused ? "Fused: ON" : "Fused: OFF");
            styleGpsBtn(gpsSheetFusedBtn,
                    cfg.gpsMockFused ? 0xFF1D4ED8 : offBg,
                    cfg.gpsMockFused ? 0xFF60A5FA : 0xFF64748B,
                    cfg.gpsMockFused ? Color.WHITE : txtPrimary);
        }

        if (gpsSheetScanBtn != null && s != null) {
            boolean scanning = (s.btState == GpsSwitchController.BtLinkState.SCANNING);
            gpsSheetScanBtn.setText(scanning ? "Scanning..." : "Scan RaceBox");
            styleGpsBtn(gpsSheetScanBtn,
                    scanning ? 0xFFD97706 : accentColor(),
                    scanning ? 0xFFFBBF24 : accentBorder(),
                    scanning ? Color.WHITE : onAccentText());
        }

        if (gpsSheetDotToggleBtn != null) {
            gpsSheetDotToggleBtn.setText(cfg.gpsDotEnabled ? "Dot: ON" : "Dot: OFF");
            styleGpsBtn(gpsSheetDotToggleBtn,
                    cfg.gpsDotEnabled ? 0xFF15803D : offBg,
                    cfg.gpsDotEnabled ? 0xFF4ADE80 : 0xFF64748B,
                    cfg.gpsDotEnabled ? Color.WHITE : txtPrimary);
        }

        if (gpsSheetDotPosText != null) {
            String yStr = (cfg.gpsDotTopDp < 0) ? "Auto" : (cfg.gpsDotTopDp + "dp");
            gpsSheetDotPosText.setText("By Wi-Fi  •  R: " + cfg.gpsDotRightDp + "dp  Y: " + yStr);
        }

        if (gpsSheetDevicesList != null) {
            gpsSheetDevicesList.removeAllViews();
            List<RaceBoxBleClient.FoundDevice> found = (s != null) ? s.foundDevices : Collections.emptyList();
            if (found.isEmpty()) {
                TextView info = new TextView(this);
                String target = TextUtils.isEmpty(cfg.raceBoxAddress)
                        ? "Auto-connecting to any nearby RaceBox Mini / Micro.\nTap Scan RaceBox to pin a specific unit."
                        : ("Pinned: " + (TextUtils.isEmpty(cfg.raceBoxName) ? cfg.raceBoxAddress : cfg.raceBoxName)
                        + " (" + cfg.raceBoxAddress + ")");
                info.setText(target);
                info.setTextColor(dark ? 0xFFCBD5E1 : 0xFF334155);
                info.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
                info.setPadding(px(4), px(6), px(4), px(6));
                gpsSheetDevicesList.addView(info);
            } else {
                for (RaceBoxBleClient.FoundDevice fd : found) {
                    boolean selected = !TextUtils.isEmpty(cfg.raceBoxAddress)
                            && cfg.raceBoxAddress.equalsIgnoreCase(fd.address);
                    TextView row = makeGpsCtrlBtn(
                            (selected ? "✓ " : "") + fd.name + "  (" + fd.rssi + " dBm)",
                            v -> {
                                cfg.raceBoxAddress = fd.address;
                                cfg.raceBoxName = fd.name;
                                cfg.gpsBridgeEnabled = true;
                                cfg.save(this);
                                if (gpsBridge != null) gpsBridge.connectToDevice(fd.address, fd.name);
                                Toast.makeText(this, "Connecting to " + fd.name, Toast.LENGTH_SHORT).show();
                                refreshGpsSheetUi();
                            });
                    styleGpsBtn(row,
                            selected ? 0xFF0E3A4A : (dark ? 0xFF1E293B : 0xFFDCE4F0),
                            selected ? 0xFF00D4FF : 0xFF475569,
                            txtPrimary);
                    LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT, px(40));
                    rlp.setMargins(0, 0, 0, px(5));
                    gpsSheetDevicesList.addView(row, rlp);
                }
            }
        }
    }

    private TextView makeGpsCtrlBtn(String text, View.OnClickListener click) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setIncludeFontPadding(false);
        tv.setMaxLines(1);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setOnClickListener(click);
        return tv;
    }

    private void styleGpsBtn(TextView tv, int bgCol, int strokeCol, int txtCol) {
        tv.setTextColor(txtCol);
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(bgCol);
        gd.setCornerRadius(px(9));
        gd.setStroke(px(1), strokeCol);
        tv.setBackground(gd);
    }

    private LinearLayout.LayoutParams gpsRowWeightLp(float weight, int leftM, int rightM) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, weight);
        lp.setMargins(leftM, 0, rightM, 0);
        return lp;
    }

    private LinearLayout makeShadeRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        lp.setMargins(0, 0, 0, px(10));
        row.setLayoutParams(lp);
        return row;
    }

    private View makeShadeBtn(String label, int bgCol, int txtCol, View.OnClickListener click) {
        TextView tv = new TextView(this);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.MATCH_PARENT, 1f);
        lp.setMargins(px(5), 0, px(5), 0);
        tv.setLayoutParams(lp);
        tv.setText(label);
        tv.setTextColor(txtCol);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17.5f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setIncludeFontPadding(false);
        tv.setMaxLines(1);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(bgCol);
        gd.setCornerRadius(px(12));
        gd.setStroke(px(1), 0x44FFFFFF);
        tv.setBackground(gd);
        tv.setOnClickListener(click);
        return tv;
    }

    // ==================== FULLSCREEN SPLIT SCREEN PICKER MENU ====================

    private static class SplitAppItem {
        final String pkg;
        final String label;
        final Drawable icon;

        SplitAppItem(String pkg, String label, Drawable icon) {
            this.pkg = pkg;
            this.label = label;
            this.icon = icon;
        }
    }

    private List<SplitAppItem> loadSplitAppChoices() {
        PackageManager pm = getPackageManager();
        Intent q = new Intent(Intent.ACTION_MAIN, null);
        q.addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> resolved = pm.queryIntentActivities(q, 0);

        Map<String, SplitAppItem> byPkg = new LinkedHashMap<>();
        for (ResolveInfo ri : resolved) {
            if (ri == null || ri.activityInfo == null) continue;
            String pkg = ri.activityInfo.packageName;
            if (pkg == null || pkg.equals(getPackageName()) || "com.android.launcher3".equals(pkg)) continue;
            if (byPkg.containsKey(pkg)) continue;
            CharSequence l = ri.loadLabel(pm);
            String label = (l != null && l.length() > 0) ? l.toString() : pkg;
            Drawable icon = null;
            try { icon = ri.loadIcon(pm); } catch (Exception ignored) {}
            byPkg.put(pkg, new SplitAppItem(pkg, label, icon));
        }

        // Put configured split/rail cockpit apps first so the driver rarely needs to scroll
        List<SplitAppItem> ordered = new ArrayList<>();
        List<String> priorityPkgs = new ArrayList<>();
        if (cfg != null) {
            if (!TextUtils.isEmpty(cfg.splitLeftPkg)) priorityPkgs.add(cfg.splitLeftPkg);
            if (!TextUtils.isEmpty(cfg.splitRightPkg)) priorityPkgs.add(cfg.splitRightPkg);
            if (!TextUtils.isEmpty(cfg.splitLeftFallbackPkg)) priorityPkgs.add(cfg.splitLeftFallbackPkg);
            for (ConfigStore.AppSlot slot : cfg.railApps) {
                if (!TextUtils.isEmpty(slot.packageName)) priorityPkgs.add(slot.packageName);
            }
        }
        priorityPkgs.add("com.openradar.app");
        priorityPkgs.add("com.highwayradar.app");
        priorityPkgs.add("com.spotify.music");
        priorityPkgs.add("com.waze");
        priorityPkgs.add("com.google.android.apps.maps");
        priorityPkgs.add("com.google.android.youtube");
        priorityPkgs.add("com.android.chrome");

        for (String p : priorityPkgs) {
            SplitAppItem item = byPkg.remove(p);
            if (item != null) ordered.add(item);
        }

        List<SplitAppItem> rest = new ArrayList<>(byPkg.values());
        Collections.sort(rest, (a, b) -> a.label.compareToIgnoreCase(b.label));
        ordered.addAll(rest);
        return ordered;
    }

    private String labelForPkg(List<SplitAppItem> apps, String pkg) {
        if (pkg == null) return "Select App";
        for (SplitAppItem item : apps) {
            if (pkg.equals(item.pkg)) return item.label;
        }
        return pkg;
    }

    private void openSplitPickerUi() {
        openSplitPickerUi(null);
    }

    private void openSplitPickerUi(String overrideLeftPkg) {
        if (splitPickerOpen || isCurtainActive() || !Settings.canDrawOverlays(this)) return;
        if (shadeOpen) closeGestureShade();
        if (appsSwitcherOpen) closeAppSwitcher();
        if (gpsSheetOpen) closeGpsSheet();
        setRailExpanded(false);
        splitPickerOpen = true;
        applyChromeVisibility();

        final boolean dark = isNightTheme();
        final List<SplitAppItem> apps = loadSplitAppChoices();
        if (apps.size() < 2) {
            Toast.makeText(this, "Need at least 2 installed apps for split screen", Toast.LENGTH_SHORT).show();
            splitPickerOpen = false;
            applyChromeVisibility();
            return;
        }

        // Pre-select the requested app (if opened from Apps Switcher) or user's programmed default split pair
        String defLeft = !TextUtils.isEmpty(overrideLeftPkg) && ConfigStore.isInstalled(getPackageManager(), overrideLeftPkg)
                ? overrideLeftPkg
                : ((cfg != null) ? cfg.getEffectiveSplitLeft(this) : null);
        String defRight = (cfg != null) ? cfg.getEffectiveSplitRight(this) : null;
        if (TextUtils.isEmpty(defLeft)) defLeft = apps.get(0).pkg;
        if (TextUtils.isEmpty(defRight) || defRight.equals(defLeft)) {
            for (SplitAppItem item : apps) {
                if (!item.pkg.equals(defLeft)) {
                    defRight = item.pkg;
                    break;
                }
            }
        }
        final String[] selLeft = new String[]{defLeft};
        final String[] selRight = new String[]{defRight};

        // Ensure 3 programmable preset slots always exist
        if (cfg != null) {
            if (cfg.splitPresets == null) cfg.splitPresets = ConfigStore.createDefaultSplitPresets();
            while (cfg.splitPresets.size() < 3) {
                cfg.splitPresets.add(new ConfigStore.SplitPreset("", defLeft, defRight));
            }
        }

        int txtPrimary = dark ? 0xFFFFFFFF : 0xFF0A0E17;
        int txtMuted = dark ? 0xFFCBD5E1 : 0xFF334155;
        int tileBg = dark ? 0xFF172031 : 0xFFE2E8F0;
        int colBg = dark ? 0xFF0D131F : 0xFFFFFFFF;
        int colBorder = dark ? 0xFF2B3950 : 0xFFCBD5E1;

        FrameLayout backdrop = new FrameLayout(this) {
            @Override
            public boolean dispatchKeyEvent(KeyEvent event) {
                if (event.getKeyCode() == KeyEvent.KEYCODE_BACK && event.getAction() == KeyEvent.ACTION_UP) {
                    closeSplitPicker();
                    return true;
                }
                return super.dispatchKeyEvent(event);
            }
        };
        backdrop.setBackgroundColor(dark ? 0xFD070B12 : 0xFDF4F7FB);

        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(px(14), px(8), px(14), px(8));

        // Top accent stripe
        View accentLine = new View(this);
        accentLine.setBackgroundColor(accentColor());
        LinearLayout.LayoutParams acLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, px(3));
        acLp.setMargins(0, 0, 0, px(6));
        panel.addView(accentLine, acLp);

        // Header bar
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(px(4), 0, px(4), px(6));

        TextView title = new TextView(this);
        title.setText(brandPrefix() + " SPLIT MENU");
        title.setTextColor(accentBright());
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19.5f);
        title.setTypeface(Typeface.create("sans-serif-condensed", Typeface.BOLD));
        title.setMaxLines(1);
        title.setEllipsize(TextUtils.TruncateAt.END);
        header.addView(title, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        final TextView leftHeader = new TextView(this);
        final TextView rightHeader = new TextView(this);
        final Map<String, View> leftTiles = new LinkedHashMap<>();
        final Map<String, View> rightTiles = new LinkedHashMap<>();
        final List<TextView> presetBtns = new ArrayList<>();
        final TextView saveDefBtn = new TextView(this);

        final Runnable refreshSelection = () -> {
            leftHeader.setText("LEFT:  " + labelForPkg(apps, selLeft[0]));
            rightHeader.setText("RIGHT:  " + labelForPkg(apps, selRight[0]));
            for (Map.Entry<String, View> e : leftTiles.entrySet()) {
                boolean active = e.getKey().equals(selLeft[0]);
                GradientDrawable gd = new GradientDrawable();
                gd.setColor(active ? accentDarkTint() : tileBg);
                gd.setCornerRadius(px(10));
                gd.setStroke(px(active ? 2 : 1), active ? accentBright() : 0x33FFFFFF);
                e.getValue().setBackground(gd);
            }
            for (Map.Entry<String, View> e : rightTiles.entrySet()) {
                boolean active = e.getKey().equals(selRight[0]);
                GradientDrawable gd = new GradientDrawable();
                gd.setColor(active ? 0xFF0E2F26 : tileBg);
                gd.setCornerRadius(px(10));
                gd.setStroke(px(active ? 2 : 1), active ? 0xFF22C55E : 0x33FFFFFF);
                e.getValue().setBackground(gd);
            }
            if (cfg != null && cfg.splitPresets != null) {
                for (int i = 0; i < presetBtns.size() && i < cfg.splitPresets.size(); i++) {
                    ConfigStore.SplitPreset sp = cfg.splitPresets.get(i);
                    TextView pb = presetBtns.get(i);
                    String pLabel = (i + 1) + ": "
                            + ConfigStore.getShortAppLabel(this, sp.leftPkg) + " + "
                            + ConfigStore.getShortAppLabel(this, sp.rightPkg);
                    pb.setText(pLabel);
                    boolean match = sp.leftPkg.equals(selLeft[0]) && sp.rightPkg.equals(selRight[0]);
                    GradientDrawable pBg = new GradientDrawable();
                    pBg.setColor(match ? 0xFF1D3B5E : (dark ? 0xFF151E2E : 0xFFE2E8F0));
                    pBg.setCornerRadius(px(9));
                    pBg.setStroke(px(match ? 2 : 1), match ? 0xFF38BDF8 : 0xFF475569);
                    pb.setBackground(pBg);
                    pb.setTextColor(match ? Color.WHITE : txtPrimary);
                }
            }
            boolean isDefault = cfg != null
                    && selLeft[0].equals(cfg.splitLeftPkg)
                    && selRight[0].equals(cfg.splitRightPkg);
            saveDefBtn.setText(isDefault ? "★ Boot Default" : "★ Save Default");
            GradientDrawable sdBg = new GradientDrawable();
            sdBg.setColor(isDefault ? 0xFF153B2B : (dark ? 0xFF1E293B : 0xFFE2E8F0));
            sdBg.setCornerRadius(px(11));
            sdBg.setStroke(px(isDefault ? 2 : 1), isDefault ? 0xFF4ADE80 : 0x55FFFFFF);
            saveDefBtn.setBackground(sdBg);
            saveDefBtn.setTextColor(isDefault ? 0xFF4ADE80 : txtPrimary);
        };

        TextView swapBtn = makeHeaderPill("⇄ Swap", dark ? 0xFF1E293B : 0xFFE2E8F0, 0xFF64748B, txtPrimary, v -> {
            String tmp = selLeft[0];
            selLeft[0] = selRight[0];
            selRight[0] = tmp;
            refreshSelection.run();
        });
        LinearLayout.LayoutParams swLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        swLp.setMargins(0, 0, px(8), 0);
        header.addView(swapBtn, swLp);

        TextView exitSplitBtn = makeHeaderPill("▢ Fullscreen", dark ? 0xFF1E293B : 0xFFE2E8F0, 0xFF64748B, txtPrimary, v -> {
            String target = selLeft[0];
            closeSplitPicker();
            AppLauncher.launchPackage(this, target);
        });
        LinearLayout.LayoutParams exLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        exLp.setMargins(0, 0, px(10), 0);
        header.addView(exitSplitBtn, exLp);

        TextView closeBtn = new TextView(this);
        closeBtn.setText("✕");
        closeBtn.setTextColor(Color.WHITE);
        closeBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f);
        closeBtn.setTypeface(Typeface.DEFAULT_BOLD);
        closeBtn.setGravity(Gravity.CENTER);
        closeBtn.setIncludeFontPadding(false);
        GradientDrawable closeBg = new GradientDrawable();
        closeBg.setColor(dark ? 0xFF334155 : 0xFF475569);
        closeBg.setCornerRadius(px(9));
        closeBg.setStroke(px(1), 0x66FFFFFF);
        closeBtn.setBackground(closeBg);
        closeBtn.setOnClickListener(v -> closeSplitPicker());
        header.addView(closeBtn, new LinearLayout.LayoutParams(px(46), px(36)));
        panel.addView(header);

        // Programmable Quick Presets bar (tap to load / tap again to launch; long-press to program!)
        if (cfg != null && cfg.splitPresets != null && !cfg.splitPresets.isEmpty()) {
            LinearLayout presetRow = new LinearLayout(this);
            presetRow.setOrientation(LinearLayout.HORIZONTAL);
            presetRow.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams prLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, px(38));
            prLp.setMargins(0, 0, 0, px(7));
            int count = Math.min(3, cfg.splitPresets.size());
            for (int i = 0; i < count; i++) {
                final int slotIdx = i;
                TextView pb = new TextView(this);
                pb.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
                pb.setTypeface(Typeface.DEFAULT_BOLD);
                pb.setGravity(Gravity.CENTER);
                pb.setMaxLines(1);
                pb.setEllipsize(TextUtils.TruncateAt.END);
                pb.setPadding(px(8), 0, px(8), 0);
                pb.setOnClickListener(v -> {
                    ConfigStore.SplitPreset sp = cfg.splitPresets.get(slotIdx);
                    if (TextUtils.isEmpty(sp.leftPkg) || TextUtils.isEmpty(sp.rightPkg)) return;
                    if (!ConfigStore.isInstalled(getPackageManager(), sp.leftPkg)
                            || !ConfigStore.isInstalled(getPackageManager(), sp.rightPkg)) {
                        Toast.makeText(this, "One of Preset #" + (slotIdx + 1) + " apps isn't installed — hold to reprogram", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    boolean alreadySelected = sp.leftPkg.equals(selLeft[0]) && sp.rightPkg.equals(selRight[0]);
                    selLeft[0] = sp.leftPkg;
                    selRight[0] = sp.rightPkg;
                    refreshSelection.run();
                    if (alreadySelected) {
                        closeSplitPicker();
                        AppLauncher.launchSplitPair(this, sp.leftPkg, sp.rightPkg);
                    }
                });
                pb.setOnLongClickListener(v -> {
                    ConfigStore.SplitPreset sp = cfg.splitPresets.get(slotIdx);
                    sp.leftPkg = selLeft[0];
                    sp.rightPkg = selRight[0];
                    sp.label = "";
                    cfg.save(this);
                    refreshSelection.run();
                    Toast.makeText(this, "Saved Preset #" + (slotIdx + 1) + ": "
                            + ConfigStore.getShortAppLabel(this, selLeft[0]) + " + "
                            + ConfigStore.getShortAppLabel(this, selRight[0]), Toast.LENGTH_SHORT).show();
                    return true;
                });
                LinearLayout.LayoutParams pbLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f);
                pbLp.setMargins(i == 0 ? 0 : px(4), 0, i == count - 1 ? 0 : px(4), 0);
                presetRow.addView(pb, pbLp);
                presetBtns.add(pb);
            }
            panel.addView(presetRow, prLp);
        }

        // Two side-by-side columns: LEFT SCREEN | RIGHT SCREEN
        LinearLayout columns = new LinearLayout(this);
        columns.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams colsLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        colsLp.setMargins(0, 0, 0, px(8));
        panel.addView(columns, colsLp);

        LinearLayout leftCol = buildSplitColumn(leftHeader, accentBright(), colBg, colBorder, apps, leftTiles, txtPrimary, pkg -> {
            if (pkg.equals(selRight[0])) {
                selRight[0] = selLeft[0];
            }
            selLeft[0] = pkg;
            refreshSelection.run();
        });
        LinearLayout.LayoutParams lcLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f);
        lcLp.setMargins(0, 0, px(6), 0);
        columns.addView(leftCol, lcLp);

        LinearLayout rightCol = buildSplitColumn(rightHeader, 0xFF22C55E, colBg, colBorder, apps, rightTiles, txtPrimary, pkg -> {
            if (pkg.equals(selLeft[0])) {
                selLeft[0] = selRight[0];
            }
            selRight[0] = pkg;
            refreshSelection.run();
        });
        LinearLayout.LayoutParams rcLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f);
        rcLp.setMargins(px(6), 0, 0, 0);
        columns.addView(rightCol, rcLp);

        // Bottom CTA row
        LinearLayout footer = new LinearLayout(this);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setLayoutParams(new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, px(48)));

        TextView launchBtn = new TextView(this);
        launchBtn.setText("◫  LAUNCH SPLIT SCREEN");
        launchBtn.setTextColor(onAccentText());
        launchBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17.5f);
        launchBtn.setTypeface(Typeface.DEFAULT_BOLD);
        launchBtn.setGravity(Gravity.CENTER);
        GradientDrawable lbBg = new GradientDrawable();
        lbBg.setColor(accentColor());
        lbBg.setCornerRadius(px(11));
        lbBg.setStroke(px(1), accentBorder());
        launchBtn.setBackground(lbBg);
        launchBtn.setOnClickListener(v -> {
            String l = selLeft[0];
            String r = selRight[0];
            closeSplitPicker();
            AppLauncher.launchSplitPair(this, l, r);
        });
        LinearLayout.LayoutParams lbLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 2.1f);
        lbLp.setMargins(0, 0, px(8), 0);
        footer.addView(launchBtn, lbLp);

        saveDefBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        saveDefBtn.setTypeface(Typeface.DEFAULT_BOLD);
        saveDefBtn.setGravity(Gravity.CENTER);
        saveDefBtn.setOnClickListener(v -> {
            if (cfg != null) {
                cfg.splitLeftPkg = selLeft[0];
                cfg.splitRightPkg = selRight[0];
                cfg.save(this);
                refreshSelection.run();
                Toast.makeText(this, "Default Split saved: " + labelForPkg(apps, selLeft[0])
                        + " + " + labelForPkg(apps, selRight[0]), Toast.LENGTH_SHORT).show();
            }
        });
        footer.addView(saveDefBtn, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f));
        panel.addView(footer);

        TextView presetHint = new TextView(this);
        presetHint.setText("Tap preset to load (tap again to launch)  •  Hold preset 1-3 to program current pair");
        presetHint.setTextColor(txtMuted);
        presetHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        presetHint.setTypeface(Typeface.DEFAULT_BOLD);
        presetHint.setGravity(Gravity.CENTER);
        presetHint.setPadding(0, px(3), 0, 0);
        panel.addView(presetHint);

        refreshSelection.run();

        backdrop.addView(panel, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.FILL));

        splitPickerBackdrop = backdrop;
        WindowManager.LayoutParams slp = overlayParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                Gravity.TOP | Gravity.START, 0, 0, true);
        slp.flags |= WindowManager.LayoutParams.FLAG_FULLSCREEN;
        safeAddOverlay(splitPickerBackdrop, slp);
    }

    private TextView makeHeaderPill(String text, int bg, int stroke, int fg, View.OnClickListener click) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(fg);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(px(12), px(7), px(12), px(7));
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(bg);
        gd.setCornerRadius(px(9));
        gd.setStroke(px(1), stroke);
        tv.setBackground(gd);
        tv.setOnClickListener(click);
        return tv;
    }

    private interface OnPkgSelected {
        void onSelect(String pkg);
    }

    private LinearLayout buildSplitColumn(
            TextView headerView, int accentColor, int colBg, int colBorder,
            List<SplitAppItem> apps, Map<String, View> tileMap, int txtPrimary, OnPkgSelected onSelect) {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(px(8), px(8), px(8), px(8));
        GradientDrawable cBg = new GradientDrawable();
        cBg.setColor(colBg);
        cBg.setCornerRadius(px(12));
        cBg.setStroke(px(1), colBorder);
        col.setBackground(cBg);

        headerView.setTextColor(accentColor);
        headerView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        headerView.setTypeface(Typeface.DEFAULT_BOLD);
        headerView.setMaxLines(1);
        headerView.setEllipsize(TextUtils.TruncateAt.END);
        headerView.setPadding(px(6), px(2), px(6), px(8));
        col.addView(headerView);

        ScrollView sv = new ScrollView(this);
        sv.setVerticalScrollBarEnabled(true);
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);

        for (SplitAppItem item : apps) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(px(10), px(8), px(10), px(8));
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, px(50));
            rlp.setMargins(0, 0, 0, px(6));
            row.setLayoutParams(rlp);

            if (item.icon != null) {
                ImageView iv = new ImageView(this);
                iv.setImageDrawable(item.icon);
                LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(px(32), px(32));
                ilp.setMargins(0, 0, px(10), 0);
                row.addView(iv, ilp);
            }

            TextView tv = new TextView(this);
            tv.setText(item.label);
            tv.setTextColor(txtPrimary);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
            tv.setTypeface(Typeface.DEFAULT_BOLD);
            tv.setMaxLines(1);
            tv.setEllipsize(TextUtils.TruncateAt.END);
            row.addView(tv, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

            row.setOnClickListener(v -> onSelect.onSelect(item.pkg));
            tileMap.put(item.pkg, row);
            list.addView(row);
        }

        sv.addView(list);
        col.addView(sv, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        return col;
    }

    private void closeSplitPicker() {
        safeRemove(splitPickerBackdrop);
        splitPickerBackdrop = null;
        splitPickerOpen = false;
        applyChromeVisibility();
    }

    // ==================== RECENTS & FULLSCREEN APPS / TASK SWITCHER ====================

    private void triggerRecentsOrAppSwitcher() {
        // Wait 150ms after closing shadeBackdrop so WindowManager settles focus cleanly
        handler.postDelayed(() -> {
            StingerAccessibilityService acc = StingerAccessibilityService.getInstance();
            if (acc == null) {
                ensureAccessibilityRegistered();
                Log.w(TAG, "Accessibility not bound when Apps tapped -> opening Stinger Apps & Task Switcher");
                openAppSwitcherUi();
                return;
            }
            final long t0 = SystemClock.uptimeMillis();
            boolean ok = acc.showRecents();
            if (!ok) {
                Log.w(TAG, "GLOBAL_ACTION_RECENTS returned false -> opening Stinger Apps & Task Switcher");
                openAppSwitcherUi();
                return;
            }
            // Verify native Android 15 Overview/Recents actually opened; Carlinkit SdLauncher3 often
            // ignores GLOBAL_ACTION_RECENTS when a 3rd-party launcher is set as default HOME.
            handler.postDelayed(() -> {
                if (appsSwitcherOpen || shadeOpen || splitPickerOpen || isCurtainActive()) return;
                StingerAccessibilityService a2 = StingerAccessibilityService.getInstance();
                String top = (a2 != null) ? a2.getCurrentTopPackage() : "";
                boolean nativeOpened = a2 != null && (
                        a2.wasPackageActivatedSince("com.android.launcher3", t0)
                                || a2.wasPackageActivatedSince("com.android.systemui", t0)
                                || "com.android.launcher3".equals(top)
                );
                if (!nativeOpened) {
                    Log.w(TAG, "Native Recents did not appear (top=" + top + ") -> opening Stinger Apps & Task Switcher");
                    openAppSwitcherUi();
                }
            }, 460);
        }, 150);
    }

    private List<SplitAppItem> loadRecentAppItems(List<SplitAppItem> allInstalled) {
        Map<String, SplitAppItem> byPkg = new LinkedHashMap<>();
        for (SplitAppItem item : allInstalled) {
            byPkg.put(item.pkg, item);
        }
        List<SplitAppItem> recent = new ArrayList<>();
        Map<String, Boolean> added = new LinkedHashMap<>();

        // 1. Most-recently-used user apps tracked live by StingerAccessibilityService
        StingerAccessibilityService acc = StingerAccessibilityService.getInstance();
        if (acc != null) {
            for (String p : acc.getRecentUserApps()) {
                SplitAppItem it = byPkg.get(p);
                if (it != null && !added.containsKey(p)) {
                    added.put(p, true);
                    recent.add(it);
                }
            }
        }

        // 2. Any visible running user app processes reported by ActivityManager
        try {
            ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
            if (am != null) {
                List<ActivityManager.RunningAppProcessInfo> procs = am.getRunningAppProcesses();
                if (procs != null) {
                    for (ActivityManager.RunningAppProcessInfo pi : procs) {
                        if (pi == null || pi.pkgList == null) continue;
                        for (String p : pi.pkgList) {
                            SplitAppItem it = byPkg.get(p);
                            if (it != null && !added.containsKey(p)) {
                                added.put(p, true);
                                recent.add(it);
                            }
                        }
                    }
                }
            }
        } catch (Exception ignored) {}

        // 3. Ensure primary cockpit apps appear even immediately after a fresh restart
        if (recent.isEmpty() && cfg != null) {
            String[] seeds = new String[]{
                    cfg.getEffectiveSplitLeft(this),
                    cfg.getEffectiveSplitRight(this)
            };
            for (String p : seeds) {
                SplitAppItem it = byPkg.get(p);
                if (it != null && !added.containsKey(p)) {
                    added.put(p, true);
                    recent.add(it);
                }
            }
            for (ConfigStore.AppSlot slot : cfg.railApps) {
                SplitAppItem it = byPkg.get(slot.packageName);
                if (it != null && !added.containsKey(slot.packageName)) {
                    added.put(slot.packageName, true);
                    recent.add(it);
                }
            }
        }
        return recent;
    }

    private boolean isPackageProcessRunning(String pkg) {
        if (TextUtils.isEmpty(pkg)) return false;
        try {
            ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
            if (am == null) return false;
            List<ActivityManager.RunningAppProcessInfo> procs = am.getRunningAppProcesses();
            if (procs == null) return false;
            for (ActivityManager.RunningAppProcessInfo pi : procs) {
                if (pi == null || pi.pkgList == null) continue;
                for (String p : pi.pkgList) {
                    if (pkg.equals(p)) return true;
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    private void openAppForceStopSettings(String pkg) {
        if (TextUtils.isEmpty(pkg)) return;
        closeAppSwitcher();
        try {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            i.setData(Uri.fromParts("package", pkg, null));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Exception e) {
            Toast.makeText(this, "Could not open App Info for " + pkg, Toast.LENGTH_SHORT).show();
        }
    }

    private void terminateApp(String pkg, String label, Runnable onListRefresh) {
        if (TextUtils.isEmpty(pkg)) return;
        StingerAccessibilityService acc = StingerAccessibilityService.getInstance();
        String curTop = (acc != null) ? acc.getCurrentTopPackage() : "";
        boolean wasForeground = pkg.equals(curTop);

        if (wasForeground) {
            // Move app to background first so Android permits killing its background process
            Intent home = new Intent(this, HomeActivity.class);
            home.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            try { startActivity(home); } catch (Exception ignored) {}
        }

        if (acc != null) acc.removeFromRecentApps(pkg);

        handler.postDelayed(() -> {
            try {
                ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
                if (am != null) {
                    am.killBackgroundProcesses(pkg);
                }
            } catch (Exception e) {
                Log.w(TAG, "killBackgroundProcesses failed for " + pkg + ": " + e.getMessage());
            }
            if (onListRefresh != null) onListRefresh.run();

            // Check shortly after: if the app holds an active foreground service (e.g. HighwayRadar/Spotify),
            // jump straight to Android's native App Info -> Force Stop button so the user can stop it in 1 tap.
            handler.postDelayed(() -> {
                if (isPackageProcessRunning(pkg)) {
                    Toast.makeText(this, label + " has an active service — tap Force Stop", Toast.LENGTH_SHORT).show();
                    openAppForceStopSettings(pkg);
                } else {
                    Toast.makeText(this, "Ended " + label, Toast.LENGTH_SHORT).show();
                }
            }, 350);
        }, wasForeground ? 220 : 20);
    }

    private void openAppSwitcherUi() {
        if (appsSwitcherOpen || isCurtainActive() || !Settings.canDrawOverlays(this)) return;
        if (shadeOpen) closeGestureShade();
        if (splitPickerOpen) closeSplitPicker();
        if (gpsSheetOpen) closeGpsSheet();
        setRailExpanded(false);
        appsSwitcherOpen = true;
        applyChromeVisibility();

        final boolean dark = isNightTheme();
        final List<SplitAppItem> allApps = loadSplitAppChoices();
        final int txtPrimary = dark ? 0xFFFFFFFF : 0xFF0A0E17;
        final int txtMuted = dark ? 0xFFCBD5E1 : 0xFF334155;
        final int cardBg = dark ? 0xFF151E2E : 0xFFE2E8F0;
        final int cardBorder = dark ? 0xFF2D3C54 : 0xFFCBD5E1;

        FrameLayout backdrop = new FrameLayout(this) {
            @Override
            public boolean dispatchKeyEvent(KeyEvent event) {
                if (event.getKeyCode() == KeyEvent.KEYCODE_BACK && event.getAction() == KeyEvent.ACTION_UP) {
                    closeAppSwitcher();
                    return true;
                }
                return super.dispatchKeyEvent(event);
            }
        };
        backdrop.setBackgroundColor(dark ? 0xFD070B12 : 0xFDF4F7FB);

        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(px(14), px(8), px(14), px(8));

        // Top accent bar
        View accentLine = new View(this);
        accentLine.setBackgroundColor(accentColor());
        LinearLayout.LayoutParams acLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, px(3));
        acLp.setMargins(0, 0, 0, px(7));
        panel.addView(accentLine, acLp);

        // Header bar
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(px(4), 0, px(4), px(8));

        TextView title = new TextView(this);
        title.setText(brandPrefix() + " APPS");
        title.setTextColor(accentBright());
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19.5f);
        title.setTypeface(Typeface.create("sans-serif-condensed", Typeface.BOLD));
        title.setMaxLines(1);
        title.setEllipsize(TextUtils.TruncateAt.END);
        header.addView(title, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        final boolean[] showAllTab = new boolean[]{false};
        final TextView tabRecentBtn = makeHeaderPill("Recent / Tasks", accentColor(), accentBorder(), onAccentText(), null);
        final TextView tabAllBtn = makeHeaderPill("All Apps (" + allApps.size() + ")", dark ? 0xFF1E293B : 0xFFE2E8F0, 0xFF64748B, txtPrimary, null);
        final ScrollView contentScroll = new ScrollView(this);
        final LinearLayout contentHost = new LinearLayout(this);
        contentHost.setOrientation(LinearLayout.VERTICAL);
        contentScroll.addView(contentHost);

        final Runnable[] renderBody = new Runnable[1];
        renderBody[0] = () -> {
            if (!appsSwitcherOpen) return;
            contentHost.removeAllViews();
            List<SplitAppItem> recentApps = loadRecentAppItems(allApps);
            tabRecentBtn.setText("Recent (" + recentApps.size() + ")");

            // Style active tab
            GradientDrawable rBg = new GradientDrawable();
            rBg.setColor(!showAllTab[0] ? accentColor() : (dark ? 0xFF1E293B : 0xFFE2E8F0));
            rBg.setCornerRadius(px(9));
            rBg.setStroke(px(1), !showAllTab[0] ? accentBorder() : 0xFF64748B);
            tabRecentBtn.setBackground(rBg);
            tabRecentBtn.setTextColor(!showAllTab[0] ? onAccentText() : txtPrimary);

            GradientDrawable aBg = new GradientDrawable();
            aBg.setColor(showAllTab[0] ? accentColor() : (dark ? 0xFF1E293B : 0xFFE2E8F0));
            aBg.setCornerRadius(px(9));
            aBg.setStroke(px(1), showAllTab[0] ? accentBorder() : 0xFF64748B);
            tabAllBtn.setBackground(aBg);
            tabAllBtn.setTextColor(showAllTab[0] ? onAccentText() : txtPrimary);

            if (!showAllTab[0]) {
                // Recent / Running Tasks list with Switch, Split, End, and Force-Stop Info buttons
                StingerAccessibilityService acc = StingerAccessibilityService.getInstance();
                String activeTop = (acc != null) ? acc.getLastUserAppPackage() : "";

                if (recentApps.isEmpty()) {
                    TextView empty = new TextView(this);
                    empty.setText("No recent apps tracked yet — tap All Apps above to launch an app.");
                    empty.setTextColor(txtMuted);
                    empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
                    empty.setGravity(Gravity.CENTER);
                    empty.setPadding(px(16), px(40), px(16), px(40));
                    contentHost.addView(empty);
                    return;
                }

                for (SplitAppItem item : recentApps) {
                    boolean isCurrent = item.pkg.equals(activeTop);
                    LinearLayout row = new LinearLayout(this);
                    row.setOrientation(LinearLayout.HORIZONTAL);
                    row.setGravity(Gravity.CENTER_VERTICAL);
                    row.setPadding(px(10), px(6), px(10), px(6));
                    GradientDrawable rowBg = new GradientDrawable();
                    rowBg.setColor(cardBg);
                    rowBg.setCornerRadius(px(11));
                    rowBg.setStroke(px(isCurrent ? 2 : 1), isCurrent ? 0xFF38BDF8 : cardBorder);
                    row.setBackground(rowBg);
                    LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT, px(58));
                    rlp.setMargins(0, 0, 0, px(7));

                    // Left clickable zone: switch to app
                    LinearLayout appArea = new LinearLayout(this);
                    appArea.setOrientation(LinearLayout.HORIZONTAL);
                    appArea.setGravity(Gravity.CENTER_VERTICAL);
                    if (item.icon != null) {
                        ImageView iv = new ImageView(this);
                        iv.setImageDrawable(item.icon);
                        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(px(38), px(38));
                        ilp.setMargins(0, 0, px(10), 0);
                        appArea.addView(iv, ilp);
                    }
                    LinearLayout txtCol = new LinearLayout(this);
                    txtCol.setOrientation(LinearLayout.VERTICAL);
                    TextView nameTv = new TextView(this);
                    nameTv.setText(item.label);
                    nameTv.setTextColor(txtPrimary);
                    nameTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f);
                    nameTv.setTypeface(Typeface.DEFAULT_BOLD);
                    nameTv.setMaxLines(1);
                    nameTv.setEllipsize(TextUtils.TruncateAt.END);
                    txtCol.addView(nameTv);

                    TextView subTv = new TextView(this);
                    subTv.setText(isCurrent ? "Active  •  Tap to switch" : "Tap to switch");
                    subTv.setTextColor(isCurrent ? 0xFF38BDF8 : txtMuted);
                    subTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
                    subTv.setTypeface(Typeface.DEFAULT_BOLD);
                    txtCol.addView(subTv);
                    appArea.addView(txtCol, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
                    appArea.setOnClickListener(v -> {
                        closeAppSwitcher();
                        AppLauncher.launchPackage(this, item.pkg);
                    });
                    row.addView(appArea, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f));

                    // Action buttons: Split | End | Force Stop Info
                    TextView splitBtn = makeHeaderPill("◫ Split", 0xFF1E3A5F, 0xFF38BDF8, Color.WHITE, v -> {
                        closeAppSwitcher();
                        openSplitPickerUi(item.pkg);
                    });
                    LinearLayout.LayoutParams spLp = new LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT, px(40));
                    spLp.setMargins(px(6), 0, px(6), 0);
                    splitBtn.setGravity(Gravity.CENTER);
                    row.addView(splitBtn, spLp);

                    TextView endBtn = makeHeaderPill("✕ End", 0xFF5C1922, 0xFFFF4D5A, Color.WHITE, v ->
                            terminateApp(item.pkg, item.label, renderBody[0]));
                    LinearLayout.LayoutParams enLp = new LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT, px(40));
                    enLp.setMargins(0, 0, px(6), 0);
                    endBtn.setGravity(Gravity.CENTER);
                    row.addView(endBtn, enLp);

                    TextView infoBtn = makeHeaderPill("⚙ Stop", dark ? 0xFF28354B : 0xFFCBD5E1, 0xFF64748B, txtPrimary, v ->
                            openAppForceStopSettings(item.pkg));
                    infoBtn.setGravity(Gravity.CENTER);
                    row.addView(infoBtn, new LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT, px(40)));

                    contentHost.addView(row, rlp);
                }
            } else {
                // All Installed Apps 4-column touch grid
                GridLayout grid = new GridLayout(this);
                grid.setColumnCount(4);
                int screenW = getResources().getDisplayMetrics().widthPixels;
                int cellW = Math.max(px(140), (screenW - px(44)) / 4);

                for (SplitAppItem item : allApps) {
                    LinearLayout cell = new LinearLayout(this);
                    cell.setOrientation(LinearLayout.VERTICAL);
                    cell.setGravity(Gravity.CENTER);
                    cell.setPadding(px(6), px(10), px(6), px(10));
                    GradientDrawable cBg = new GradientDrawable();
                    cBg.setColor(cardBg);
                    cBg.setCornerRadius(px(10));
                    cBg.setStroke(px(1), cardBorder);
                    cell.setBackground(cBg);

                    GridLayout.LayoutParams glp = new GridLayout.LayoutParams();
                    glp.width = cellW - px(8);
                    glp.height = px(88);
                    glp.setMargins(px(4), px(4), px(4), px(4));
                    cell.setLayoutParams(glp);

                    if (item.icon != null) {
                        ImageView iv = new ImageView(this);
                        iv.setImageDrawable(item.icon);
                        cell.addView(iv, new LinearLayout.LayoutParams(px(40), px(40)));
                    }
                    TextView tv = new TextView(this);
                    tv.setText(item.label);
                    tv.setTextColor(txtPrimary);
                    tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
                    tv.setTypeface(Typeface.DEFAULT_BOLD);
                    tv.setGravity(Gravity.CENTER);
                    tv.setMaxLines(1);
                    tv.setEllipsize(TextUtils.TruncateAt.END);
                    tv.setPadding(0, px(5), 0, 0);
                    cell.addView(tv);

                    cell.setOnClickListener(v -> {
                        closeAppSwitcher();
                        AppLauncher.launchPackage(this, item.pkg);
                    });
                    cell.setOnLongClickListener(v -> {
                        closeAppSwitcher();
                        openSplitPickerUi(item.pkg);
                        return true;
                    });
                    grid.addView(cell);
                }
                contentHost.addView(grid);
            }
        };

        tabRecentBtn.setOnClickListener(v -> {
            showAllTab[0] = false;
            renderBody[0].run();
        });
        tabAllBtn.setOnClickListener(v -> {
            showAllTab[0] = true;
            renderBody[0].run();
        });

        LinearLayout.LayoutParams trLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        trLp.setMargins(0, 0, px(8), 0);
        header.addView(tabRecentBtn, trLp);

        LinearLayout.LayoutParams taLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        taLp.setMargins(0, 0, px(8), 0);
        header.addView(tabAllBtn, taLp);

        TextView clearBgBtn = makeHeaderPill("✕ Clear BG", dark ? 0xFF3B131C : 0xFFFDE2E4, 0xFFFF4D5A, dark ? 0xFFFFB4BC : 0xFFB91C1C, v -> {
            ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
            StingerAccessibilityService acc = StingerAccessibilityService.getInstance();
            String activeTop = (acc != null) ? acc.getLastUserAppPackage() : "";
            int killed = 0;
            for (SplitAppItem item : loadRecentAppItems(allApps)) {
                if (item.pkg.equals(activeTop)) continue;
                try {
                    if (am != null) am.killBackgroundProcesses(item.pkg);
                    if (acc != null) acc.removeFromRecentApps(item.pkg);
                    killed++;
                } catch (Exception ignored) {}
            }
            Toast.makeText(this, killed > 0 ? ("Cleared " + killed + " background app(s)") : "No background apps to clear", Toast.LENGTH_SHORT).show();
            renderBody[0].run();
        });
        LinearLayout.LayoutParams cbLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        cbLp.setMargins(0, 0, px(10), 0);
        header.addView(clearBgBtn, cbLp);

        TextView closeBtn = new TextView(this);
        closeBtn.setText("✕");
        closeBtn.setTextColor(Color.WHITE);
        closeBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f);
        closeBtn.setTypeface(Typeface.DEFAULT_BOLD);
        closeBtn.setGravity(Gravity.CENTER);
        closeBtn.setIncludeFontPadding(false);
        GradientDrawable closeBg = new GradientDrawable();
        closeBg.setColor(dark ? 0xFF334155 : 0xFF475569);
        closeBg.setCornerRadius(px(9));
        closeBg.setStroke(px(1), 0x66FFFFFF);
        closeBtn.setBackground(closeBg);
        closeBtn.setOnClickListener(v -> closeAppSwitcher());
        header.addView(closeBtn, new LinearLayout.LayoutParams(px(46), px(36)));
        panel.addView(header);

        panel.addView(contentScroll, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        TextView hint = new TextView(this);
        hint.setText("Tap app to switch  •  ✕ End closes background app (or opens Force Stop for active services)  •  Hold All Apps icon to Split");
        hint.setTextColor(txtMuted);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        hint.setTypeface(Typeface.DEFAULT_BOLD);
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(0, px(4), 0, 0);
        panel.addView(hint);

        backdrop.addView(panel, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.FILL));

        appsSwitcherBackdrop = backdrop;
        WindowManager.LayoutParams slp = overlayParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                Gravity.TOP | Gravity.START, 0, 0, true);
        slp.flags |= WindowManager.LayoutParams.FLAG_FULLSCREEN;
        safeAddOverlay(appsSwitcherBackdrop, slp);
        renderBody[0].run();
    }

    private void closeAppSwitcher() {
        safeRemove(appsSwitcherBackdrop);
        appsSwitcherBackdrop = null;
        appsSwitcherOpen = false;
        applyChromeVisibility();
    }

    // ==================== LIGHTWEIGHT SPLIT TRANSITION CURTAIN ====================

    private void showQuickCurtainUi(String message, long timeoutMs) {
        if (!Settings.canDrawOverlays(this) || wm == null) return;
        long clampedTimeout = Math.max(2000L, Math.min(12_000L, timeoutMs));
        handler.removeCallbacks(curtainTimeout);
        if (curtainView != null) {
            handler.postDelayed(curtainTimeout, clampedTimeout);
            applyChromeVisibility();
            return;
        }
        if (shadeOpen) closeGestureShade();
        if (splitPickerOpen) closeSplitPicker();
        if (appsSwitcherOpen) closeAppSwitcher();
        if (gpsSheetOpen) closeGpsSheet();
        setRailExpanded(false);

        curtainPlayAudio = false;
        curtainWaitForFirstPass = false;
        curtainBootReady = true;

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.setBackgroundColor(0xFF070B12);

        TextView brand = new TextView(this);
        brand.setText(brandName());
        brand.setTextColor(accentBright());
        brand.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f);
        brand.setTypeface(Typeface.create("sans-serif-condensed", Typeface.BOLD));
        brand.setGravity(Gravity.CENTER);
        box.addView(brand);

        TextView sub = new TextView(this);
        sub.setText(TextUtils.isEmpty(message) ? "LAUNCHING SPLIT SCREEN..." : message);
        sub.setTextColor(0xFF94A3B8);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        sub.setTypeface(Typeface.DEFAULT_BOLD);
        sub.setPadding(0, px(8), 0, 0);
        sub.setGravity(Gravity.CENTER);
        box.addView(sub);

        curtainView = box;
        WindowManager.LayoutParams lp = overlayParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                Gravity.TOP | Gravity.START, 0, 0, false);
        lp.flags |= WindowManager.LayoutParams.FLAG_FULLSCREEN;

        try {
            if (activeOverlayWm == null) resolveOverlayWindowManager();
            try {
                activeOverlayWm.addView(curtainView, lp);
                curtainWm = activeOverlayWm;
            } catch (Exception e) {
                if (usingA11yOverlay && wm != null) {
                    usingA11yOverlay = false;
                    activeOverlayWm = wm;
                    lp.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
                    wm.addView(curtainView, lp);
                    curtainWm = wm;
                } else {
                    throw e;
                }
            }
            applyChromeVisibility();
            handler.postDelayed(curtainTimeout, clampedTimeout);
        } catch (Exception e) {
            Log.w(TAG, "showQuickCurtainUi failed: " + e.getMessage());
            curtainView = null;
            curtainWm = null;
            applyChromeVisibility();
        }
    }

    // ==================== FULLSCREEN STARTUP MEDIA / BRANDED SPLASH CURTAIN ====================

    private void showBootCurtain(boolean playAudio, boolean waitForFirstPass, long timeoutMs, boolean previewMode) {
        if (!Settings.canDrawOverlays(this) || wm == null) {
            Log.w(TAG, "showBootCurtain skipped: SYSTEM_ALERT_WINDOW not granted");
            if (!previewMode) BootSequencer.onCurtainDismissed(this);
            return;
        }
        String mode = (cfg != null) ? BrandTheme.normalizeBootMediaMode(cfg.bootMediaMode) : BrandTheme.MODE_SPLASH;
        if (!previewMode && BrandTheme.MODE_OFF.equals(mode)) {
            Log.i(TAG, "Startup media mode is OFF -> skipping curtain");
            BootSequencer.onCurtainDismissed(this);
            return;
        }

        long clampedTimeout = Math.max(4000L, Math.min(35_000L, timeoutMs));
        handler.removeCallbacks(curtainTimeout);
        handler.removeCallbacks(curtainMinHoldComplete);
        if (curtainView != null) {
            curtainWaitForFirstPass = curtainWaitForFirstPass || waitForFirstPass;
            handler.postDelayed(curtainTimeout, clampedTimeout);
            applyChromeVisibility();
            return;
        }

        if (shadeOpen) closeGestureShade();
        if (splitPickerOpen) closeSplitPicker();
        if (appsSwitcherOpen) closeAppSwitcher();
        if (gpsSheetOpen) closeGpsSheet();
        setRailExpanded(false);

        curtainPlayAudio = playAudio && (cfg == null || cfg.bootMediaAudio);
        curtainWaitForFirstPass = waitForFirstPass;
        curtainBootReady = previewMode;
        curtainPreviewMode = previewMode;
        curtainHoldSatisfied = false;
        curtainPassCount = 0;
        curtainTapCount = 0;
        curtainTapWindowStart = 0L;

        final FrameLayout container = new FrameLayout(this);
        container.setBackgroundColor(Color.BLACK);
        container.setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        container.setOnClickListener(v -> {
            if (curtainPreviewMode || curtainBootReady) {
                Log.i(TAG, "Startup curtain tapped (preview=" + curtainPreviewMode + ", ready=" + curtainBootReady + ") -> dismissing");
                hideBootCurtain();
                return;
            }
            long now = SystemClock.uptimeMillis();
            if (now - curtainTapWindowStart > 900L) {
                curtainTapWindowStart = now;
                curtainTapCount = 1;
            } else {
                curtainTapCount++;
                if (curtainTapCount >= 3) {
                    Log.w(TAG, "Emergency triple-tap on startup media -> dismissing");
                    hideBootCurtain();
                }
            }
        });

        // Resolve what to render: Custom Video, Custom Image/GIF, Built-in Video, or Branded Splash
        final File customFile = BrandTheme.MODE_CUSTOM.equals(mode)
                ? StartupMediaManager.resolveCustomMediaFile(this, cfg)
                : null;
        final String customKind = (customFile != null)
                ? BrandTheme.resolveEffectiveKind(cfg != null ? cfg.bootMediaKind : BrandTheme.KIND_AUTO, customFile.getName(), null)
                : "";
        final int builtInResId = BrandTheme.MODE_BUILTIN.equals(mode)
                ? StartupMediaManager.getBuiltInBootVideoResId(this)
                : 0;
        final boolean useFitScale = cfg != null && BrandTheme.SCALE_FIT.equals(BrandTheme.normalizeBootMediaScale(cfg.bootMediaScale));
        final int holdMs = cfg != null ? BrandTheme.clampHoldMs(cfg.bootMediaMinHoldMs) : BrandTheme.DEFAULT_HOLD_MS;

        boolean attachedVideo = false;
        if (customFile != null && BrandTheme.KIND_VIDEO.equals(customKind)) {
            attachCurtainVideoSurface(container, customFile, 0, useFitScale, holdMs);
            attachedVideo = true;
        } else if (customFile != null && BrandTheme.KIND_IMAGE.equals(customKind)) {
            if (!renderCustomImageSplash(container, customFile, useFitScale, holdMs)) {
                renderBrandedSplash(container, holdMs);
            }
        } else if (builtInResId != 0) {
            attachCurtainVideoSurface(container, null, builtInResId, useFitScale, holdMs);
            attachedVideo = true;
        } else {
            renderBrandedSplash(container, holdMs);
        }

        if (previewMode) {
            TextView hint = new TextView(this);
            hint.setText("STARTUP PREVIEW  •  TAP ANYWHERE TO CLOSE");
            hint.setTextColor(0xCCFFFFFF);
            hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            hint.setTypeface(Typeface.DEFAULT_BOLD);
            hint.setPadding(px(14), px(6), px(14), px(6));
            GradientDrawable hBg = new GradientDrawable();
            hBg.setColor(0x88000000);
            hBg.setCornerRadius(px(14));
            hBg.setStroke(px(1), 0x44FFFFFF);
            hint.setBackground(hBg);
            FrameLayout.LayoutParams hlp = new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
            hlp.bottomMargin = px(18);
            container.addView(hint, hlp);
        }

        curtainView = container;
        WindowManager.LayoutParams lp = overlayParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                Gravity.TOP | Gravity.START, 0, 0, false);
        lp.flags |= WindowManager.LayoutParams.FLAG_FULLSCREEN;

        try {
            if (activeOverlayWm == null) resolveOverlayWindowManager();
            try {
                activeOverlayWm.addView(curtainView, lp);
                curtainWm = activeOverlayWm;
            } catch (Exception e) {
                if (usingA11yOverlay && wm != null) {
                    usingA11yOverlay = false;
                    activeOverlayWm = wm;
                    lp.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
                    wm.addView(curtainView, lp);
                    curtainWm = wm;
                } else {
                    throw e;
                }
            }
            applyChromeVisibility();
            handler.postDelayed(curtainTimeout, clampedTimeout);
            if (!attachedVideo) {
                handler.postDelayed(curtainMinHoldComplete, holdMs);
            }
        } catch (Exception e) {
            Log.w(TAG, "showBootCurtain failed: " + e.getMessage());
            curtainView = null;
            curtainWm = null;
            applyChromeVisibility();
            if (!previewMode) BootSequencer.onCurtainDismissed(this);
        }
    }

    private void attachCurtainVideoSurface(
            FrameLayout container, File customVideoFile, int rawResId, boolean useFitScale, int fallbackHoldMs) {
        final SurfaceView sv = new SurfaceView(this);
        sv.setZOrderOnTop(true);
        FrameLayout.LayoutParams svLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER);
        container.addView(sv, svLp);

        sv.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override
            public void surfaceCreated(SurfaceHolder holder) {
                startCurtainPlayer(container, sv, holder, customVideoFile, rawResId, useFitScale, fallbackHoldMs);
            }

            @Override
            public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {}

            @Override
            public void surfaceDestroyed(SurfaceHolder holder) {
                releaseCurtainPlayer();
            }
        });
    }

    private boolean renderCustomImageSplash(FrameLayout container, File imageFile, boolean useFitScale, int holdMs) {
        try {
            ImageDecoder.Source src = ImageDecoder.createSource(imageFile);
            Drawable drawable = ImageDecoder.decodeDrawable(src);
            ImageView iv = new ImageView(this);
            iv.setScaleType(useFitScale ? ImageView.ScaleType.FIT_CENTER : ImageView.ScaleType.CENTER_CROP);
            iv.setImageDrawable(drawable);
            iv.setAlpha(0f);
            container.addView(iv, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    Gravity.CENTER));
            iv.animate().alpha(1f).setDuration(300L).start();
            if (drawable instanceof AnimatedImageDrawable) {
                curtainAnimDrawable = (AnimatedImageDrawable) drawable;
                curtainAnimDrawable.start();
                Log.i(TAG, "Startup animated image started: " + imageFile.getName() + " (hold=" + holdMs + "ms)");
            } else {
                Log.i(TAG, "Startup static image rendered: " + imageFile.getName() + " (hold=" + holdMs + "ms)");
            }
            return true;
        } catch (Exception e) {
            Log.e(TAG, "Failed decoding custom startup image " + imageFile.getName() + ": " + e.getMessage());
            return false;
        }
    }

    private void renderBrandedSplash(FrameLayout container, int holdMs) {
        LinearLayout splash = new LinearLayout(this);
        splash.setOrientation(LinearLayout.VERTICAL);
        splash.setGravity(Gravity.CENTER);
        splash.setBackgroundColor(Color.BLACK);
        splash.setPadding(px(32), px(24), px(32), px(24));
        splash.setAlpha(0f);

        View topRule = new View(this);
        GradientDrawable ruleBg = new GradientDrawable();
        ruleBg.setColor(accentColor());
        ruleBg.setCornerRadius(px(3));
        topRule.setBackground(ruleBg);
        LinearLayout.LayoutParams trLp = new LinearLayout.LayoutParams(px(160), px(5));
        trLp.setMargins(0, 0, 0, px(18));
        splash.addView(topRule, trLp);

        TextView brandTv = new TextView(this);
        brandTv.setText(brandName().toUpperCase(Locale.US));
        brandTv.setTextColor(Color.WHITE);
        brandTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 38f);
        brandTv.setTypeface(Typeface.create("sans-serif-condensed", Typeface.BOLD));
        brandTv.setLetterSpacing(0.08f);
        brandTv.setGravity(Gravity.CENTER);
        splash.addView(brandTv);

        TextView subTv = new TextView(this);
        subTv.setText(vehicleSubtitle().toUpperCase(Locale.US));
        subTv.setTextColor(accentBright());
        subTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        subTv.setTypeface(Typeface.DEFAULT_BOLD);
        subTv.setLetterSpacing(0.16f);
        subTv.setGravity(Gravity.CENTER);
        subTv.setPadding(0, px(8), 0, px(18));
        splash.addView(subTv);

        View bottomRule = new View(this);
        GradientDrawable bRuleBg = new GradientDrawable();
        bRuleBg.setColor(0x55FFFFFF);
        bRuleBg.setCornerRadius(px(2));
        bottomRule.setBackground(bRuleBg);
        splash.addView(bottomRule, new LinearLayout.LayoutParams(px(84), px(2)));

        container.addView(splash, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER));
        splash.animate().alpha(1f).setDuration(420L).start();
        Log.i(TAG, "Branded OLED splash rendered for '" + brandName() + "' (hold=" + holdMs + "ms)");
    }

    private void onCurtainHoldElapsed() {
        curtainHoldSatisfied = true;
        if (curtainView == null || curtainPlayer != null) return;
        if (curtainPreviewMode || curtainBootReady || !curtainWaitForFirstPass) {
            Log.i(TAG, "Startup splash/image hold elapsed -> lifting curtain");
            hideBootCurtain();
        }
    }

    private void startCurtainPlayer(
            FrameLayout container, SurfaceView sv, SurfaceHolder holder,
            File customVideoFile, int rawResId, boolean useFitScale, int fallbackHoldMs) {
        releaseCurtainPlayer();
        if (curtainView != container) return;
        MediaPlayer mp = new MediaPlayer();
        curtainPlayer = mp;
        try {
            mp.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build());
            if (customVideoFile != null) {
                mp.setDataSource(customVideoFile.getAbsolutePath());
            } else if (rawResId != 0) {
                AssetFileDescriptor afd = getResources().openRawResourceFd(rawResId);
                if (afd == null) throw new IllegalStateException("boot_loading raw resource fd is null");
                try {
                    mp.setDataSource(afd.getFileDescriptor(), afd.getStartOffset(), afd.getLength());
                } finally {
                    try { afd.close(); } catch (Exception ignored) {}
                }
            } else {
                throw new IllegalStateException("No video source provided");
            }
            mp.setDisplay(holder);
            mp.setLooping(false);

            mp.setOnVideoSizeChangedListener((player, vw, vh) -> {
                if (vw <= 0 || vh <= 0 || curtainView != container) return;
                int cw = container.getWidth() > 0 ? container.getWidth() : getResources().getDisplayMetrics().widthPixels;
                int ch = container.getHeight() > 0 ? container.getHeight() : getResources().getDisplayMetrics().heightPixels;
                float scale = useFitScale
                        ? Math.min((float) cw / vw, (float) ch / vh)
                        : Math.max((float) cw / vw, (float) ch / vh);
                int tw = Math.round(vw * scale);
                int th = Math.round(vh * scale);
                sv.setLayoutParams(new FrameLayout.LayoutParams(tw, th, Gravity.CENTER));
            });

            mp.setOnPreparedListener(player -> {
                if (curtainPlayer != player || curtainView != container) {
                    releaseCurtainPlayer();
                    return;
                }
                boolean musicPlaying = audioManager != null && audioManager.isMusicActive();
                float vol = (curtainPlayAudio && (!musicPlaying || curtainPreviewMode)) ? 0.85f : 0f;
                player.setVolume(vol, vol);
                player.start();
                Log.i(TAG, "Startup video started (" + player.getVideoWidth() + "x" + player.getVideoHeight()
                        + ", dur=" + player.getDuration() + "ms, vol=" + vol + ")");
            });

            mp.setOnCompletionListener(player -> {
                if (curtainPlayer != player) return;
                curtainPassCount++;
                if (curtainPreviewMode || curtainBootReady || !curtainWaitForFirstPass) {
                    Log.i(TAG, "Startup video pass " + curtainPassCount + " finished -> lifting curtain");
                    hideBootCurtain();
                } else {
                    Log.i(TAG, "Startup video pass " + curtainPassCount + " finished while still staging -> looping silently");
                    try {
                        player.setVolume(0f, 0f);
                        player.seekTo(0);
                        player.start();
                    } catch (Exception e) {
                        hideBootCurtain();
                    }
                }
            });

            mp.setOnErrorListener((player, what, extra) -> {
                Log.e(TAG, "Startup video MediaPlayer error what=" + what + " extra=" + extra + " -> falling back to branded splash");
                releaseCurtainPlayer();
                if (curtainView == container) {
                    container.removeView(sv);
                    renderBrandedSplash(container, fallbackHoldMs);
                    handler.removeCallbacks(curtainMinHoldComplete);
                    handler.postDelayed(curtainMinHoldComplete, fallbackHoldMs);
                }
                return true;
            });

            mp.prepareAsync();
        } catch (Exception e) {
            Log.e(TAG, "Failed starting startup video: " + e.getMessage() + " -> falling back to branded splash");
            releaseCurtainPlayer();
            if (curtainView == container) {
                container.removeView(sv);
                renderBrandedSplash(container, fallbackHoldMs);
                handler.removeCallbacks(curtainMinHoldComplete);
                handler.postDelayed(curtainMinHoldComplete, fallbackHoldMs);
            }
        }
    }

    private void onBootReady() {
        curtainBootReady = true;
        if (curtainView == null) {
            BootSequencer.onCurtainDismissed(this);
            return;
        }
        // Static image / GIF / Branded Splash path (no MediaPlayer): honor min hold duration cleanly
        if (curtainPlayer == null) {
            if (!curtainWaitForFirstPass || curtainHoldSatisfied) {
                Log.i(TAG, "Boot staging ready -> lifting splash/image curtain");
                hideBootCurtain();
            } else {
                Log.i(TAG, "Boot ready -> waiting for minimum splash hold duration (tap to skip)");
            }
            return;
        }
        if (!curtainWaitForFirstPass || curtainPassCount >= 1) {
            Log.i(TAG, "Boot staging ready -> lifting startup video immediately");
            hideBootCurtain();
            return;
        }
        try {
            int dur = curtainPlayer.getDuration();
            int pos = curtainPlayer.getCurrentPosition();
            if (!curtainPlayer.isPlaying() || dur <= 0 || pos >= dur - 250) {
                hideBootCurtain();
                return;
            }
            long remaining = Math.max(500L, Math.min(16_000L, (dur - pos) + 1200L));
            handler.removeCallbacks(curtainTimeout);
            handler.postDelayed(curtainTimeout, remaining);
            Log.i(TAG, "Boot ready at " + pos + "/" + dur + "ms -> finishing startup video (tap to skip)");
        } catch (Exception e) {
            hideBootCurtain();
        }
    }

    private void releaseCurtainPlayer() {
        AnimatedImageDrawable anim = curtainAnimDrawable;
        curtainAnimDrawable = null;
        if (anim != null) {
            try { anim.stop(); } catch (Exception ignored) {}
        }
        MediaPlayer mp = curtainPlayer;
        curtainPlayer = null;
        if (mp != null) {
            try {
                if (mp.isPlaying()) mp.stop();
            } catch (Exception ignored) {}
            try { mp.reset(); } catch (Exception ignored) {}
            try { mp.release(); } catch (Exception ignored) {}
        }
    }

    private void hideBootCurtain() {
        handler.removeCallbacks(curtainTimeout);
        handler.removeCallbacks(curtainMinHoldComplete);
        releaseCurtainPlayer();
        boolean wasPreview = curtainPreviewMode;
        View v = curtainView;
        WindowManager targetWm = curtainWm;
        curtainView = null;
        curtainWm = null;
        curtainBootReady = false;
        curtainWaitForFirstPass = false;
        curtainPreviewMode = false;
        curtainHoldSatisfied = false;
        if (v != null) {
            boolean removed = false;
            if (targetWm != null) {
                try {
                    targetWm.removeViewImmediate(v);
                    removed = true;
                } catch (Exception ignored) {}
            }
            if (!removed) {
                safeRemove(v);
            }
        }
        applyChromeVisibility();
        if (!wasPreview) {
            BootSequencer.onCurtainDismissed(this);
        }
    }

    // ==================== HOME WI-FI AUTO-ADB (port 55555) ====================

    private void evaluateCurrentWifi(Network net, NetworkCapabilities nc, LinkProperties lp) {
        if (cm == null) return;
        try {
            Network target = net;
            if (target == null) {
                for (Network n : cm.getAllNetworks()) {
                    NetworkCapabilities c = cm.getNetworkCapabilities(n);
                    if (c != null && c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                        target = n;
                        nc = c;
                        break;
                    }
                }
            }
            if (target == null) {
                handleWifiState(false, "no-wifi");
                return;
            }
            if (nc == null) nc = cm.getNetworkCapabilities(target);
            if (lp == null) lp = cm.getLinkProperties(target);

            WifiInfo wi = null;
            if (nc != null) {
                TransportInfo ti = nc.getTransportInfo();
                if (ti instanceof WifiInfo) wi = (WifiInfo) ti;
            }
            if (wi == null && wifiManager != null) {
                try { wi = wifiManager.getConnectionInfo(); } catch (Exception ignored) {}
            }

            String ssid = "";
            String bssid = "";
            if (wi != null) {
                if (wi.getSSID() != null) ssid = wi.getSSID().replace("\"", "");
                if (wi.getBSSID() != null) bssid = wi.getBSSID().toLowerCase(Locale.US);
            }

            String ipv4 = "";
            if (lp != null) {
                for (LinkAddress la : lp.getLinkAddresses()) {
                    InetAddress addr = la.getAddress();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        ipv4 = addr.getHostAddress();
                        break;
                    }
                }
            }

            boolean matchSsid = cfg != null && !TextUtils.isEmpty(cfg.homeWifiSsid)
                    && cfg.homeWifiSsid.equalsIgnoreCase(ssid);
            boolean matchBssid = cfg != null && !TextUtils.isEmpty(cfg.homeWifiBssid)
                    && cfg.homeWifiBssid.equalsIgnoreCase(bssid);
            boolean matchSubnet = cfg != null && !TextUtils.isEmpty(cfg.homeWifiSubnetPrefix)
                    && !TextUtils.isEmpty(ipv4) && ipv4.startsWith(cfg.homeWifiSubnetPrefix);

            boolean isHome = matchSsid || matchBssid || matchSubnet;
            handleWifiState(isHome, "ssid=" + ssid + " bssid=" + bssid + " ip=" + ipv4);
        } catch (Exception e) {
            Log.w(TAG, "evaluateCurrentWifi error: " + e.getMessage());
        }
    }

    private void handleWifiState(boolean isHome, String detail) {
        onHomeWifi = isHome;
        if (cfg == null || !cfg.autoAdbOnHomeWifi) return;
        try {
            UserManager um = (UserManager) getSystemService(USER_SERVICE);
            if (um != null && !um.isUserUnlocked()) return;
        } catch (Exception ignored) {}

        try {
            if (isHome) {
                Settings.Global.putInt(getContentResolver(), Settings.Global.ADB_ENABLED, 1);
                int cur = Settings.Global.getInt(getContentResolver(), "adb_wifi_enabled", 0);
                if (cur != 1) {
                    Log.i(TAG, "Home Wi-Fi detected (" + detail + ") -> enabling Wireless ADB (55555)");
                    adbBootPulsed = true;
                    Settings.Global.putInt(getContentResolver(), "adb_wifi_enabled", 1);
                } else if (!adbBootPulsed) {
                    // Cold-boot pulse: adb_wifi_enabled persisted as 1 in DB, but AdbService needs
                    // a 0 -> 1 transition after Wi-Fi connects to start adbd in CarPlay mode.
                    adbBootPulsed = true;
                    Log.i(TAG, "Home Wi-Fi cold-boot pulse (" + detail + ") -> pulsing adb_wifi_enabled 0->1");
                    Settings.Global.putInt(getContentResolver(), "adb_wifi_enabled", 0);
                    handler.postDelayed(() -> {
                        if (onHomeWifi && cfg != null && cfg.autoAdbOnHomeWifi) {
                            try {
                                Settings.Global.putInt(getContentResolver(), "adb_wifi_enabled", 1);
                            } catch (Exception e) {
                                Log.w(TAG, "Home Wi-Fi ADB pulse enable failed: " + e.getMessage());
                            }
                        }
                    }, 500);
                }
            } else {
                int cur = Settings.Global.getInt(getContentResolver(), "adb_wifi_enabled", 0);
                if (cur != 0) {
                    Log.i(TAG, "Left Home Wi-Fi (" + detail + ") -> disabling Wireless ADB");
                    Settings.Global.putInt(getContentResolver(), "adb_wifi_enabled", 0);
                }
            }
        } catch (SecurityException se) {
            Log.w(TAG, "WRITE_SECURE_SETTINGS not granted; cannot toggle adb_wifi_enabled");
        } catch (Exception e) {
            Log.w(TAG, "handleWifiState error: " + e.getMessage());
        }
    }

    private boolean isWirelessAdbEnabled() {
        try {
            return Settings.Global.getInt(getContentResolver(), "adb_wifi_enabled", 0) == 1;
        } catch (Exception e) {
            return false;
        }
    }

    private void toggleWirelessAdbManual() {
        try {
            boolean cur = isWirelessAdbEnabled();
            int next = cur ? 0 : 1;
            Settings.Global.putInt(getContentResolver(), Settings.Global.ADB_ENABLED, 1);
            Settings.Global.putInt(getContentResolver(), "adb_wifi_enabled", next);
            Toast.makeText(this, next == 1 ? "Wireless ADB ON (port 55555)" : "Wireless ADB OFF", Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            Toast.makeText(this, "Need WRITE_SECURE_SETTINGS grant for ADB toggle", Toast.LENGTH_SHORT).show();
        }
    }

    private void ensureAccessibilityRegistered() {
        try {
            String mine = getPackageName() + "/" + StingerAccessibilityService.class.getName();
            String cur = Settings.Secure.getString(getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (cur == null || !cur.contains(mine)) {
                String updated = (cur == null || cur.trim().isEmpty()) ? mine : (cur + ":" + mine);
                Settings.Secure.putString(getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, updated);
                Settings.Secure.putInt(getContentResolver(), Settings.Secure.ACCESSIBILITY_ENABLED, 1);
                Log.i(TAG, "Self-healed enabled_accessibility_services -> " + updated);
            }
        } catch (Exception e) {
            Log.w(TAG, "ensureAccessibilityRegistered skipped: " + e.getMessage());
        }
    }
}
