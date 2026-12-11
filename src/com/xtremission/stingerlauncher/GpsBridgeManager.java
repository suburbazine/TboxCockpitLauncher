package com.xtremission.stingerlauncher;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.AppOpsManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.location.GnssStatus;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.location.provider.ProviderProperties;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.Log;

import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Coordinates the RaceBox BLE link, Android System GPS monitoring, and seamless
 * LocationManager mock-provider takeover/handback at native RaceBox update rate (up to 25 Hz).
 *
 * All LocationManager Binder IPCs run on a dedicated background HandlerThread so 25 Hz
 * injection never blocks the UI thread or drops BLE packets.
 */
public final class GpsBridgeManager {
    private static final String TAG = "StingerGps";

    private static final long TICK_INTERVAL_MS = 500L;
    private static final long MOCK_RETRY_COOLDOWN_MS = 10_000L;
    private static final double MIN_MOVING_SPEED_MPS = 0.5;

    public static final class Snapshot {
        public final GpsSwitchController.ActiveSource activeSource;
        public final GpsSwitchController.HealthState health;
        public final GpsSwitchController.BtLinkState btState;
        public final boolean bridgeEnabled;
        public final boolean btPermitted;
        public final boolean locationPermitted;
        public final boolean mockPermitted;
        public final boolean bluetoothOn;
        public final int satellites;
        public final double hAccMeters;
        public final double speedMps;
        public final double btRxHz;
        public final double injectHz;
        public final double sysRxHz;
        public final int configuredMaxHz;
        public final int batteryPct;
        public final boolean charging;
        public final double inputVolts;
        public final String deviceLabel;
        public final String deviceAddress;
        public final String lastError;
        public final List<RaceBoxBleClient.FoundDevice> foundDevices;

        Snapshot(
                GpsSwitchController.ActiveSource activeSource,
                GpsSwitchController.HealthState health,
                GpsSwitchController.BtLinkState btState,
                boolean bridgeEnabled,
                boolean btPermitted,
                boolean locationPermitted,
                boolean mockPermitted,
                boolean bluetoothOn,
                int satellites,
                double hAccMeters,
                double speedMps,
                double btRxHz,
                double injectHz,
                double sysRxHz,
                int configuredMaxHz,
                int batteryPct,
                boolean charging,
                double inputVolts,
                String deviceLabel,
                String deviceAddress,
                String lastError,
                List<RaceBoxBleClient.FoundDevice> foundDevices
        ) {
            this.activeSource = activeSource;
            this.health = health;
            this.btState = btState;
            this.bridgeEnabled = bridgeEnabled;
            this.btPermitted = btPermitted;
            this.locationPermitted = locationPermitted;
            this.mockPermitted = mockPermitted;
            this.bluetoothOn = bluetoothOn;
            this.satellites = satellites;
            this.hAccMeters = hAccMeters;
            this.speedMps = speedMps;
            this.btRxHz = btRxHz;
            this.injectHz = injectHz;
            this.sysRxHz = sysRxHz;
            this.configuredMaxHz = configuredMaxHz;
            this.batteryPct = batteryPct;
            this.charging = charging;
            this.inputVolts = inputVolts;
            this.deviceLabel = deviceLabel;
            this.deviceAddress = deviceAddress;
            this.lastError = lastError;
            this.foundDevices = foundDevices;
        }
    }

    public interface Listener {
        void onGpsSnapshotChanged(Snapshot snapshot);
    }

    private final Context appCtx;
    private final Listener listener;
    private final LocationManager lm;
    private final GpsSwitchController controller = new GpsSwitchController();
    private final RaceBoxProtocol.ClockAlign clockAlign = new RaceBoxProtocol.ClockAlign(250);
    private final RaceBoxBleClient ble;
    private final HandlerThread workerThread;
    private final Handler worker;

    private boolean running = false;
    private boolean gpsMockRegistered = false;
    private boolean fusedMockRegistered = false;
    private boolean mockFusedEnabled = true;
    private boolean sysGpsListening = false;
    private boolean gnssCallbackRegistered = false;
    private long lastMockRetryMs = 0L;

