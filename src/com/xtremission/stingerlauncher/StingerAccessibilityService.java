package com.xtremission.stingerlauncher;

import android.accessibilityservice.AccessibilityService;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityWindowInfo;

import java.util.ArrayList;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class StingerAccessibilityService extends AccessibilityService {
    private static final String TAG = "StingerAcc";
    private static volatile StingerAccessibilityService sInstance;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private volatile String currentTopPackage = "";
    private volatile String lastUserAppPackage = "";
    private boolean lastImeVisible = false;
    private final Map<String, Long> lastWindowEventMs = new ConcurrentHashMap<>();
    private final LinkedList<String> recentUserApps = new LinkedList<>();

    public static StingerAccessibilityService getInstance() {
        return sInstance;
    }

    public String getCurrentTopPackage() {
        return currentTopPackage;
    }

    public String getLastUserAppPackage() {
        return lastUserAppPackage;
    }

    public List<String> getRecentUserApps() {
        synchronized (recentUserApps) {
            return new ArrayList<>(recentUserApps);
        }
    }

    public void removeFromRecentApps(String pkg) {
        if (pkg == null) return;
        synchronized (recentUserApps) {
            recentUserApps.remove(pkg);
        }
    }

    public boolean wasPackageActivatedSince(String pkg, long sinceUptimeMs) {
        if (pkg == null || pkg.isEmpty()) return false;
        Long ts = lastWindowEventMs.get(pkg);
        return ts != null && ts >= sinceUptimeMs;
    }

    public boolean isSplitScreenActive() {
        try {
            int screenW = getResources().getDisplayMetrics().widthPixels;
            if (screenW <= 0) screenW = 800;
            int splitMaxW = (screenW * 85) / 100;
            List<AccessibilityWindowInfo> wins = getWindows();
            if (wins == null) return false;
            int halfCount = 0;
            Rect r = new Rect();
            for (AccessibilityWindowInfo w : wins) {
                if (w == null || w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                w.getBoundsInScreen(r);
                int wPx = r.width();
                int hPx = r.height();
                if (wPx > 120 && wPx < splitMaxW && hPx > 200) {
                    halfCount++;
                }
            }
            return halfCount >= 2;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean isTrackableUserApp(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        if (pkg.equals(getPackageName())) return false;
        if ("com.android.systemui".equals(pkg)) return false;
        if ("com.android.launcher3".equals(pkg)) return false;
        if ("android".equals(pkg)) return false;
        if (pkg.contains("inputmethod")) return false;
        if (pkg.contains("permissioncontroller")) return false;
        return ConfigStore.isInstalled(getPackageManager(), pkg);
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        sInstance = this;
        Log.i(TAG, "StingerAccessibilityService connected -> upgrading HUD overlays above StatusBar");
        HudOverlayService.reload(this);
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        int type = event.getEventType();
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            CharSequence pkg = event.getPackageName();
            if (pkg != null) {
                String p = pkg.toString();
                currentTopPackage = p;
                lastWindowEventMs.put(p, SystemClock.uptimeMillis());
                if (isTrackableUserApp(p)) {
                    lastUserAppPackage = p;
                    synchronized (recentUserApps) {
                        recentUserApps.remove(p);
                        recentUserApps.addFirst(p);
                        while (recentUserApps.size() > 16) {
                            recentUserApps.removeLast();
                        }
                    }
                }
            }
        }
        if (type == AccessibilityEvent.TYPE_WINDOWS_CHANGED || type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            checkImeVisibility();
        }
    }

    private void checkImeVisibility() {
        boolean ime = false;
        try {
            List<AccessibilityWindowInfo> wins = getWindows();
            if (wins != null) {
                for (AccessibilityWindowInfo w : wins) {
                    if (w != null && w.getType() == AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                        ime = true;
                        break;
                    }
                }
            }
        } catch (Exception ignored) {}
        if (ime != lastImeVisible) {
            lastImeVisible = ime;
            HudOverlayService.setImeVisible(this, ime);
        }
    }

    @Override
    public void onInterrupt() {}

    @Override
    public void onDestroy() {
        super.onDestroy();
        if (sInstance == this) {
            sInstance = null;
            HudOverlayService.reload(this);
        }
    }

    public boolean goBack() {
        return performGlobalAction(GLOBAL_ACTION_BACK);
    }

    public boolean goHome() {
        return performGlobalAction(GLOBAL_ACTION_HOME);
    }

    public boolean showRecents() {
        boolean ok = performGlobalAction(GLOBAL_ACTION_RECENTS);
        Log.i(TAG, "GLOBAL_ACTION_RECENTS -> " + ok);
        return ok;
    }

    public void toggleSplitScreen() {
        AppLauncher.toggleSplitScreen(this);
    }

    public void launchSplitPair(String leftPkg, String rightPkg) {
        AppLauncher.launchSplitPair(this, leftPkg, rightPkg);
    }
}
