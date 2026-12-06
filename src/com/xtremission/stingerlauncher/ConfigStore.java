package com.xtremission.stingerlauncher;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Environment;
import android.os.UserManager;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class ConfigStore {
    private static final String TAG = "StingerConfig";
    private static final String PREFS = "stinger_hud_prefs";
    private static final String KEY_JSON = "config_json";
    public static final String EXTERNAL_CONFIG_NAME = "cockpit_launcher.json";
    public static final String LEGACY_EXTERNAL_CONFIG_NAME = "stinger_launcher.json";
    public static final String ACTION_CONFIG_CHANGED = "com.xtremission.stingerlauncher.CONFIG_CHANGED";

    public static class AppSlot {
        public String label;
        public String badge;
        public String packageName;
        public String matchHint;
        public int accentColor;
        public boolean autoStart;
        public int bootDelayMs;

        public AppSlot(String label, String badge, String packageName, String matchHint, int accentColor, boolean autoStart, int bootDelayMs) {
            this.label = label;
            this.badge = badge;
            this.packageName = packageName;
            this.matchHint = matchHint;
            this.accentColor = accentColor;
            this.autoStart = autoStart;
            this.bootDelayMs = bootDelayMs;
        }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("label", label);
                o.put("badge", badge);
                o.put("packageName", packageName == null ? "" : packageName);
                o.put("matchHint", matchHint == null ? "" : matchHint);
                o.put("accentColor", accentColor);
                o.put("autoStart", autoStart);
                o.put("bootDelayMs", bootDelayMs);
            } catch (Exception ignored) {}
            return o;
        }

        public static AppSlot fromJson(JSONObject o) {
            return new AppSlot(
                    o.optString("label", "App"),
                    o.optString("badge", "AP"),
                    o.optString("packageName", ""),
                    o.optString("matchHint", ""),
                    o.optInt("accentColor", 0xFFE51E2A),
                    o.optBoolean("autoStart", false),
                    o.optInt("bootDelayMs", 1000)
            );
        }
    }

    public static class SplitPreset {
        public String label;
        public String leftPkg;
        public String rightPkg;

        public SplitPreset(String label, String leftPkg, String rightPkg) {
            this.label = label == null ? "" : label;
            this.leftPkg = leftPkg == null ? "" : leftPkg;
            this.rightPkg = rightPkg == null ? "" : rightPkg;
        }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("label", label);
                o.put("leftPkg", leftPkg);
                o.put("rightPkg", rightPkg);
            } catch (Exception ignored) {}
            return o;
        }

        public static SplitPreset fromJson(JSONObject o) {
            return new SplitPreset(
                    o.optString("label", ""),
                    o.optString("leftPkg", ""),
                    o.optString("rightPkg", "")
            );
        }
    }

    public List<AppSlot> railApps = new ArrayList<>();
    public List<SplitPreset> splitPresets = new ArrayList<>();
    public String splitLeftPkg = "com.waze";
    public String splitLeftFallbackPkg = "com.google.android.apps.maps";
    public String splitRightPkg = "com.spotify.music";
    public boolean autoSplitOnBoot = true;
    public boolean autoResumeSpotify = true;
    public boolean railPinned = false;
    public boolean clock24h = false;
    public int clockX = 0;
    public int clockY = 0;
    public boolean audioGuardEnabled = true;
    public boolean autoAdbOnHomeWifi = false;
    public String homeWifiSsid = "";
    public String homeWifiBssid = "";
    public String homeWifiSubnetPrefix = "";
    public String themeMode = "AUTO"; // AUTO, DARK, DAY
    public int bootInitialDelayMs = 2500;

    // Vehicle Branding & Custom Startup Media
    public String brandName = BrandTheme.DEFAULT_BRAND_NAME;
    public String vehicleSubtitle = BrandTheme.DEFAULT_VEHICLE_SUBTITLE;
    public String oemButtonLabel = BrandTheme.DEFAULT_OEM_BUTTON_LABEL;
    public int accentColor = BrandTheme.DEFAULT_ACCENT_COLOR;
    /** SPLASH (branded text splash), CUSTOM (user video/GIF/image), BUILTIN (bundled raw video), OFF */
    public String bootMediaMode = BrandTheme.MODE_SPLASH;
    public String bootMediaPath = "";
    public String bootMediaDisplayName = "";
    /** AUTO, VIDEO, or IMAGE (supports static PNG/JPG/WebP and animated GIF/WebP) */
    public String bootMediaKind = BrandTheme.KIND_AUTO;
    public boolean bootMediaAudio = true;
    /** CROP (edge-to-edge fill) or FIT (letterbox on pure black) */
    public String bootMediaScale = BrandTheme.SCALE_CROP;
    public int bootMediaMinHoldMs = BrandTheme.DEFAULT_HOLD_MS;

    // RaceBox BLE -> Android System GPS Bridge
    public boolean gpsBridgeEnabled = true;
    public boolean gpsAutoConnectAny = true;
    public String raceBoxAddress = "";
    public String raceBoxName = "";
    /** 0 = Sync 1:1 to RaceBox native rate (up to 25 Hz); 1..25 = optional rate cap. */
    public int gpsInjectHz = 0;
    public boolean gpsMockFused = true;
    public boolean gpsDotEnabled = true;
    /** Status bar dot horizontal offset (dp) from top-right edge (positioned next to Wi-Fi symbol). */
    public int gpsDotRightDp = 72;
    /** Status bar dot vertical offset (dp) from top; -1 = auto-center inside system status_bar_height. */
    public int gpsDotTopDp = -1;
    public int gpsDotSizeDp = 10;

    public String getBrandName() { return BrandTheme.sanitizeBrandName(brandName); }
    public String getBrandMenuPrefix() { return BrandTheme.menuPrefix(brandName); }
    public String getVehicleSubtitle() { return BrandTheme.sanitizeSubtitle(vehicleSubtitle); }
    public String getOemButtonLabel() { return BrandTheme.sanitizeOemLabel(oemButtonLabel); }
    public int getAccentColor() { return BrandTheme.normalizeAccentColor(accentColor); }
    public int getAccentBright() { return BrandTheme.brightAccent(accentColor); }
    public int getAccentBorder() { return BrandTheme.borderAccent(accentColor); }
    public int getAccentDarkTint() { return BrandTheme.darkTintAccent(accentColor); }
    public int getAccentLightTint() { return BrandTheme.lightTintAccent(accentColor); }
    public int getAccentDarkInk() { return BrandTheme.darkInkAccent(accentColor); }
    public int getOnAccentTextColor() { return BrandTheme.onAccentTextColor(accentColor); }

    public static List<SplitPreset> createDefaultSplitPresets() {
        List<SplitPreset> list = new ArrayList<>();
        list.add(new SplitPreset("", "com.waze", "com.spotify.music"));
        list.add(new SplitPreset("", "com.google.android.apps.maps", "com.spotify.music"));
        list.add(new SplitPreset("", "com.openradar.app", "com.spotify.music"));
        return list;
    }

    public static ConfigStore createDefault() {
        ConfigStore c = new ConfigStore();
        c.railApps.add(new AppSlot("Waze", "WZE", "com.waze", "waze", 0xFF33CCFF, false, 800));
        c.railApps.add(new AppSlot("Spotify", "SPT", "com.spotify.music", "spotify", 0xFF1DB954, true, 1200));
        c.railApps.add(new AppSlot("Google Maps", "MAP", "com.google.android.apps.maps", "maps", 0xFF34A853, false, 800));
        c.railApps.add(new AppSlot("OpenRadar", "RAD", "com.openradar.app", "openradar", 0xFFFF7A00, false, 1000));
        c.railApps.add(new AppSlot("YouTube Music", "YTM", "com.google.android.apps.youtube.music", "youtubemusic", 0xFFE51E2A, false, 800));
        c.splitPresets = createDefaultSplitPresets();
        return c;
    }

    public static File getExternalConfigFile() {
        File dir = Environment.getExternalStorageDirectory();
        File primary = new File(dir, EXTERNAL_CONFIG_NAME);
        if (primary.exists()) return primary;
        File legacy = new File(dir, LEGACY_EXTERNAL_CONFIG_NAME);
        if (legacy.exists()) return legacy;
        return primary;
    }

    private static boolean isUnlocked(Context ctx) {
        try {
            UserManager um = (UserManager) ctx.getSystemService(Context.USER_SERVICE);
            return um == null || um.isUserUnlocked();
        } catch (Exception e) {
            return false;
        }
    }

    public static ConfigStore load(Context ctx) {
        String raw = null;
        if (isUnlocked(ctx)) {
            try {
                File ext = getExternalConfigFile();
                if (ext.exists() && ext.canRead()) {
                    try (FileInputStream fis = new FileInputStream(ext)) {
                        byte[] buf = new byte[(int) ext.length()];
                        int n = fis.read(buf);
                        if (n > 0) raw = new String(buf, 0, n, StandardCharsets.UTF_8);
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "External config read failed, falling back to prefs: " + e.getMessage());
            }
        }
        if (raw == null) {
            SharedPreferences sp = ctx.getApplicationContext()
                    .createDeviceProtectedStorageContext()
                    .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            raw = sp.getString(KEY_JSON, null);
        }
        ConfigStore cfg = parse(raw);
        cfg.resolveInstalledHints(ctx);
        return cfg;
    }

    public void save(Context ctx) {
        String json = toJsonString();
        try {
            SharedPreferences sp = ctx.getApplicationContext()
                    .createDeviceProtectedStorageContext()
                    .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            sp.edit().putString(KEY_JSON, json).apply();
        } catch (Exception e) {
            Log.e(TAG, "Prefs save failed", e);
        }
        if (isUnlocked(ctx)) {
            try {
                File ext = getExternalConfigFile();
                try (FileOutputStream fos = new FileOutputStream(ext)) {
                    fos.write(json.getBytes(StandardCharsets.UTF_8));
                }
            } catch (Exception e) {
                Log.w(TAG, "External config write skipped: " + e.getMessage());
            }
        }
        try {
            Intent changed = new Intent(ACTION_CONFIG_CHANGED);
            changed.setPackage(ctx.getPackageName());
            ctx.sendBroadcast(changed);
        } catch (Exception ignored) {}
    }

    public void resolveInstalledHints(Context ctx) {
        PackageManager pm = ctx.getPackageManager();
        List<ApplicationInfo> all = null;
        for (AppSlot slot : railApps) {
            if (isInstalled(pm, slot.packageName)) continue;
            if (slot.matchHint != null && !slot.matchHint.isEmpty()) {
                if (all == null) all = pm.getInstalledApplications(0);
                String found = findByHint(pm, all, slot.matchHint);
                if (found != null) {
                    slot.packageName = found;
                }
            }
        }
        if (!isInstalled(pm, splitLeftPkg)) {
            if (all == null) all = pm.getInstalledApplications(0);
            String fallback = findByHint(pm, all, "waze");
            if (fallback == null) fallback = findByHint(pm, all, "maps");
            if (fallback != null) splitLeftPkg = fallback;
        }
        if (splitPresets == null || splitPresets.isEmpty()) {
            splitPresets = createDefaultSplitPresets();
        }
    }

    public static boolean isInstalled(PackageManager pm, String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        try {
            return pm.getLaunchIntentForPackage(pkg) != null;
        } catch (Exception e) {
            return false;
        }
    }

    private static String findByHint(PackageManager pm, List<ApplicationInfo> all, String hint) {
        String h = hint.toLowerCase();
        for (ApplicationInfo ai : all) {
            String p = ai.packageName.toLowerCase();
            CharSequence lbl = pm.getApplicationLabel(ai);
            String l = lbl != null ? lbl.toString().toLowerCase().replace(" ", "") : "";
            if ((p.contains(h) || l.contains(h)) && pm.getLaunchIntentForPackage(ai.packageName) != null) {
                return ai.packageName;
            }
        }
        return null;
    }

    public String getEffectiveSplitLeft(Context ctx) {
        PackageManager pm = ctx.getPackageManager();
        if (isInstalled(pm, splitLeftPkg)) return splitLeftPkg;
        if (isInstalled(pm, splitLeftFallbackPkg)) return splitLeftFallbackPkg;
        return null;
    }

    public String getEffectiveSplitRight(Context ctx) {
        PackageManager pm = ctx.getPackageManager();
        if (isInstalled(pm, splitRightPkg)) return splitRightPkg;
        if (isInstalled(pm, "com.spotify.music") && !"com.spotify.music".equals(splitLeftPkg)) {
            return "com.spotify.music";
        }
        return null;
    }

    public static String getAppDisplayName(Context ctx, String pkg) {
        if (pkg == null || pkg.isEmpty()) return "Not Set";
        try {
            PackageManager pm = ctx.getPackageManager();
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            CharSequence label = pm.getApplicationLabel(ai);
            if (label != null && label.length() > 0) return label.toString();
        } catch (Exception ignored) {}
        int dot = pkg.lastIndexOf('.');
        return (dot >= 0 && dot + 1 < pkg.length()) ? pkg.substring(dot + 1) : pkg;
    }

    public static String getShortAppLabel(Context ctx, String pkg) {
        if (pkg == null || pkg.isEmpty()) return "APP";
        String low = pkg.toLowerCase(Locale.US);
        if (low.contains("openradar")) return "OpenRadar";
        if (low.contains("highwayradar")) return "HWR";
        if (low.contains("spotify")) return "Spotify";
        if (low.contains("modulemaster") || low.contains("pandacapture")) return "MM2";
        if (low.contains("waze")) return "Waze";
        if (low.contains("apps.maps")) return "Maps";
        if (low.contains("youtube")) return "YouTube";
        if (low.contains("chrome")) return "Chrome";
        String name = getAppDisplayName(ctx, pkg).trim();
        if (name.length() <= 9) return name;
        String firstWord = name.split("\\s+")[0];
        if (firstWord.length() >= 3 && firstWord.length() <= 9) return firstWord;
        return name.substring(0, 8);
    }

    public String toJsonString() {
        try {
            JSONObject root = new JSONObject();
            root.put("splitLeftPkg", splitLeftPkg);
            root.put("splitLeftFallbackPkg", splitLeftFallbackPkg);
            root.put("splitRightPkg", splitRightPkg);
            root.put("autoSplitOnBoot", autoSplitOnBoot);
            root.put("autoResumeSpotify", autoResumeSpotify);
            root.put("railPinned", railPinned);
            root.put("clock24h", clock24h);
            root.put("clockX", clockX);
            root.put("clockY", clockY);
            root.put("audioGuardEnabled", audioGuardEnabled);
            root.put("autoAdbOnHomeWifi", autoAdbOnHomeWifi);
            root.put("homeWifiSsid", homeWifiSsid);
            root.put("homeWifiBssid", homeWifiBssid);
            root.put("homeWifiSubnetPrefix", homeWifiSubnetPrefix);
            root.put("themeMode", themeMode);
            root.put("bootInitialDelayMs", bootInitialDelayMs);
            root.put("brandName", getBrandName());
            root.put("vehicleSubtitle", getVehicleSubtitle());
            root.put("oemButtonLabel", getOemButtonLabel());
            root.put("accentColor", getAccentColor());
            root.put("accentColorHex", BrandTheme.formatHexColor(getAccentColor()));
            root.put("bootMediaMode", BrandTheme.normalizeBootMediaMode(bootMediaMode));
            root.put("bootMediaPath", bootMediaPath == null ? "" : bootMediaPath);
            root.put("bootMediaDisplayName", bootMediaDisplayName == null ? "" : bootMediaDisplayName);
            root.put("bootMediaKind", BrandTheme.normalizeBootMediaKind(bootMediaKind));
            root.put("bootMediaAudio", bootMediaAudio);
            root.put("bootMediaScale", BrandTheme.normalizeBootMediaScale(bootMediaScale));
            root.put("bootMediaMinHoldMs", BrandTheme.clampHoldMs(bootMediaMinHoldMs));
            root.put("gpsBridgeEnabled", gpsBridgeEnabled);
            root.put("gpsAutoConnectAny", gpsAutoConnectAny);
            root.put("raceBoxAddress", raceBoxAddress == null ? "" : raceBoxAddress);
            root.put("raceBoxName", raceBoxName == null ? "" : raceBoxName);
            root.put("gpsInjectHz", gpsInjectHz);
            root.put("gpsMockFused", gpsMockFused);
            root.put("gpsDotEnabled", gpsDotEnabled);
            root.put("gpsDotRightDp", gpsDotRightDp);
            root.put("gpsDotTopDp", gpsDotTopDp);
            root.put("gpsDotSizeDp", gpsDotSizeDp);
            JSONArray arr = new JSONArray();
            for (AppSlot s : railApps) arr.put(s.toJson());
            root.put("railApps", arr);
            JSONArray pArr = new JSONArray();
            if (splitPresets != null) {
                for (SplitPreset sp : splitPresets) pArr.put(sp.toJson());
            }
            root.put("splitPresets", pArr);
            return root.toString(2);
        } catch (Exception e) {
            return "{}";
        }
    }

    private static ConfigStore parse(String raw) {
        if (raw == null || raw.trim().isEmpty()) return createDefault();
        try {
            JSONObject root = new JSONObject(raw);
            ConfigStore c = new ConfigStore();
            c.splitLeftPkg = root.optString("splitLeftPkg", "com.waze");
            c.splitLeftFallbackPkg = root.optString("splitLeftFallbackPkg", "com.google.android.apps.maps");
            c.splitRightPkg = root.optString("splitRightPkg", "com.spotify.music");
            c.autoSplitOnBoot = root.optBoolean("autoSplitOnBoot", true);
            c.autoResumeSpotify = root.optBoolean("autoResumeSpotify", true);
            c.railPinned = root.optBoolean("railPinned", false);
            c.clock24h = root.optBoolean("clock24h", false);
            c.clockX = root.optInt("clockX", 0);
            c.clockY = root.optInt("clockY", 0);
            c.audioGuardEnabled = root.optBoolean("audioGuardEnabled", true);
            c.autoAdbOnHomeWifi = root.optBoolean("autoAdbOnHomeWifi", false);
            c.homeWifiSsid = root.optString("homeWifiSsid", "");
            c.homeWifiBssid = root.optString("homeWifiBssid", "");
            c.homeWifiSubnetPrefix = root.optString("homeWifiSubnetPrefix", "");
            c.themeMode = root.optString("themeMode", "AUTO");
            c.bootInitialDelayMs = root.optInt("bootInitialDelayMs", 2500);
            c.brandName = BrandTheme.sanitizeBrandName(root.optString("brandName", BrandTheme.DEFAULT_BRAND_NAME));
            c.vehicleSubtitle = BrandTheme.sanitizeSubtitle(root.optString("vehicleSubtitle", BrandTheme.DEFAULT_VEHICLE_SUBTITLE));
            c.oemButtonLabel = BrandTheme.sanitizeOemLabel(root.optString("oemButtonLabel", BrandTheme.DEFAULT_OEM_BUTTON_LABEL));
            int parsedAccent = root.has("accentColor")
                    ? BrandTheme.normalizeAccentColor(root.optInt("accentColor", BrandTheme.DEFAULT_ACCENT_COLOR))
                    : BrandTheme.DEFAULT_ACCENT_COLOR;
            String accentHex = root.optString("accentColorHex", "");
            if (!accentHex.trim().isEmpty()) {
                parsedAccent = BrandTheme.parseHexColor(accentHex, parsedAccent);
            }
            c.accentColor = parsedAccent;
            c.bootMediaMode = BrandTheme.normalizeBootMediaMode(root.optString("bootMediaMode", BrandTheme.MODE_SPLASH));
            c.bootMediaPath = root.optString("bootMediaPath", "");
            c.bootMediaDisplayName = root.optString("bootMediaDisplayName", "");
            c.bootMediaKind = BrandTheme.normalizeBootMediaKind(root.optString("bootMediaKind", BrandTheme.KIND_AUTO));
            c.bootMediaAudio = root.optBoolean("bootMediaAudio", true);
            c.bootMediaScale = BrandTheme.normalizeBootMediaScale(root.optString("bootMediaScale", BrandTheme.SCALE_CROP));
            c.bootMediaMinHoldMs = BrandTheme.clampHoldMs(root.optInt("bootMediaMinHoldMs", BrandTheme.DEFAULT_HOLD_MS));
            c.gpsBridgeEnabled = root.optBoolean("gpsBridgeEnabled", true);
            c.gpsAutoConnectAny = root.optBoolean("gpsAutoConnectAny", true);
            c.raceBoxAddress = root.optString("raceBoxAddress", "");
            c.raceBoxName = root.optString("raceBoxName", "");
            c.gpsInjectHz = Math.max(0, Math.min(25, root.optInt("gpsInjectHz", 0)));
            c.gpsMockFused = root.optBoolean("gpsMockFused", true);
            c.gpsDotEnabled = root.optBoolean("gpsDotEnabled", true);
            c.gpsDotRightDp = Math.max(0, Math.min(400, root.optInt("gpsDotRightDp", 72)));
            c.gpsDotTopDp = Math.max(-1, Math.min(120, root.optInt("gpsDotTopDp", -1)));
            c.gpsDotSizeDp = Math.max(6, Math.min(20, root.optInt("gpsDotSizeDp", 10)));
            JSONArray arr = root.optJSONArray("railApps");
            if (arr != null && arr.length() > 0) {
                for (int i = 0; i < arr.length(); i++) {
                    c.railApps.add(AppSlot.fromJson(arr.getJSONObject(i)));
                }
            } else {
                return createDefault();
            }
            JSONArray pArr = root.optJSONArray("splitPresets");
            if (pArr != null && pArr.length() > 0) {
                for (int i = 0; i < pArr.length(); i++) {
                    c.splitPresets.add(SplitPreset.fromJson(pArr.getJSONObject(i)));
                }
            } else {
                c.splitPresets = createDefaultSplitPresets();
            }
            return c;
        } catch (Exception e) {
            Log.e(TAG, "Parse error, resetting defaults", e);
            return createDefault();
        }
    }
}