    // Bearing smoothing while stopped at traffic lights
    private float lastMovingBearing = Float.NaN;
    private volatile double lastSpeedMps = 0.0;
    private volatile int lastBatteryPct = -1;
    private volatile boolean lastCharging = false;
    private volatile double lastInputVolts = Double.NaN;
    private volatile String bridgeError = "";

    private GpsSwitchController.HealthState lastEmittedHealth = null;
    private GpsSwitchController.ActiveSource lastEmittedSource = null;
    private GpsSwitchController.BtLinkState lastEmittedBtState = null;
    private boolean lastEmittedMockPermitted = true;
    private volatile boolean detailedTelemetryActive = false;

    private final Runnable tickTask = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            long nowMs = SystemClock.elapsedRealtime();
            refreshSystemFlags(nowMs);
            GpsSwitchController.Transition tr = controller.tick(nowMs);
            applyTransition(tr);
            publishSnapshotIfNeeded(detailedTelemetryActive);
            worker.postDelayed(this, TICK_INTERVAL_MS);
        }
    };

    private final LocationListener sysLocationListener = new LocationListener() {
        @Override
        public void onLocationChanged(Location location) {
            if (location == null || location.isMock()) return;
            long nowMs = SystemClock.elapsedRealtime();
            double hAcc = location.hasAccuracy() ? location.getAccuracy() : 100.0;
            int sats = -1;
            Bundle ex = location.getExtras();
            if (ex != null && ex.containsKey("satellites")) {
                sats = ex.getInt("satellites", -1);
            }
            if (controller.getActiveSource() == GpsSwitchController.ActiveSource.SYSTEM_GPS) {
                lastSpeedMps = location.hasSpeed() ? location.getSpeed() : 0.0;
            }
            GpsSwitchController.Transition tr = controller.onSystemGpsFix(nowMs, hAcc, sats);
            applyTransition(tr);
            publishSnapshotIfNeeded(false);
        }

        @Override
        public void onProviderDisabled(String provider) {
            if (LocationManager.GPS_PROVIDER.equals(provider)) {
                controller.setLocationEnabled(isLocationEnabledSafe());
                publishSnapshotIfNeeded(true);
            }
        }

        @Override
        public void onProviderEnabled(String provider) {
            if (LocationManager.GPS_PROVIDER.equals(provider)) {
                controller.setLocationEnabled(isLocationEnabledSafe());
                publishSnapshotIfNeeded(true);
            }
        }
    };

    private final GnssStatus.Callback gnssCallback = new GnssStatus.Callback() {
        @Override
        public void onSatelliteStatusChanged(GnssStatus status) {
            if (status == null) return;
            int total = status.getSatelliteCount();
            int used = 0;
            for (int i = 0; i < total; i++) {
                if (status.usedInFix(i)) used++;
            }
            long nowMs = SystemClock.elapsedRealtime();
            GpsSwitchController.Transition tr = controller.onSystemGnssStatus(nowMs, used, total);
            applyTransition(tr);
            publishSnapshotIfNeeded(false);
        }
    };

    private final RaceBoxBleClient.Listener bleListener = new RaceBoxBleClient.Listener() {
        @Override
        public void onData(RaceBoxProtocol.Data data, long arrivalElapsedNanos) {
            worker.post(() -> handleRaceBoxData(data, arrivalElapsedNanos));
        }

        @Override
        public void onStateChanged(GpsSwitchController.BtLinkState state) {
            worker.post(() -> {
                long nowMs = SystemClock.elapsedRealtime();
                if (state != GpsSwitchController.BtLinkState.CONNECTED) {
                    clockAlign.reset();
                    lastBatteryPct = -1;
                    lastCharging = false;
                    lastInputVolts = Double.NaN;
                }
                GpsSwitchController.Transition tr = controller.onBtStateChanged(state, nowMs);
                applyTransition(tr);
                publishSnapshotIfNeeded(true);
            });
        }

        @Override
        public void onScanResults(List<RaceBoxBleClient.FoundDevice> found) {
            worker.post(() -> publishSnapshotIfNeeded(true));
        }
    };

    public GpsBridgeManager(Context context, Listener listener) {
        this.appCtx = context.getApplicationContext();
        this.listener = listener;
        this.lm = (LocationManager) appCtx.getSystemService(Context.LOCATION_SERVICE);
        this.workerThread = new HandlerThread("StingerGpsBridge");
        this.workerThread.start();
        this.worker = new Handler(workerThread.getLooper());
        this.ble = new RaceBoxBleClient(appCtx, bleListener);
    }

    public void setDetailedTelemetryActive(boolean active) {
        this.detailedTelemetryActive = active;
        if (active) {
            worker.post(() -> publishSnapshotIfNeeded(true));
        }
    }

    public void start(ConfigStore cfg) {
        final boolean enabled = (cfg == null) || cfg.gpsBridgeEnabled;
        final String addr = (cfg != null && cfg.raceBoxAddress != null) ? cfg.raceBoxAddress : "";
        final boolean autoAny = (cfg == null) || cfg.gpsAutoConnectAny;
        final int maxHz = (cfg != null) ? cfg.gpsInjectHz : 0;
        final boolean mockFused = (cfg == null) || cfg.gpsMockFused;

        worker.post(() -> {
            running = true;
            mockFusedEnabled = mockFused;
            long nowMs = SystemClock.elapsedRealtime();
            controller.setInjectMaxHz(maxHz);
            controller.setLocationEnabled(isLocationEnabledSafe());
            controller.setMockPermitted(checkMockLocationAppOp());
            GpsSwitchController.Transition tr = controller.setBridgeEnabled(enabled, nowMs);
            applyTransition(tr);

            // Always monitor real System GPS while on SYSTEM_GPS so status dot stays live
            if (controller.getActiveSource() == GpsSwitchController.ActiveSource.SYSTEM_GPS) {
                startSystemGpsMonitoring();
            }

            if (enabled) {
                ble.start(addr, autoAny);
            } else {
                ble.stop();
            }

            worker.removeCallbacks(tickTask);
            worker.postDelayed(tickTask, TICK_INTERVAL_MS);
            publishSnapshotIfNeeded(true);
            Log.i(TAG, "GpsBridgeManager started (enabled=" + enabled + ", maxHz="
                    + (maxHz <= 0 ? "SYNC_NATIVE" : (maxHz + "Hz"))
                    + ", mockFused=" + mockFused + ", mockAppOp=" + controller.isMockPermitted() + ")");
        });
    }

    public void applyConfig(ConfigStore cfg) {
        if (cfg == null) return;
        final boolean enabled = cfg.gpsBridgeEnabled;
        final String addr = (cfg.raceBoxAddress != null) ? cfg.raceBoxAddress : "";
        final boolean autoAny = cfg.gpsAutoConnectAny;
        final int maxHz = cfg.gpsInjectHz;
        final boolean mockFused = cfg.gpsMockFused;

        worker.post(() -> {
            mockFusedEnabled = mockFused;
            if (!mockFusedEnabled && fusedMockRegistered && lm != null) {
                try { lm.setTestProviderEnabled(LocationManager.FUSED_PROVIDER, false); } catch (Exception ignored) {}
                try { lm.removeTestProvider(LocationManager.FUSED_PROVIDER); } catch (Exception ignored) {}
                fusedMockRegistered = false;
            } else if (mockFusedEnabled && gpsMockRegistered && !fusedMockRegistered) {
                activateMockProviders();
            }
            controller.setInjectMaxHz(maxHz);
            long nowMs = SystemClock.elapsedRealtime();
            if (enabled) {
                controller.setMockPermitted(checkMockLocationAppOp());
                GpsSwitchController.Transition tr = controller.setBridgeEnabled(true, nowMs);
                applyTransition(tr);
                ble.start(addr, autoAny);
                ble.configure(addr, autoAny);
            } else {
                GpsSwitchController.Transition tr = controller.setBridgeEnabled(false, nowMs);
                applyTransition(tr);
                ble.stop();
                startSystemGpsMonitoring();
            }
            publishSnapshotIfNeeded(true);
        });
    }

    public void pauseBridge() {
        worker.post(() -> {
            long nowMs = SystemClock.elapsedRealtime();
            GpsSwitchController.Transition tr = controller.setBridgeEnabled(false, nowMs);
            applyTransition(tr);
            ble.stop();
            startSystemGpsMonitoring();
            publishSnapshotIfNeeded(true);
            Log.i(TAG, "RaceBox GPS Bridge paused (BLE released; System GPS active)");
        });
    }

    public void resumeBridge(ConfigStore cfg) {
        applyConfig(cfg);
    }

    public void startManualScan(long durationMs) {
        ble.startManualScan(durationMs);
    }

    public void connectToDevice(String address, String name) {
        worker.post(() -> {
            long nowMs = SystemClock.elapsedRealtime();
            controller.setMockPermitted(checkMockLocationAppOp());
            GpsSwitchController.Transition tr = controller.setBridgeEnabled(true, nowMs);
            applyTransition(tr);
            ble.connectNow(address, name);
            publishSnapshotIfNeeded(true);
        });
    }

    public void retryMockPermission() {
        worker.post(() -> {
            boolean ok = checkMockLocationAppOp();
            controller.setMockPermitted(ok);
            if (ok) bridgeError = "";
            publishSnapshotIfNeeded(true);
        });
    }

    public void logStatus() {
        worker.post(() -> {
            Snapshot s = buildSnapshot();
            Log.i(TAG, String.format(Locale.US,
                    "STATUS source=%s health=%s bt=%s enabled=%b mockOk=%b btPerm=%b locPerm=%b "
                            + "sats=%d hAcc=%.2fm spd=%.2fm/s btRx=%.1fHz inject=%.1fHz sys=%.1fHz dev=%s err=%s",
                    s.activeSource, s.health, s.btState, s.bridgeEnabled, s.mockPermitted,
                    s.btPermitted, s.locationPermitted, s.satellites, s.hAccMeters, s.speedMps,
                    s.btRxHz, s.injectHz, s.sysRxHz, s.deviceLabel, s.lastError));
        });
    }

    public Snapshot getSnapshotSync() {
        return buildSnapshot();
    }

    public void shutdown() {
        worker.post(() -> {
            running = false;
            worker.removeCallbacks(tickTask);
            stopSystemGpsMonitoring();
            deactivateMockProviders();
            ble.shutdown();
            workerThread.quitSafely();
        });
    }

    private void handleRaceBoxData(RaceBoxProtocol.Data d, long arrivalElapsedNanos) {
        if (!running) return;
        long arrivalMs = arrivalElapsedNanos / 1_000_000L;
        double arrivalSec = arrivalElapsedNanos / 1e9;
        clockAlign.add(d.utc, arrivalSec);

        lastBatteryPct = d.battery;
        lastCharging = d.charging;
        lastInputVolts = d.inputVolts;

        GpsSwitchController.Transition tr = controller.onRaceBoxPacket(
                arrivalMs, d.fixOk, d.fixStatus, d.satellites, d.hAcc);
        applyTransition(tr);

        if (tr.shouldInjectFix && gpsMockRegistered) {
            lastSpeedMps = Math.max(0.0, d.speed);
            injectRaceBoxLocation(d, arrivalElapsedNanos);
        }

        publishSnapshotIfNeeded(false);
    }

    private void applyTransition(GpsSwitchController.Transition tr) {
        if (tr == null) return;
        if (tr.activateMockProvider) {
            // Stop our own System GPS listener FIRST so we never loop back our own 25 Hz mock fixes
            stopSystemGpsMonitoring();
            if (!activateMockProviders()) {
                long nowMs = SystemClock.elapsedRealtime();
                controller.onMockPermissionDenied(nowMs);
                startSystemGpsMonitoring();
            } else {
                Log.i(TAG, "Seamlessly switched Android GPS -> RaceBox BT ("
                        + ble.describeDevice() + ", rate="
                        + (controller.getInjectMaxHz() <= 0 ? "SYNC_NATIVE" : (controller.getInjectMaxHz() + "Hz")) + ")");
            }
        } else if (tr.removeMockProvider) {
            deactivateMockProviders();
            startSystemGpsMonitoring();
            Log.i(TAG, "Seamlessly switched Android GPS -> System GPS fallback");
        }
    }

    private boolean activateMockProviders() {
        if (lm == null) return false;
        ProviderProperties props = new ProviderProperties.Builder()
                .setHasNetworkRequirement(false)
                .setHasSatelliteRequirement(true)
                .setHasCellRequirement(false)
                .setHasMonetaryCost(false)
                .setHasAltitudeSupport(true)
                .setHasSpeedSupport(true)
                .setHasBearingSupport(true)
                .setPowerUsage(ProviderProperties.POWER_USAGE_LOW)
                .setAccuracy(ProviderProperties.ACCURACY_FINE)
                .build();

        try {
            if (!gpsMockRegistered) {
                try { lm.removeTestProvider(LocationManager.GPS_PROVIDER); } catch (Exception ignored) {}
                lm.addTestProvider(LocationManager.GPS_PROVIDER, props);
                lm.setTestProviderEnabled(LocationManager.GPS_PROVIDER, true);
                gpsMockRegistered = true;
            }
            bridgeError = "";
        } catch (SecurityException se) {
            bridgeError = "Grant Mock Location app op to Stinger HUD";
            Log.w(TAG, "addTestProvider(gps) SecurityException: " + se.getMessage());
            gpsMockRegistered = false;
            return false;
        } catch (Exception e) {
            bridgeError = "Mock GPS init failed: " + e.getMessage();
            Log.w(TAG, bridgeError);
            gpsMockRegistered = false;
            return false;
        }

        if (mockFusedEnabled && !fusedMockRegistered) {
            try {
                try { lm.removeTestProvider(LocationManager.FUSED_PROVIDER); } catch (Exception ignored) {}
                lm.addTestProvider(LocationManager.FUSED_PROVIDER, props);
                lm.setTestProviderEnabled(LocationManager.FUSED_PROVIDER, true);
                fusedMockRegistered = true;
            } catch (Exception e) {
                // Non-fatal: GPS_PROVIDER mock alone still drives system GPS and GMS Fused
                Log.w(TAG, "Optional FUSED_PROVIDER mock skipped: " + e.getMessage());
                fusedMockRegistered = false;
            }
        }
        return true;
    }

    private void deactivateMockProviders() {
        if (lm == null) {
            gpsMockRegistered = false;
            fusedMockRegistered = false;
            return;
        }
        if (fusedMockRegistered) {
            try { lm.setTestProviderEnabled(LocationManager.FUSED_PROVIDER, false); } catch (Exception ignored) {}
            try { lm.removeTestProvider(LocationManager.FUSED_PROVIDER); } catch (Exception ignored) {}
            fusedMockRegistered = false;
        }
        if (gpsMockRegistered) {
            try { lm.setTestProviderEnabled(LocationManager.GPS_PROVIDER, false); } catch (Exception ignored) {}
            try { lm.removeTestProvider(LocationManager.GPS_PROVIDER); } catch (Exception ignored) {}
            gpsMockRegistered = false;
        }
    }

    private void injectRaceBoxLocation(RaceBoxProtocol.Data d, long arrivalElapsedNanos) {
        if (lm == null || !gpsMockRegistered) return;

        long nowElapsedNanos = SystemClock.elapsedRealtimeNanos();
        double alignedSec = clockAlign.toLocal(d.utc);
        long locElapsedNanos = controller.nextMonotonicElapsedNanos(alignedSec, Math.max(nowElapsedNanos, arrivalElapsedNanos));
        long ageMs = Math.max(0L, (nowElapsedNanos - locElapsedNanos) / 1_000_000L);
        long wallTimeMs = System.currentTimeMillis() - ageMs;

        Location gpsLoc = buildLocation(LocationManager.GPS_PROVIDER, d, wallTimeMs, locElapsedNanos);
        try {
            lm.setTestProviderLocation(LocationManager.GPS_PROVIDER, gpsLoc);
        } catch (SecurityException se) {
            bridgeError = "Mock Location permission revoked";
            Log.w(TAG, "setTestProviderLocation(gps) SecurityException: " + se.getMessage());
            GpsSwitchController.Transition tr = controller.onMockPermissionDenied(SystemClock.elapsedRealtime());
            applyTransition(tr);
            return;
        } catch (IllegalArgumentException iae) {
            // Provider was externally cleared/removed -> re-register once on next fix
            Log.w(TAG, "GPS test provider disappeared (" + iae.getMessage() + "), re-registering");
            gpsMockRegistered = false;
            if (activateMockProviders()) {
                try { lm.setTestProviderLocation(LocationManager.GPS_PROVIDER, gpsLoc); } catch (Exception ignored) {}
            }
            return;
        } catch (Exception e) {
            Log.w(TAG, "setTestProviderLocation(gps) error: " + e.getMessage());
            return;
        }

        if (fusedMockRegistered) {
            Location fusedLoc = new Location(gpsLoc);
            fusedLoc.setProvider(LocationManager.FUSED_PROVIDER);
            try {
                lm.setTestProviderLocation(LocationManager.FUSED_PROVIDER, fusedLoc);
            } catch (Exception e) {
                Log.w(TAG, "FUSED_PROVIDER injection dropped: " + e.getMessage());
                fusedMockRegistered = false;
            }
        }
    }

    private Location buildLocation(String provider, RaceBoxProtocol.Data d, long wallTimeMs, long elapsedNanos) {
        Location loc = new Location(provider);
        loc.setTime(wallTimeMs);
        loc.setElapsedRealtimeNanos(elapsedNanos);
        loc.setLatitude(d.lat);
        loc.setLongitude(d.lon);
        loc.setAccuracy(Math.max(0.1f, (float) d.hAcc));

        // Android Location.setAltitude() expects WGS84 ellipsoid height; API 34+ also carries MSL
        loc.setAltitude(d.altWgs84);
        loc.setVerticalAccuracyMeters(Math.max(0.1f, (float) d.vAcc));
        loc.setMslAltitudeMeters(d.altMsl);
        loc.setMslAltitudeAccuracyMeters(Math.max(0.1f, (float) d.vAcc));

        float speed = Math.max(0f, (float) d.speed);
        loc.setSpeed(speed);
        loc.setSpeedAccuracyMetersPerSecond(Math.max(0.05f, (float) d.speedAcc));

        // Prevent map arrows spinning at red lights: update bearing while moving, hold last moving heading at rest
        float rawHeading = normalizeBearing((float) d.heading);
        if (speed >= MIN_MOVING_SPEED_MPS) {
            lastMovingBearing = rawHeading;
            loc.setBearing(rawHeading);
            float bAcc = clampFloat((float) d.headingAcc, 0.1f, 180f);
            loc.setBearingAccuracyDegrees(bAcc);
        } else if (!Float.isNaN(lastMovingBearing)) {
            loc.setBearing(lastMovingBearing);
            loc.setBearingAccuracyDegrees(180f);
        }

        Bundle extras = new Bundle();
        extras.putInt("satellites", d.satellites);
        extras.putFloat("pdop", (float) d.pdop);
        if (Double.isFinite(d.gX) && Double.isFinite(d.gY) && Double.isFinite(d.gZ)) {
            extras.putFloat("racebox_gx", (float) d.gX);
            extras.putFloat("racebox_gy", (float) d.gY);
            extras.putFloat("racebox_gz", (float) d.gZ);
            extras.putBoolean("racebox_imu", true);
        }
        loc.setExtras(extras);
        return loc;
    }

    private static float normalizeBearing(float deg) {
        if (!Float.isFinite(deg)) return 0f;
        float r = deg % 360f;
        if (r < 0f) r += 360f;
        return r;
    }

    private static float clampFloat(float v, float lo, float hi) {
        if (!Float.isFinite(v)) return hi;
        return Math.max(lo, Math.min(hi, v));
    }

    @SuppressLint("MissingPermission")
    private void startSystemGpsMonitoring() {
        if (lm == null || !hasLocationPermission()) return;
        if (!sysGpsListening) {
            try {
                // Seed immediately from recent real system fix if one already exists
                Location last = lm.getLastKnownLocation(LocationManager.GPS_PROVIDER);
                if (last != null && !last.isMock()) {
                    long ageMs = (SystemClock.elapsedRealtimeNanos() - last.getElapsedRealtimeNanos()) / 1_000_000L;
                    if (ageMs >= 0 && ageMs <= GpsSwitchController.SYS_FRESH_MS) {
                        double hAcc = last.hasAccuracy() ? last.getAccuracy() : 100.0;
                        controller.onSystemGpsFix(SystemClock.elapsedRealtime() - ageMs, hAcc, -1);
                    }
                }
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, sysLocationListener, workerThread.getLooper());
                sysGpsListening = true;
            } catch (Exception e) {
                Log.w(TAG, "System GPS monitor failed: " + e.getMessage());
            }
        }
        if (!gnssCallbackRegistered) {
            try {
                lm.registerGnssStatusCallback(gnssCallback, worker);
                gnssCallbackRegistered = true;
            } catch (Exception e) {
                Log.w(TAG, "GnssStatus callback failed: " + e.getMessage());
            }
        }
    }

    @SuppressLint("MissingPermission")
    private void stopSystemGpsMonitoring() {
        if (lm == null) return;
        if (sysGpsListening) {
            try { lm.removeUpdates(sysLocationListener); } catch (Exception ignored) {}
            sysGpsListening = false;
        }
        if (gnssCallbackRegistered) {
            try { lm.unregisterGnssStatusCallback(gnssCallback); } catch (Exception ignored) {}
            gnssCallbackRegistered = false;
        }
    }

    private void refreshSystemFlags(long nowMs) {
        controller.setLocationEnabled(isLocationEnabledSafe());
        if (!controller.isMockPermitted() && (nowMs - lastMockRetryMs) >= MOCK_RETRY_COOLDOWN_MS) {
            lastMockRetryMs = nowMs;
            boolean ok = checkMockLocationAppOp();
            if (ok) {
                controller.setMockPermitted(true);
                bridgeError = "";
                Log.i(TAG, "Mock Location app op is now granted -> RaceBox bridge ready");
            }
        }
        if (controller.getActiveSource() == GpsSwitchController.ActiveSource.SYSTEM_GPS
                && !sysGpsListening && hasLocationPermission()) {
            startSystemGpsMonitoring();
        }
    }

    private boolean hasLocationPermission() {
        return appCtx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean isLocationEnabledSafe() {
        try {
            return lm != null && lm.isLocationEnabled();
        } catch (Exception e) {
            return true;
        }
    }

    private boolean checkMockLocationAppOp() {
        try {
            AppOpsManager aom = (AppOpsManager) appCtx.getSystemService(Context.APP_OPS_SERVICE);
            if (aom == null) return false;
            int mode = aom.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_MOCK_LOCATION, Process.myUid(), appCtx.getPackageName());
            return mode == AppOpsManager.MODE_ALLOWED;
        } catch (Exception e) {
            return false;
        }
    }

    private void publishSnapshotIfNeeded(boolean force) {
        GpsSwitchController.HealthState h = controller.getHealth();
        GpsSwitchController.ActiveSource src = controller.getActiveSource();
        GpsSwitchController.BtLinkState bt = controller.getBtState();
        boolean mockOk = controller.isMockPermitted();

        boolean changed = force
                || h != lastEmittedHealth
                || src != lastEmittedSource
                || bt != lastEmittedBtState
                || mockOk != lastEmittedMockPermitted;
        if (!changed) return;

        lastEmittedHealth = h;
        lastEmittedSource = src;
        lastEmittedBtState = bt;
        lastEmittedMockPermitted = mockOk;

        if (listener != null) {
            listener.onGpsSnapshotChanged(buildSnapshot());
        }
    }

    private Snapshot buildSnapshot() {
        long nowMs = SystemClock.elapsedRealtime();
        String err = !TextUtils.isEmpty(bridgeError) ? bridgeError : ble.getLastError();
        List<RaceBoxBleClient.FoundDevice> found = ble.getFoundSnapshot();
        return new Snapshot(
                controller.getActiveSource(),
                controller.getHealth(),
                controller.getBtState(),
                controller.isBridgeEnabled(),
                ble.hasPermissions(),
                hasLocationPermission(),
                controller.isMockPermitted(),
                ble.isBluetoothEnabled(),
                controller.getActiveSatellites(),
                controller.getActiveHAcc(),
                lastSpeedMps,
                controller.getBtPacketHz(nowMs),
                controller.getInjectHz(nowMs),
                controller.getSystemFixHz(nowMs),
                controller.getInjectMaxHz(),
                lastBatteryPct,
                lastCharging,
                lastInputVolts,
                ble.describeDevice(),
                ble.getConnectedAddress(),
                err == null ? "" : err,
                found != null ? found : Collections.emptyList()
        );
    }
}
