package com.xtremission.stingerlauncher;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.GridLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

public class HomeActivity extends Activity {
    private ConfigStore cfg;
    private TextView dateText;
    private TextView audioBadge;
    private AudioManager audioManager;
    private boolean showingBootCover = false;
    private boolean builtUnlockedUi = false;
    private boolean bootRxRegistered = false;
    private Runnable onBootMediaUpdatedUi = null;

    private final BroadcastReceiver clockRx = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            updateHeader();
        }
    };

    private final BroadcastReceiver bootRx = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String act = (intent != null) ? intent.getAction() : "";
            if (ConfigStore.ACTION_CONFIG_CHANGED.equals(act)) {
                if (!showingBootCover && BootSequencer.isUserUnlocked(HomeActivity.this)) {
                    cfg = ConfigStore.load(HomeActivity.this);
                    buildUi();
                }
                return;
            }
            if (!BootSequencer.isBootLoadingActive(HomeActivity.this) && BootSequencer.isUserUnlocked(HomeActivity.this)) {
                showingBootCover = false;
                cfg = ConfigStore.load(HomeActivity.this);
                cfg.save(HomeActivity.this);
                builtUnlockedUi = true;
                buildUi();
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        audioManager = (AudioManager) getSystemService(AUDIO_SERVICE);

        HudOverlayService.start(this);

        IntentFilter bf = new IntentFilter();
        bf.addAction(Intent.ACTION_USER_UNLOCKED);
        bf.addAction(BootSequencer.ACTION_BOOT_SEQ_DONE);
        bf.addAction(ConfigStore.ACTION_CONFIG_CHANGED);
        registerReceiver(bootRx, bf, Context.RECEIVER_EXPORTED);
        bootRxRegistered = true;

        if (BootSequencer.isBootLoadingActive(this)) {
            // Keep Home Menu completely hidden behind pure black while fullscreen loading video plays
            showingBootCover = true;
            View cover = new View(this);
            cover.setBackgroundColor(Color.BLACK);
            setContentView(cover);
            BootSequencer.runOnceAfterBoot(this);
        } else {
            showingBootCover = false;
            cfg = ConfigStore.load(this);
            cfg.save(this); // ensure /sdcard/stinger_launcher.json exists for easy ADB editing
            builtUnlockedUi = BootSequencer.isUserUnlocked(this);
            buildUi();
            BootSequencer.runOnceAfterBoot(this);
            if (getIntent() != null && getIntent().getBooleanExtra("open_branding", false)) {
                showBrandingDialog();
            } else if (getIntent() != null && getIntent().getBooleanExtra("open_config", false)) {
                showConfigDialog();
            } else if (getIntent() != null && getIntent().getBooleanExtra("request_gps_perms", false)) {
                requestGpsAndBtPermissions();
            }
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        HudOverlayService.closeShade(this);
        if (BootSequencer.isBootLoadingActive(this)) {
            return;
        }
        showingBootCover = false;
        cfg = ConfigStore.load(this);
        builtUnlockedUi = BootSequencer.isUserUnlocked(this);
        buildUi();
        if (intent != null && intent.getBooleanExtra("open_branding", false)) {
            showBrandingDialog();
        } else if (intent != null && intent.getBooleanExtra("open_config", false)) {
            showConfigDialog();
        } else if (intent != null && intent.getBooleanExtra("request_gps_perms", false)) {
            requestGpsAndBtPermissions();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (BootSequencer.isBootLoadingActive(this)) {
            if (!showingBootCover) {
                showingBootCover = true;
                View cover = new View(this);
                cover.setBackgroundColor(Color.BLACK);
                setContentView(cover);
            }
            BootSequencer.runOnceAfterBoot(this);
            return;
        }
        HudOverlayService.closeShade(this);
        if (showingBootCover || cfg == null || (!builtUnlockedUi && BootSequencer.isUserUnlocked(this))) {
            showingBootCover = false;
            cfg = ConfigStore.load(this);
            cfg.save(this);
            builtUnlockedUi = BootSequencer.isUserUnlocked(this);
            buildUi();
        }
        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_TIME_TICK);
        f.addAction(Intent.ACTION_TIME_CHANGED);
        f.addAction(Intent.ACTION_TIMEZONE_CHANGED);
        registerReceiver(clockRx, f);
        TimeZone.setDefault(null);
        updateHeader();
    }

    @Override
    protected void onPause() {
        super.onPause();
        try { unregisterReceiver(clockRx); } catch (Exception ignored) {}
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (bootRxRegistered) {
            try { unregisterReceiver(bootRx); } catch (Exception ignored) {}
            bootRxRegistered = false;
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (!showingBootCover && cfg != null) {
            buildUi();
        }
    }

    @Override
    public void onBackPressed() {
        // Home screen does not close on Back
    }

    private boolean isNight() {
        if ("DARK".equalsIgnoreCase(cfg.themeMode)) return true;
        if ("DAY".equalsIgnoreCase(cfg.themeMode)) return false;
        int uiMode = getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        return uiMode != Configuration.UI_MODE_NIGHT_NO;
    }

    private int px(int dp) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp, getResources().getDisplayMetrics()));
    }

    private GradientDrawable cardBg(int color, int strokeColor, int radiusDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(color);
        gd.setCornerRadius(px(radiusDp));
        if (strokeColor != 0) gd.setStroke(px(2), strokeColor);
        return gd;
    }

    private void buildUi() {
        boolean dark = isNight();
        int bgRoot = dark ? 0xFF05070B : 0xFFEAF0F7;
        int bgCard = dark ? 0xFF161F30 : 0xFFFFFFFF;
        int borderCard = dark ? 0xFF3E4E6B : 0xFF94A3B8;
        int txtPrimary = dark ? 0xFFFFFFFF : 0xFF0A0E17;
        int txtMuted = dark ? 0xFFCBD5E1 : 0xFF334155;
        int accent = cfg.getAccentColor();
        int accentBright = cfg.getAccentBright();
        int accentBorder = cfg.getAccentBorder();
        int onAccent = cfg.getOnAccentTextColor();

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(bgRoot);
        // Reserve left space only if user explicitly pinned the rail; otherwise use full 800px width!
        int leftPad = cfg.railPinned ? px(74) : px(10);
        root.setPadding(leftPad, px(8), px(10), px(8));

        // Top Header Bar (offset cleanly past top-left 146dp ☰ + 24h clock pill!)
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(cfg.railPinned ? px(78) : px(144), 0, px(4), px(8));

        TextView brand = new TextView(this);
        brand.setText(cfg.getBrandName());
        brand.setTextColor(accentBright);
        brand.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f);
        brand.setTypeface(Typeface.create("sans-serif-condensed", Typeface.BOLD));
        brand.setMaxLines(1);
        brand.setEllipsize(TextUtils.TruncateAt.END);
        brand.setOnClickListener(v -> showBrandingDialog());
        brand.setOnLongClickListener(v -> {
            showBrandingDialog();
            return true;
        });
        header.addView(brand, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        audioBadge = new TextView(this);
        audioBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        audioBadge.setTypeface(Typeface.DEFAULT_BOLD);
        audioBadge.setPadding(px(10), px(4), px(10), px(4));
        audioBadge.setOnClickListener(v -> {
            AppLauncher.resetAudioToHiFi(this, true);
            updateHeader();
        });
        header.addView(audioBadge);

        dateText = new TextView(this);
        dateText.setTextColor(txtPrimary);
        dateText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f);
        dateText.setTypeface(Typeface.DEFAULT_BOLD);
        dateText.setPadding(px(12), 0, 0, 0);
        header.addView(dateText);
        root.addView(header);

        // Main 2-column Cockpit Body
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.HORIZONTAL);
        root.addView(body, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // LEFT COLUMN (~42%): Media Controls + SIM2K-260 / Vehicle Card
        LinearLayout leftCol = new LinearLayout(this);
        leftCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams lcLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.42f);
        lcLp.setMargins(0, 0, px(8), 0);
        body.addView(leftCol, lcLp);

        // Card 1: Spotify / Media Deck
        LinearLayout mediaCard = new LinearLayout(this);
        mediaCard.setOrientation(LinearLayout.VERTICAL);
        mediaCard.setBackground(cardBg(bgCard, borderCard, 12));
        mediaCard.setPadding(px(10), px(8), px(10), px(8));
        LinearLayout.LayoutParams mcLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1.0f);
        mcLp.setMargins(0, 0, 0, px(8));
        leftCol.addView(mediaCard, mcLp);

        TextView mTitle = new TextView(this);
        mTitle.setText("SPOTIFY MEDIA");
        mTitle.setTextColor(0xFF4ADE80);
        mTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        mTitle.setTypeface(Typeface.DEFAULT_BOLD);
        mTitle.setPadding(0, 0, 0, px(6));
        mediaCard.addView(mTitle);

        LinearLayout mediaBtns = new LinearLayout(this);
        mediaBtns.setOrientation(LinearLayout.HORIZONTAL);
        mediaBtns.setGravity(Gravity.CENTER);
        int mBtnBg = dark ? 0xFF253249 : 0xFFE2E8F0;
        mediaBtns.addView(makeButton("⏮", mBtnBg, txtPrimary, 26, v -> AppLauncher.sendMediaKey(this, KeyEvent.KEYCODE_MEDIA_PREVIOUS, "com.spotify.music")));
        mediaBtns.addView(makeButton("⏯", 0xFF1DB954, Color.WHITE, 28, v -> AppLauncher.sendMediaKey(this, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, "com.spotify.music")));
        mediaBtns.addView(makeButton("⏭", mBtnBg, txtPrimary, 26, v -> AppLauncher.sendMediaKey(this, KeyEvent.KEYCODE_MEDIA_NEXT, "com.spotify.music")));
        mediaCard.addView(mediaBtns, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // Card 2: Vehicle Hub & Quick Controls
        LinearLayout canCard = new LinearLayout(this);
        canCard.setOrientation(LinearLayout.VERTICAL);
        canCard.setBackground(cardBg(bgCard, borderCard, 12));
        canCard.setPadding(px(10), px(8), px(10), px(8));
        leftCol.addView(canCard, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1.0f));

        TextView cTitle = new TextView(this);
        cTitle.setText(cfg.getVehicleSubtitle());
        cTitle.setTextColor(accentBright);
        cTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        cTitle.setTypeface(Typeface.DEFAULT_BOLD);
        cTitle.setMaxLines(1);
        cTitle.setEllipsize(TextUtils.TruncateAt.END);
        cTitle.setOnClickListener(v -> showBrandingDialog());
        canCard.addView(cTitle);

        TextView cSub = new TextView(this);
        cSub.setText("Tap ☰ clock: Apps • Swipe top: Menu");
        cSub.setTextColor(txtMuted);
        cSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        cSub.setTypeface(Typeface.DEFAULT_BOLD);
        cSub.setPadding(0, px(4), 0, px(8));
        canCard.addView(cSub);

        LinearLayout canRow = new LinearLayout(this);
        canRow.setOrientation(LinearLayout.HORIZONTAL);
        canRow.addView(makeCompactBtn("Boot Seq", dark ? 0xFF253249 : 0xFFE2E8F0, txtPrimary, v -> BootSequencer.runNow(this, false)));
        canRow.addView(makeCompactBtn("Reset Hi-Fi", 0xFF2563EB, Color.WHITE, v -> {
            AppLauncher.resetAudioToHiFi(this, true);
            updateHeader();
        }));
        canCard.addView(canRow, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, px(48)));

        // RIGHT COLUMN (~58%): Hero Split Button + 2x2 Primary Tiles + Utility Strip
        LinearLayout rightCol = new LinearLayout(this);
        rightCol.setOrientation(LinearLayout.VERTICAL);
        body.addView(rightCol, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.58f));

        // Hero Split-Screen CTA (dynamically reflects programmed split Left + Right apps; hold to reprogram!)
        TextView heroSplit = new TextView(this);
        String effLeft = cfg.getEffectiveSplitLeft(this);
        String effRight = cfg.getEffectiveSplitRight(this);
        String leftLabel = ConfigStore.getShortAppLabel(this, effLeft != null ? effLeft : cfg.splitLeftPkg).toUpperCase(Locale.US);
        String rightLabel = ConfigStore.getShortAppLabel(this, effRight != null ? effRight : cfg.splitRightPkg).toUpperCase(Locale.US);
        heroSplit.setText("◫  " + leftLabel + " + " + rightLabel + " SPLIT");
        heroSplit.setTextColor(onAccent);
        heroSplit.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18.5f);
        heroSplit.setTypeface(Typeface.DEFAULT_BOLD);
        heroSplit.setGravity(Gravity.CENTER);
        heroSplit.setMaxLines(1);
        heroSplit.setEllipsize(TextUtils.TruncateAt.END);
        heroSplit.setPadding(px(10), 0, px(10), 0);
        heroSplit.setBackground(cardBg(accent, accentBorder, 11));
        heroSplit.setOnClickListener(v -> AppLauncher.launchSplitPair(this, cfg.getEffectiveSplitLeft(this), cfg.getEffectiveSplitRight(this)));
        heroSplit.setOnLongClickListener(v -> {
            HudOverlayService.openSplitPicker(this);
            return true;
        });
        LinearLayout.LayoutParams hsLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, px(56));
        hsLp.setMargins(0, 0, 0, px(8));
        rightCol.addView(heroSplit, hsLp);

        // 2x2 Primary App Tiles (First 4 slots from ConfigStore)
        LinearLayout gridRow1 = new LinearLayout(this);
        gridRow1.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams r1Lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        r1Lp.setMargins(0, 0, 0, px(8));
        rightCol.addView(gridRow1, r1Lp);

        LinearLayout gridRow2 = new LinearLayout(this);
        gridRow2.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams r2Lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        r2Lp.setMargins(0, 0, 0, px(8));
        rightCol.addView(gridRow2, r2Lp);

        PackageManager pm = getPackageManager();
        for (int i = 0; i < Math.min(4, cfg.railApps.size()); i++) {
            ConfigStore.AppSlot slot = cfg.railApps.get(i);
            View tile = makeAppTile(pm, slot, bgCard, borderCard, txtPrimary, txtMuted);
            if (i < 2) gridRow1.addView(tile);
            else gridRow2.addView(tile);
        }

        // Bottom Utility Bar
        LinearLayout utilBar = new LinearLayout(this);
        utilBar.setOrientation(LinearLayout.HORIZONTAL);
        int uBg = dark ? 0xFF232F44 : 0xFFDCE4F0;
        utilBar.addView(makeCompactBtn("Apps", uBg, txtPrimary, v -> showAllAppsDialog()));
        utilBar.addView(makeCompactBtn("Waze", uBg, txtPrimary, v -> AppLauncher.launchPackage(this, "com.waze")));
        utilBar.addView(makeCompactBtn("Chrome", uBg, txtPrimary, v -> AppLauncher.launchPackage(this, "com.android.chrome")));
        utilBar.addView(makeCompactBtn("Play", uBg, txtPrimary, v -> AppLauncher.launchPackage(this, "com.android.vending")));
        utilBar.addView(makeCompactBtn("Cfg", uBg, txtPrimary, v -> showConfigDialog()));
        rightCol.addView(utilBar, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, px(48)));

        setContentView(root);
        updateHeader();
    }

    private View makeAppTile(PackageManager pm, ConfigStore.AppSlot slot, int bgCard, int borderCard, int txtPrimary, int txtMuted) {
        LinearLayout tile = new LinearLayout(this);
        tile.setOrientation(LinearLayout.HORIZONTAL);
        tile.setGravity(Gravity.CENTER_VERTICAL);
        tile.setPadding(px(10), px(6), px(10), px(6));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f);
        lp.setMargins(px(3), 0, px(3), 0);
        tile.setLayoutParams(lp);

        boolean installed = ConfigStore.isInstalled(pm, slot.packageName);
        tile.setBackground(cardBg(bgCard, installed ? slot.accentColor : borderCard, 11));

        Drawable icon = null;
        if (installed) {
            try { icon = pm.getApplicationIcon(slot.packageName); } catch (Exception ignored) {}
        }
        if (icon != null) {
            ImageView iv = new ImageView(this);
            iv.setImageDrawable(icon);
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(px(40), px(40));
            ilp.setMargins(0, 0, px(8), 0);
            tile.addView(iv, ilp);
        } else {
            TextView badge = new TextView(this);
            badge.setText(slot.badge);
            badge.setTextColor(Color.WHITE);
            badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
            badge.setTypeface(Typeface.DEFAULT_BOLD);
            badge.setGravity(Gravity.CENTER);
            badge.setBackground(cardBg(installed ? slot.accentColor : 0xFF334155, 0xFF64748B, 8));
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(px(42), px(42));
            blp.setMargins(0, 0, px(8), 0);
            tile.addView(badge, blp);
        }

        LinearLayout textCol = new LinearLayout(this);
        textCol.setOrientation(LinearLayout.VERTICAL);
        TextView name = new TextView(this);
        name.setText(slot.label);
        name.setTextColor(txtPrimary);
        name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        name.setMaxLines(2);
        name.setEllipsize(TextUtils.TruncateAt.END);
        textCol.addView(name);

        TextView sub = new TextView(this);
        sub.setText(installed ? "Ready" : "Not installed");
        sub.setTextColor(installed ? 0xFF4ADE80 : txtMuted);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        sub.setTypeface(Typeface.DEFAULT_BOLD);
        textCol.addView(sub);
        tile.addView(textCol, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        tile.setOnClickListener(v -> {
            if (!AppLauncher.launchPackage(this, slot.packageName)) {
                Toast.makeText(this, slot.label + " isn't installed yet — open Play Store or push APK", Toast.LENGTH_SHORT).show();
            }
        });
        tile.setOnLongClickListener(v -> {
            pickAppForSlot(slot);
            return true;
        });
        return tile;
    }

    private View makeButton(String text, int bg, int fg, int sp, View.OnClickListener click) {
        TextView tv = new TextView(this);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, px(64), 1f);
        lp.setMargins(px(4), 0, px(4), 0);
        tv.setLayoutParams(lp);
        tv.setText(text);
        tv.setTextColor(fg);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setBackground(cardBg(bg, 0x44FFFFFF, 10));
        tv.setOnClickListener(click);
        return tv;
    }

    private View makeCompactBtn(String text, int bg, int fg, View.OnClickListener click) {
        TextView tv = new TextView(this);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f);
        lp.setMargins(px(3), 0, px(3), 0);
        tv.setLayoutParams(lp);
        tv.setText(text);
        tv.setTextColor(fg);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setMaxLines(1);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setBackground(cardBg(bg, 0x44FFFFFF, 9));
        tv.setOnClickListener(click);
        return tv;
    }

    private void updateHeader() {
        if (dateText != null) {
            dateText.setText(new SimpleDateFormat("EEE, MMM d", Locale.US).format(new Date()));
        }
        if (audioBadge != null) {
            int mode = (audioManager != null) ? audioManager.getMode() : AudioManager.MODE_NORMAL;
            boolean ok = (mode == AudioManager.MODE_NORMAL);
            audioBadge.setText(ok ? "HI-FI STEREO" : "VOICE MODE (" + mode + ")");
            audioBadge.setTextColor(ok ? 0xFF22C55E : 0xFFFF9800);
            audioBadge.setBackground(cardBg(ok ? 0x2222C55E : 0x33FF9800, ok ? 0xFF22C55E : 0xFFFF9800, 6));
        }
    }

    private List<ResolveInfo> getLaunchableApps() {
        PackageManager pm = getPackageManager();
        Intent i = new Intent(Intent.ACTION_MAIN, null);
        i.addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> list = pm.queryIntentActivities(i, 0);
        Collections.sort(list, (a, b) -> a.loadLabel(pm).toString().compareToIgnoreCase(b.loadLabel(pm).toString()));
        return list;
    }

    private void showAllAppsDialog() {
        PackageManager pm = getPackageManager();
        List<ResolveInfo> apps = getLaunchableApps();

        ScrollView sv = new ScrollView(this);
        GridLayout grid = new GridLayout(this);
        grid.setColumnCount(4);
        grid.setPadding(px(10), px(10), px(10), px(10));

        AlertDialog dlg = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("All Installed Apps (" + apps.size() + ")")
                .setView(sv)
                .setNegativeButton("Close", null)
                .create();

        for (ResolveInfo ri : apps) {
            String pkg = ri.activityInfo.packageName;
            if (pkg.equals(getPackageName())) continue;
            LinearLayout cell = new LinearLayout(this);
            cell.setOrientation(LinearLayout.VERTICAL);
            cell.setGravity(Gravity.CENTER);
            cell.setPadding(px(6), px(8), px(6), px(8));
            GridLayout.LayoutParams glp = new GridLayout.LayoutParams();
            glp.width = px(140);
            glp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
            cell.setLayoutParams(glp);

            ImageView iv = new ImageView(this);
            iv.setImageDrawable(ri.loadIcon(pm));
            cell.addView(iv, new LinearLayout.LayoutParams(px(48), px(48)));

            TextView tv = new TextView(this);
            tv.setText(ri.loadLabel(pm));
            tv.setTextColor(Color.WHITE);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
            tv.setTypeface(Typeface.DEFAULT_BOLD);
            tv.setGravity(Gravity.CENTER);
            tv.setMaxLines(1);
            tv.setEllipsize(TextUtils.TruncateAt.END);
            tv.setPadding(0, px(6), 0, 0);
            cell.addView(tv);

            cell.setOnClickListener(v -> {
                dlg.dismiss();
                AppLauncher.launchPackage(this, pkg);
            });
            grid.addView(cell);
        }
        sv.addView(grid);
        dlg.show();
    }

    private void pickAppForSlot(ConfigStore.AppSlot slot) {
        PackageManager pm = getPackageManager();
        List<ResolveInfo> apps = getLaunchableApps();
        List<String> names = new ArrayList<>();
        List<String> pkgs = new ArrayList<>();
        for (ResolveInfo ri : apps) {
            if (ri.activityInfo.packageName.equals(getPackageName())) continue;
            names.add(ri.loadLabel(pm).toString() + " (" + ri.activityInfo.packageName + ")");
            pkgs.add(ri.activityInfo.packageName);
        }
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Assign App to Slot: " + slot.label)
                .setItems(names.toArray(new String[0]), (d, which) -> {
                    String chosen = pkgs.get(which);
                    slot.packageName = chosen;
                    String lbl = names.get(which).split(" \\(")[0];
                    slot.label = lbl;
                    slot.badge = lbl.length() >= 3 ? lbl.substring(0, 3).toUpperCase(Locale.US) : lbl.toUpperCase(Locale.US);
                    cfg.save(this);
                    HudOverlayService.reload(this);
                    buildUi();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void pickAppForSplitSide(String title, boolean isLeft, Runnable onPicked) {
        PackageManager pm = getPackageManager();
        List<ResolveInfo> apps = getLaunchableApps();
        List<String> names = new ArrayList<>();
        List<String> pkgs = new ArrayList<>();
        for (ResolveInfo ri : apps) {
            String pkg = ri.activityInfo.packageName;
            if (pkg.equals(getPackageName()) || "com.android.launcher3".equals(pkg)) continue;
            names.add(ri.loadLabel(pm).toString() + " (" + pkg + ")");
            pkgs.add(pkg);
        }
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(title)
                .setItems(names.toArray(new String[0]), (d, which) -> {
                    String chosen = pkgs.get(which);
                    if (isLeft) {
                        if (chosen.equals(cfg.splitRightPkg)) cfg.splitRightPkg = cfg.splitLeftPkg;
                        cfg.splitLeftPkg = chosen;
                    } else {
                        if (chosen.equals(cfg.splitLeftPkg)) cfg.splitLeftPkg = cfg.splitRightPkg;
                        cfg.splitRightPkg = chosen;
                    }
                    cfg.save(this);
                    HudOverlayService.reload(this);
                    buildUi();
                    if (onPicked != null) onPicked.run();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void showConfigDialog() {
        ScrollView sv = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(px(16), px(12), px(16), px(12));

        int accent = cfg.getAccentColor();
        int accentBright = cfg.getAccentBright();
        int accentBorder = cfg.getAccentBorder();
        int onAccent = cfg.getOnAccentTextColor();

        // Top CTA: Vehicle Branding & Startup Media Studio
        TextView brandStudioBtn = new TextView(this);
        String mediaSummary;
        if (BrandTheme.MODE_CUSTOM.equals(cfg.bootMediaMode) && !TextUtils.isEmpty(cfg.bootMediaDisplayName)) {
            mediaSummary = cfg.bootMediaDisplayName;
        } else if (BrandTheme.MODE_BUILTIN.equals(cfg.bootMediaMode)) {
            mediaSummary = "Built-in Video";
        } else if (BrandTheme.MODE_OFF.equals(cfg.bootMediaMode)) {
            mediaSummary = "Startup Media Off";
        } else {
            mediaSummary = "Branded Splash";
        }
        brandStudioBtn.setText("🎨  Branding & Startup Media  •  " + cfg.getBrandName() + " (" + mediaSummary + ")");
        brandStudioBtn.setTextColor(onAccent);
        brandStudioBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        brandStudioBtn.setTypeface(Typeface.DEFAULT_BOLD);
        brandStudioBtn.setGravity(Gravity.CENTER_VERTICAL);
        brandStudioBtn.setPadding(px(14), px(11), px(14), px(11));
        brandStudioBtn.setBackground(cardBg(accent, accentBorder, 10));
        LinearLayout.LayoutParams bsbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bsbLp.setMargins(0, 0, 0, px(10));
        box.addView(brandStudioBtn, bsbLp);

        final CheckBox cbSplit = makeCheck("", cfg.autoSplitOnBoot);
        CheckBox cbResume = makeCheck("Auto-resume Spotify playback on Boot", cfg.autoResumeSpotify);
        CheckBox cbRail = makeCheck("Always Pin Left Rail (off = collapse to ☰ clock)", cfg.railPinned);
        CheckBox cb24h = makeCheck("24-Hour Persistent Clock", cfg.clock24h);
        CheckBox cbAudio = makeCheck("Audio Guard (auto-reset leaked voice/mic mode)", cfg.audioGuardEnabled);
        String wifiLbl = TextUtils.isEmpty(cfg.homeWifiSsid)
                ? "Auto-enable Wireless ADB (55555) on Home Wi-Fi"
                : ("Auto-enable Wireless ADB (55555) on Home Wi-Fi (" + cfg.homeWifiSsid + ")");
        CheckBox cbAdb = makeCheck(wifiLbl, cfg.autoAdbOnHomeWifi);
        CheckBox cbGpsBridge = makeCheck("RaceBox BT GPS Bridge (seamless auto-switch + native Hz sync)", cfg.gpsBridgeEnabled);
        CheckBox cbGpsDot = makeCheck("Status Bar GPS Health Dot (by Wi-Fi symbol)", cfg.gpsDotEnabled);

        box.addView(cbSplit);
        box.addView(cbResume);
        box.addView(cbRail);
        box.addView(cb24h);
        box.addView(cbAudio);
        box.addView(cbAdb);

        EditText etHomeWifi = makeDialogInput("Home Wi-Fi SSID for Auto-ADB (optional)", cfg.homeWifiSsid);
        LinearLayout.LayoutParams hwLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hwLp.setMargins(px(28), 0, 0, px(6));
        box.addView(etHomeWifi, hwLp);

        box.addView(cbGpsBridge);
        box.addView(cbGpsDot);

        // Programmable Default Split-Screen Pair (Boot + 1-Tap Split2 + Home Hero + Rail SPLIT)
        TextView splitHdr = new TextView(this);
        splitHdr.setText("\nProgrammable Split-Screen Apps (Boot & 1-Tap Split):");
        splitHdr.setTextColor(accentBright);
        splitHdr.setTypeface(Typeface.DEFAULT_BOLD);
        box.addView(splitHdr);

        final TextView splitLeftLabel = new TextView(this);
        splitLeftLabel.setTextColor(Color.WHITE);
        splitLeftLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        splitLeftLabel.setTypeface(Typeface.DEFAULT_BOLD);

        final TextView splitRightLabel = new TextView(this);
        splitRightLabel.setTextColor(Color.WHITE);
        splitRightLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        splitRightLabel.setTypeface(Typeface.DEFAULT_BOLD);

        final Runnable refreshSplitLabels = () -> {
            String lName = ConfigStore.getAppDisplayName(this, cfg.splitLeftPkg);
            String rName = ConfigStore.getAppDisplayName(this, cfg.splitRightPkg);
            cbSplit.setText("Auto-launch Split on Boot (" + lName + " + " + rName + ")");
            splitLeftLabel.setText("Left Screen:  " + lName);
            splitRightLabel.setText("Right Screen:  " + rName);
        };
        refreshSplitLabels.run();

        LinearLayout splitLeftRow = new LinearLayout(this);
        splitLeftRow.setOrientation(LinearLayout.HORIZONTAL);
        splitLeftRow.setGravity(Gravity.CENTER_VERTICAL);
        splitLeftRow.setPadding(0, px(6), 0, px(4));
        splitLeftRow.addView(splitLeftLabel, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView pickLeftBtn = new TextView(this);
        pickLeftBtn.setText("Pick Left");
        pickLeftBtn.setTextColor(0xFF38BDF8);
        pickLeftBtn.setTypeface(Typeface.DEFAULT_BOLD);
        pickLeftBtn.setPadding(px(12), px(6), px(6), px(6));
        pickLeftBtn.setOnClickListener(v -> pickAppForSplitSide("Select Left Split App", true, refreshSplitLabels));
        splitLeftRow.addView(pickLeftBtn);
        box.addView(splitLeftRow);

        LinearLayout splitRightRow = new LinearLayout(this);
        splitRightRow.setOrientation(LinearLayout.HORIZONTAL);
        splitRightRow.setGravity(Gravity.CENTER_VERTICAL);
        splitRightRow.setPadding(0, px(4), 0, px(6));
        splitRightRow.addView(splitRightLabel, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView pickRightBtn = new TextView(this);
        pickRightBtn.setText("Pick Right");
        pickRightBtn.setTextColor(0xFF4ADE80);
        pickRightBtn.setTypeface(Typeface.DEFAULT_BOLD);
        pickRightBtn.setPadding(px(12), px(6), px(6), px(6));
        pickRightBtn.setOnClickListener(v -> pickAppForSplitSide("Select Right Split App", false, refreshSplitLabels));
        splitRightRow.addView(pickRightBtn);
        box.addView(splitRightRow);

        LinearLayout splitActions = new LinearLayout(this);
        splitActions.setOrientation(LinearLayout.HORIZONTAL);
        splitActions.setPadding(0, px(2), 0, px(6));
        TextView swapSplitBtn = new TextView(this);
        swapSplitBtn.setText("⇄ Swap Left / Right");
        swapSplitBtn.setTextColor(0xFFE2E8F0);
        swapSplitBtn.setTypeface(Typeface.DEFAULT_BOLD);
        swapSplitBtn.setPadding(px(10), px(6), px(12), px(6));
        swapSplitBtn.setBackground(cardBg(0xFF253249, 0xFF475569, 8));
        swapSplitBtn.setOnClickListener(v -> {
            String tmp = cfg.splitLeftPkg;
            cfg.splitLeftPkg = cfg.splitRightPkg;
            cfg.splitRightPkg = tmp;
            cfg.save(this);
            HudOverlayService.reload(this);
            buildUi();
            refreshSplitLabels.run();
        });
        LinearLayout.LayoutParams swLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        swLp.setMargins(0, 0, px(10), 0);
        splitActions.addView(swapSplitBtn, swLp);

        TextView openSplitMenuBtn = new TextView(this);
        openSplitMenuBtn.setText("⊟ Open Split Presets");
        openSplitMenuBtn.setTextColor(onAccent);
        openSplitMenuBtn.setTypeface(Typeface.DEFAULT_BOLD);
        openSplitMenuBtn.setPadding(px(10), px(6), px(12), px(6));
        openSplitMenuBtn.setBackground(cardBg(accent, accentBorder, 8));
        openSplitMenuBtn.setOnClickListener(v -> HudOverlayService.openSplitPicker(this));
        splitActions.addView(openSplitMenuBtn);
        box.addView(splitActions);

        TextView railHdr = new TextView(this);
        railHdr.setText("\nBoot Auto-Start & Rail Slots (tap slot to change app):");
        railHdr.setTextColor(accentBright);
        railHdr.setTypeface(Typeface.DEFAULT_BOLD);
        box.addView(railHdr);

        List<CheckBox> slotChecks = new ArrayList<>();
        for (ConfigStore.AppSlot slot : cfg.railApps) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            CheckBox sc = makeCheck(slot.label + (slot.packageName.isEmpty() ? " (unassigned)" : ""), slot.autoStart);
            row.addView(sc, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            TextView chg = new TextView(this);
            chg.setText("Pick App");
            chg.setTextColor(0xFF38BDF8);
            chg.setPadding(px(10), px(6), px(6), px(6));
            chg.setOnClickListener(v -> pickAppForSlot(slot));
            row.addView(chg);
            box.addView(row);
            slotChecks.add(sc);
        }

        TextView pathNote = new TextView(this);
        pathNote.setText("\nConfig JSON: /sdcard/" + ConfigStore.getExternalConfigFile().getName() + " (editable via ADB)");
        pathNote.setTextColor(0xFF94A3B8);
        pathNote.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        box.addView(pathNote);

        sv.addView(box);

        AlertDialog dlg = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(cfg.getBrandName() + " Configuration")
                .setView(sv)
                .setPositiveButton("Save & Apply", (d, w) -> {
                    cfg.autoSplitOnBoot = cbSplit.isChecked();
                    cfg.autoResumeSpotify = cbResume.isChecked();
                    cfg.railPinned = cbRail.isChecked();
                    cfg.clock24h = cb24h.isChecked();
                    cfg.audioGuardEnabled = cbAudio.isChecked();
                    cfg.autoAdbOnHomeWifi = cbAdb.isChecked();
                    cfg.homeWifiSsid = etHomeWifi.getText().toString().trim();
                    cfg.gpsBridgeEnabled = cbGpsBridge.isChecked();
                    cfg.gpsDotEnabled = cbGpsDot.isChecked();
                    for (int i = 0; i < slotChecks.size(); i++) {
                        cfg.railApps.get(i).autoStart = slotChecks.get(i).isChecked();
                    }
                    cfg.save(this);
                    HudOverlayService.reload(this);
                    buildUi();
                    Toast.makeText(this, cfg.getBrandName() + " saved", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("Cancel", null)
                .create();

        brandStudioBtn.setOnClickListener(v -> {
            dlg.dismiss();
            showBrandingDialog();
        });
        dlg.show();
    }

    private static final int REQ_PICK_BOOT_MEDIA = 4043;

    private void showBrandingDialog() {
        ScrollView sv = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(px(16), px(10), px(16), px(12));

        final int[] draftAccent = new int[]{cfg.getAccentColor()};
        final String[] draftMode = new String[]{BrandTheme.normalizeBootMediaMode(cfg.bootMediaMode)};
        final String[] draftScale = new String[]{BrandTheme.normalizeBootMediaScale(cfg.bootMediaScale)};
        final int[] draftHoldMs = new int[]{BrandTheme.clampHoldMs(cfg.bootMediaMinHoldMs)};
        final boolean hasBuiltIn = StartupMediaManager.hasBuiltInBootVideo(this);

        TextView idHdr = makeSectionHdr("Vehicle Identity", cfg.getAccentBright());
        box.addView(idHdr);

        EditText etBrand = makeDialogInput("Car / Brand Name (e.g. GOLF R, M3 COMP, STINGER GT)", cfg.getBrandName());
        box.addView(etBrand, marginLp(0, px(4), 0, px(6)));

        EditText etSubtitle = makeDialogInput("Cockpit Subtitle (e.g. COCKPIT • HUD, EA888 • HUD)", cfg.getVehicleSubtitle());
        box.addView(etSubtitle, marginLp(0, 0, 0, px(6)));

        EditText etOem = makeDialogInput("OEM Return Button Label (e.g. OEM, BMW, Kia, Honda)", cfg.getOemButtonLabel());
        box.addView(etOem, marginLp(0, 0, 0, px(8)));

        // Accent color swatches + custom hex
        TextView colorHdr = makeSectionHdr("Theme Accent Color", cfg.getAccentBright());
        box.addView(colorHdr);

        final EditText etHex = makeDialogInput("#RRGGBB", BrandTheme.formatHexColor(draftAccent[0]));
        final List<TextView> swatchViews = new ArrayList<>();

        LinearLayout swatchRow1 = new LinearLayout(this);
        swatchRow1.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout swatchRow2 = new LinearLayout(this);
        swatchRow2.setOrientation(LinearLayout.HORIZONTAL);

        final Runnable[] refreshSwatchUi = new Runnable[1];
        for (int i = 0; i < BrandTheme.ACCENT_PRESETS.length; i++) {
            final BrandTheme.AccentPreset preset = BrandTheme.ACCENT_PRESETS[i];
            TextView sw = new TextView(this);
            sw.setText(preset.name);
            sw.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            sw.setTypeface(Typeface.DEFAULT_BOLD);
            sw.setGravity(Gravity.CENTER);
            sw.setMaxLines(1);
            sw.setEllipsize(TextUtils.TruncateAt.END);
            sw.setPadding(px(4), px(8), px(4), px(8));
            sw.setOnClickListener(v -> {
                draftAccent[0] = preset.color;
                etHex.setText(BrandTheme.formatHexColor(preset.color));
                if (refreshSwatchUi[0] != null) refreshSwatchUi[0].run();
            });
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0, px(38), 1f);
            slp.setMargins(px(3), px(3), px(3), px(3));
            if (i < 4) swatchRow1.addView(sw, slp);
            else swatchRow2.addView(sw, slp);
            swatchViews.add(sw);
        }
        box.addView(swatchRow1);
        box.addView(swatchRow2);

        LinearLayout hexRow = new LinearLayout(this);
        hexRow.setOrientation(LinearLayout.HORIZONTAL);
        hexRow.setGravity(Gravity.CENTER_VERTICAL);
        hexRow.addView(etHex, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView applyHexBtn = makeDialogPill("Apply Hex", 0xFF253249, 0xFF64748B, Color.WHITE, v -> {
            int parsed = BrandTheme.parseHexColor(etHex.getText().toString(), draftAccent[0]);
            draftAccent[0] = parsed;
            etHex.setText(BrandTheme.formatHexColor(parsed));
            if (refreshSwatchUi[0] != null) refreshSwatchUi[0].run();
        });
        LinearLayout.LayoutParams ahLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ahLp.setMargins(px(8), 0, 0, 0);
        hexRow.addView(applyHexBtn, ahLp);
        box.addView(hexRow, marginLp(0, px(6), 0, px(10)));

        // Startup Media Mode selector
        TextView mediaHdr = makeSectionHdr("Startup Media (Video / Animated GIF / Image / Branded Splash)", cfg.getAccentBright());
        box.addView(mediaHdr);

        LinearLayout modeRow = new LinearLayout(this);
        modeRow.setOrientation(LinearLayout.HORIZONTAL);
        final List<String> modeKeys = new ArrayList<>();
        final List<TextView> modeBtns = new ArrayList<>();

        modeKeys.add(BrandTheme.MODE_SPLASH);
        modeKeys.add(BrandTheme.MODE_CUSTOM);
        if (hasBuiltIn) modeKeys.add(BrandTheme.MODE_BUILTIN);
        modeKeys.add(BrandTheme.MODE_OFF);

        final TextView mediaStatusTv = new TextView(this);
        mediaStatusTv.setTextColor(0xFFCBD5E1);
        mediaStatusTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        mediaStatusTv.setPadding(px(10), px(8), px(10), px(8));
        mediaStatusTv.setBackground(cardBg(0xFF151E2E, 0xFF334155, 8));

        final TextView scaleBtn = makeDialogPill("", 0xFF253249, 0xFF475569, Color.WHITE, null);
        final TextView holdBtn = makeDialogPill("", 0xFF253249, 0xFF475569, Color.WHITE, null);
        final TextView clearMediaBtn = makeDialogPill("✕ Clear", 0xFF4C1D24, 0xFFFF4D5A, 0xFFFFB4BC, null);
        final CheckBox cbBootAudio = makeCheck("Play startup video audio (when music is idle)", cfg.bootMediaAudio);

        final Runnable refreshMediaUi = () -> {
            int curAccent = draftAccent[0];
            int curBright = BrandTheme.brightAccent(curAccent);
            int curBorder = BrandTheme.borderAccent(curAccent);
            int curOnAccent = BrandTheme.onAccentTextColor(curAccent);

            idHdr.setTextColor(curBright);
            colorHdr.setTextColor(curBright);
            mediaHdr.setTextColor(curBright);

            for (int i = 0; i < BrandTheme.ACCENT_PRESETS.length; i++) {
                BrandTheme.AccentPreset p = BrandTheme.ACCENT_PRESETS[i];
                TextView sw = swatchViews.get(i);
                boolean selected = (p.color == curAccent);
                sw.setTextColor(BrandTheme.onAccentTextColor(p.color));
                sw.setBackground(cardBg(p.color, selected ? Color.WHITE : 0x55FFFFFF, 8));
            }

            for (int i = 0; i < modeKeys.size(); i++) {
                String k = modeKeys.get(i);
                TextView b = modeBtns.get(i);
                boolean active = k.equals(draftMode[0]);
                b.setBackground(cardBg(active ? curAccent : 0xFF1E293B, active ? curBorder : 0xFF475569, 8));
                b.setTextColor(active ? curOnAccent : 0xFFE2E8F0);
            }

            File activeFile = StartupMediaManager.resolveCustomMediaFile(this, cfg);
            boolean hasCustomFile = activeFile != null && activeFile.exists();
            if (hasCustomFile) {
                String name = !TextUtils.isEmpty(cfg.bootMediaDisplayName) ? cfg.bootMediaDisplayName : activeFile.getName();
                String kind = BrandTheme.resolveEffectiveKind(cfg.bootMediaKind, name, null);
                String kindBadge = BrandTheme.KIND_IMAGE.equals(kind) ? "IMAGE / GIF" : "VIDEO";
                mediaStatusTv.setText("Selected: " + name + "  [" + kindBadge + " • " + BrandTheme.formatByteSize(activeFile.length()) + "]");
                clearMediaBtn.setVisibility(View.VISIBLE);
            } else {
                mediaStatusTv.setText("No custom file selected — pick an MP4, WebM, MKV, GIF, WebP, PNG, or JPG.");
                clearMediaBtn.setVisibility(View.GONE);
            }

            scaleBtn.setText(BrandTheme.SCALE_FIT.equals(draftScale[0]) ? "Scale: Fit (Letterbox)" : "Scale: Fill (Crop)");
            holdBtn.setText(String.format(Locale.US, "Hold: %.1fs", draftHoldMs[0] / 1000.0));
        };
        refreshSwatchUi[0] = refreshMediaUi;

        for (String key : modeKeys) {
            String label;
            if (BrandTheme.MODE_SPLASH.equals(key)) label = "Branded Splash";
            else if (BrandTheme.MODE_CUSTOM.equals(key)) label = "Custom File";
            else if (BrandTheme.MODE_BUILTIN.equals(key)) label = "Built-in";
            else label = "Off";
            TextView mb = makeDialogPill(label, 0xFF1E293B, 0xFF475569, Color.WHITE, v -> {
                draftMode[0] = key;
                refreshMediaUi.run();
            });
            LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(0, px(40), 1f);
            mlp.setMargins(px(3), 0, px(3), 0);
            modeRow.addView(mb, mlp);
            modeBtns.add(mb);
        }
        box.addView(modeRow, marginLp(0, px(4), 0, px(8)));
        box.addView(mediaStatusTv, marginLp(0, 0, 0, px(8)));

        // Picker action row: System Picker | Browse /sdcard | Clear
        LinearLayout pickRow = new LinearLayout(this);
        pickRow.setOrientation(LinearLayout.HORIZONTAL);
        TextView sysPickBtn = makeDialogPill("📁 System Picker", 0xFF0284C7, 0xFF38BDF8, Color.WHITE, v -> {
            onBootMediaUpdatedUi = () -> {
                draftMode[0] = BrandTheme.MODE_CUSTOM;
                refreshMediaUi.run();
            };
            launchSystemMediaPicker();
        });
        TextView sdPickBtn = makeDialogPill("💾 Browse /sdcard", 0xFF15803D, 0xFF4ADE80, Color.WHITE, v ->
                showLocalMediaBrowserDialog(() -> {
                    draftMode[0] = BrandTheme.MODE_CUSTOM;
                    refreshMediaUi.run();
                }));
        clearMediaBtn.setOnClickListener(v -> {
            StartupMediaManager.clearImportedMedia(this);
            cfg.bootMediaPath = "";
            cfg.bootMediaDisplayName = "";
            cfg.bootMediaKind = BrandTheme.KIND_AUTO;
            if (BrandTheme.MODE_CUSTOM.equals(draftMode[0])) {
                draftMode[0] = BrandTheme.MODE_SPLASH;
                cfg.bootMediaMode = BrandTheme.MODE_SPLASH;
            }
            cfg.save(this);
            refreshMediaUi.run();
            Toast.makeText(this, "Cleared custom startup media", Toast.LENGTH_SHORT).show();
        });
        pickRow.addView(sysPickBtn, weightLp(1f, 0, px(6)));
        pickRow.addView(sdPickBtn, weightLp(1f, 0, px(6)));
        pickRow.addView(clearMediaBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, px(42)));
        box.addView(pickRow, marginLp(0, 0, 0, px(8)));

        // Scale + Hold row
        LinearLayout optRow = new LinearLayout(this);
        optRow.setOrientation(LinearLayout.HORIZONTAL);
        scaleBtn.setOnClickListener(v -> {
            draftScale[0] = BrandTheme.SCALE_FIT.equals(draftScale[0]) ? BrandTheme.SCALE_CROP : BrandTheme.SCALE_FIT;
            refreshMediaUi.run();
        });
        holdBtn.setOnClickListener(v -> {
            if (draftHoldMs[0] < 3000) draftHoldMs[0] = 3500;
            else if (draftHoldMs[0] < 4500) draftHoldMs[0] = 5000;
            else if (draftHoldMs[0] < 7000) draftHoldMs[0] = 8000;
            else draftHoldMs[0] = 2000;
            refreshMediaUi.run();
        });
        optRow.addView(scaleBtn, weightLp(1f, 0, px(6)));
        optRow.addView(holdBtn, weightLp(1f, 0, 0));
        box.addView(optRow, marginLp(0, 0, 0, px(4)));
        box.addView(cbBootAudio);

        final Runnable applyDraftToConfig = () -> {
            cfg.brandName = BrandTheme.sanitizeBrandName(etBrand.getText().toString());
            cfg.vehicleSubtitle = BrandTheme.sanitizeSubtitle(etSubtitle.getText().toString());
            cfg.oemButtonLabel = BrandTheme.sanitizeOemLabel(etOem.getText().toString());
            cfg.accentColor = BrandTheme.parseHexColor(etHex.getText().toString(), draftAccent[0]);
            cfg.bootMediaMode = BrandTheme.normalizeBootMediaMode(draftMode[0]);
            cfg.bootMediaScale = BrandTheme.normalizeBootMediaScale(draftScale[0]);
            cfg.bootMediaMinHoldMs = BrandTheme.clampHoldMs(draftHoldMs[0]);
            cfg.bootMediaAudio = cbBootAudio.isChecked();
            cfg.save(this);
            HudOverlayService.reload(this);
            buildUi();
        };

        // Preview & Reset row
        LinearLayout utilRow = new LinearLayout(this);
        utilRow.setOrientation(LinearLayout.HORIZONTAL);
        TextView previewBtn = makeDialogPill("▶ Preview Startup Media", 0xFF2563EB, 0xFF60A5FA, Color.WHITE, v -> {
            applyDraftToConfig.run();
            if (BrandTheme.MODE_OFF.equals(cfg.bootMediaMode)) {
                Toast.makeText(this, "Startup media is set to Off — pick Branded Splash or Custom File to preview", Toast.LENGTH_SHORT).show();
                return;
            }
            HudOverlayService.previewBootMedia(this);
        });
        TextView resetBtn = makeDialogPill("↺ Reset Defaults", 0xFF334155, 0xFF64748B, Color.WHITE, v -> {
            etBrand.setText(BrandTheme.DEFAULT_BRAND_NAME);
            etSubtitle.setText(BrandTheme.DEFAULT_VEHICLE_SUBTITLE);
            etOem.setText(BrandTheme.DEFAULT_OEM_BUTTON_LABEL);
            draftAccent[0] = BrandTheme.DEFAULT_ACCENT_COLOR;
            etHex.setText(BrandTheme.formatHexColor(draftAccent[0]));
            draftMode[0] = BrandTheme.MODE_SPLASH;
            draftScale[0] = BrandTheme.SCALE_CROP;
            draftHoldMs[0] = BrandTheme.DEFAULT_HOLD_MS;
            cbBootAudio.setChecked(true);
            refreshMediaUi.run();
        });
        utilRow.addView(previewBtn, weightLp(1.3f, 0, px(6)));
        utilRow.addView(resetBtn, weightLp(0.9f, 0, 0));
        box.addView(utilRow, marginLp(0, px(8), 0, px(4)));

        refreshMediaUi.run();
        sv.addView(box);

        AlertDialog dlg = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Vehicle Branding & Startup Media")
                .setView(sv)
                .setPositiveButton("Save & Apply", (d, w) -> {
                    applyDraftToConfig.run();
                    Toast.makeText(this, "Branding applied: " + cfg.getBrandName(), Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("Cancel", null)
                .create();
        dlg.setOnDismissListener(d -> onBootMediaUpdatedUi = null);
        dlg.show();
    }

    private void launchSystemMediaPicker() {
        try {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"video/*", "image/*"});
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivityForResult(intent, REQ_PICK_BOOT_MEDIA);
        } catch (Exception e) {
            Toast.makeText(this, "System picker unavailable — opening /sdcard media browser", Toast.LENGTH_SHORT).show();
            showLocalMediaBrowserDialog(onBootMediaUpdatedUi);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_PICK_BOOT_MEDIA && resultCode == RESULT_OK && data != null && data.getData() != null) {
            final Uri uri = data.getData();
            Toast.makeText(this, "Importing startup media...", Toast.LENGTH_SHORT).show();
            new Thread(() -> {
                StartupMediaManager.ImportResult res = StartupMediaManager.importFromUri(this, uri);
                runOnUiThread(() -> applyImportResult(res, onBootMediaUpdatedUi));
            }, "ImportStartupMedia").start();
        }
    }

    private void showLocalMediaBrowserDialog(Runnable onSelected) {
        Toast.makeText(this, "Scanning /sdcard for videos, GIFs & images...", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            List<StartupMediaManager.LocalMediaItem> items = StartupMediaManager.scanLocalMediaFiles();
            runOnUiThread(() -> {
                if (items.isEmpty()) {
                    new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                            .setTitle("No Media Found on /sdcard")
                            .setMessage("Drop any .mp4, .webm, .mkv, .gif, .webp, .png, or .jpg into /sdcard/BootMedia, /sdcard/Download, /sdcard/Movies, or /sdcard/Pictures, then try again.")
                            .setPositiveButton("OK", null)
                            .show();
                    return;
                }
                String[] labels = new String[items.size()];
                for (int i = 0; i < items.size(); i++) {
                    StartupMediaManager.LocalMediaItem it = items.get(i);
                    String tag = BrandTheme.KIND_IMAGE.equals(it.kind) ? "[IMG]" : "[VID]";
                    labels[i] = tag + "  " + it.displayName + "  (" + BrandTheme.formatByteSize(it.sizeBytes) + " • " + it.folderLabel + ")";
                }
                new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                        .setTitle("Select Startup Media (" + items.size() + " found)")
                        .setItems(labels, (d, which) -> {
                            final File chosen = items.get(which).file;
                            Toast.makeText(this, "Importing " + chosen.getName() + "...", Toast.LENGTH_SHORT).show();
                            new Thread(() -> {
                                StartupMediaManager.ImportResult res = StartupMediaManager.importFromFile(this, chosen);
                                runOnUiThread(() -> applyImportResult(res, onSelected));
                            }, "ImportLocalStartupMedia").start();
                        })
                        .setNegativeButton("Cancel", null)
                        .show();
            });
        }, "ScanLocalMedia").start();
    }

    private void applyImportResult(StartupMediaManager.ImportResult res, Runnable onUiRefresh) {
        if (res == null || !res.ok || res.file == null) {
            Toast.makeText(this, "Media import failed: " + (res != null ? res.error : "unknown error"), Toast.LENGTH_LONG).show();
            return;
        }
        cfg.bootMediaMode = BrandTheme.MODE_CUSTOM;
        cfg.bootMediaPath = res.file.getAbsolutePath();
        cfg.bootMediaDisplayName = res.displayName;
        cfg.bootMediaKind = res.kind;
        cfg.save(this);
        HudOverlayService.reload(this);
        if (onUiRefresh != null) onUiRefresh.run();
        Toast.makeText(this, "Startup media set: " + res.displayName + " (" + BrandTheme.formatByteSize(res.sizeBytes) + ")", Toast.LENGTH_SHORT).show();
    }

    private TextView makeSectionHdr(String text, int color) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(color);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(0, px(4), 0, px(4));
        return tv;
    }

    private EditText makeDialogInput(String hint, String initial) {
        EditText et = new EditText(this);
        et.setHint(hint);
        et.setHintTextColor(0xFF64748B);
        et.setText(initial == null ? "" : initial);
        et.setTextColor(Color.WHITE);
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        et.setSingleLine(true);
        et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        et.setPadding(px(12), px(9), px(12), px(9));
        et.setBackground(cardBg(0xFF151E2E, 0xFF475569, 8));
        return et;
    }

    private TextView makeDialogPill(String text, int bg, int stroke, int fg, View.OnClickListener click) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(fg);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setMaxLines(1);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setPadding(px(10), px(8), px(10), px(8));
        tv.setBackground(cardBg(bg, stroke, 8));
        tv.setOnClickListener(click);
        return tv;
    }

    private LinearLayout.LayoutParams marginLp(int l, int t, int r, int b) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(l, t, r, b);
        return lp;
    }

    private LinearLayout.LayoutParams weightLp(float weight, int l, int r) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, px(42), weight);
        lp.setMargins(l, 0, r, 0);
        return lp;
    }

    private static final int REQ_GPS_BT_PERMS = 4042;

    private void requestGpsAndBtPermissions() {
        List<String> missing = new ArrayList<>();
        String[] needed = new String[]{
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.ACCESS_FINE_LOCATION
        };
        for (String p : needed) {
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) {
                missing.add(p);
            }
        }
        if (missing.isEmpty()) {
            HudOverlayService.reload(this);
            HudOverlayService.openGpsSheet(this);
            return;
        }
        requestPermissions(missing.toArray(new String[0]), REQ_GPS_BT_PERMS);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_GPS_BT_PERMS) {
            HudOverlayService.reload(this);
            HudOverlayService.openGpsSheet(this);
        }
    }

    private CheckBox makeCheck(String text, boolean checked) {
        CheckBox cb = new CheckBox(this);
        cb.setText(text);
        cb.setTextColor(Color.WHITE);
        cb.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
        cb.setTypeface(Typeface.DEFAULT_BOLD);
        cb.setPadding(px(4), px(6), px(4), px(6));
        cb.setChecked(checked);
        return cb;
    }
}
