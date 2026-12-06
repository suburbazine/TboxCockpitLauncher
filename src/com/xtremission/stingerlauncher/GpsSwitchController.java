package com.xtremission.stingerlauncher;

import java.util.ArrayDeque;

/**
 * Pure, deterministic state machine governing seamless auto-switching between
 * RaceBox Bluetooth GNSS and Android System GPS, plus the 4-state GPS health dot
 * and native RaceBox update-rate synchronization.
 *
 * No Android framework imports so every edge case can be exhaustively unit tested on JVM.
 */
public final class GpsSwitchController {

    public enum BtLinkState {
        OFF,
        SCANNING,
        CONNECTING,
        CONNECTED
    }

    public enum ActiveSource {
        SYSTEM_GPS,
        RACEBOX_BT
    }

    /**
     * 4-state health model for the status-bar dot next to Wi-Fi:
     *   BT_LOCKED  -> Cyan/Blue (#00D4FF): RaceBox BT GPS actively injecting solid 3D fix
     *   SYS_LOCKED -> Green     (#22C55E): Android System GPS active with solid fix
     *   DEGRADED   -> Amber     (#F59E0B): Acquiring fix, weak accuracy, or brief transition
     *   NO_FIX     -> Red       (#EF4444): Neither source has a usable fix
     */
    public enum HealthState {
        BT_LOCKED,
        SYS_LOCKED,
        DEGRADED,
        NO_FIX
    }

    public static final class Transition {
        public final boolean activateMockProvider;
        public final boolean removeMockProvider;
        public final boolean shouldInjectFix;
        public final ActiveSource activeSource;
        public final HealthState health;

        Transition(boolean activateMockProvider, boolean removeMockProvider,
                   boolean shouldInjectFix, ActiveSource activeSource, HealthState health) {
            this.activateMockProvider = activateMockProvider;
            this.removeMockProvider = removeMockProvider;
            this.shouldInjectFix = shouldInjectFix;
            this.activeSource = activeSource;
            this.health = health;
        }
    }

    // Promotion / demotion hysteresis constants (tuned for automotive driving)
    public static final int PROMOTE_MIN_CONSECUTIVE_FIXES = 3;
    public static final long PROMOTE_MIN_SPAN_MS = 300L;
    public static final long DEMOTE_COOLDOWN_MS = 1500L;
    public static final long BT_STALE_FALLBACK_MS = 2500L;
    public static final double BT_PROMOTE_MAX_HACC_M = 25.0;
    public static final double BT_HEALTHY_MAX_HACC_M = 15.0;
    public static final double BT_USABLE_MAX_HACC_M = 50.0;

    public static final long SYS_FRESH_MS = 6000L;
    public static final long SYS_DEGRADED_STALE_MS = 15000L;
    public static final double SYS_HEALTHY_MAX_HACC_M = 25.0;
    public static final long GNSS_SEARCH_FRESH_MS = 10000L;

    private static final long RATE_WINDOW_MS = 2000L;

    private boolean bridgeEnabled = true;
    private boolean mockPermitted = true;
    private boolean locationEnabled = true;
    /** 0 = Sync 1:1 to RaceBox native rate (up to 25 Hz); 1..25 = capped max Hz. */
    private int injectMaxHz = 0;

    private BtLinkState btState = BtLinkState.OFF;
    private ActiveSource activeSource = ActiveSource.SYSTEM_GPS;
    private HealthState health = HealthState.NO_FIX;

    // RaceBox telemetry tracking
    private long lastBtAnyPacketMs = Long.MIN_VALUE;
    private long lastBtGoodFixMs = Long.MIN_VALUE;
    private long btGoodStreakStartMs = Long.MIN_VALUE;
    private int btGoodStreakCount = 0;
    private double lastBtHAcc = Double.NaN;
    private int lastBtSats = 0;
    private int lastBtFixStatus = 0;
    private boolean lastBtFixOk = false;

    private long lastDemoteMs = Long.MIN_VALUE;
    private long lastInjectMs = Long.MIN_VALUE;
    private long lastInjectedElapsedNanos = Long.MIN_VALUE;

    // System GPS telemetry tracking
    private long lastSysFixMs = Long.MIN_VALUE;
    private double lastSysHAcc = Double.NaN;
    private int lastSysSats = 0;
    private long lastGnssStatusMs = Long.MIN_VALUE;
    private int gnssVisibleSats = 0;
    private int gnssUsedSats = 0;

    // Rolling rate trackers (ms timestamps)
    private final ArrayDeque<Long> btPacketTimesMs = new ArrayDeque<>();
    private final ArrayDeque<Long> injectTimesMs = new ArrayDeque<>();
    private final ArrayDeque<Long> sysFixTimesMs = new ArrayDeque<>();

    public synchronized Transition setBridgeEnabled(boolean enabled, long nowMs) {
        this.bridgeEnabled = enabled;
        boolean removeMock = false;
        if (!enabled) {
            resetBtStreak();
            if (activeSource == ActiveSource.RACEBOX_BT) {
                activeSource = ActiveSource.SYSTEM_GPS;
                removeMock = true;
            }
        }
        health = evaluateHealth(nowMs);
        return new Transition(false, removeMock, false, activeSource, health);
    }

    public synchronized boolean isBridgeEnabled() {
        return bridgeEnabled;
    }

    public synchronized void setMockPermitted(boolean permitted) {
        this.mockPermitted = permitted;
    }

    public synchronized boolean isMockPermitted() {
        return mockPermitted;
    }

    public synchronized void setLocationEnabled(boolean enabled) {
        this.locationEnabled = enabled;
    }

    /** 0 = sync 1:1 with RaceBox rate (up to 25 Hz); >0 = cap at N Hz. */
    public synchronized void setInjectMaxHz(int maxHz) {
        this.injectMaxHz = (maxHz <= 0) ? 0 : Math.min(25, maxHz);
    }

    public synchronized int getInjectMaxHz() {
        return injectMaxHz;
    }

    public synchronized ActiveSource getActiveSource() {
        return activeSource;
    }

    public synchronized HealthState getHealth() {
        return health;
    }

    public synchronized BtLinkState getBtState() {
        return btState;
    }

    public synchronized int getActiveSatellites() {
        return (activeSource == ActiveSource.RACEBOX_BT)
                ? lastBtSats
                : Math.max(lastSysSats, gnssUsedSats);
    }

    public synchronized double getActiveHAcc() {
        return (activeSource == ActiveSource.RACEBOX_BT) ? lastBtHAcc : lastSysHAcc;
    }

    public synchronized double getBtPacketHz(long nowMs) {
        return computeRateHz(btPacketTimesMs, nowMs);
    }

    public synchronized double getInjectHz(long nowMs) {
        return computeRateHz(injectTimesMs, nowMs);
    }

    public synchronized double getSystemFixHz(long nowMs) {
        return computeRateHz(sysFixTimesMs, nowMs);
    }

    public synchronized Transition onBtStateChanged(BtLinkState newState, long nowMs) {
        this.btState = newState;
        boolean removeMock = false;
        if (newState != BtLinkState.CONNECTED) {
            resetBtStreak();
            lastBtFixOk = false;
            btPacketTimesMs.clear();
            injectTimesMs.clear();
            if (activeSource == ActiveSource.RACEBOX_BT) {
                activeSource = ActiveSource.SYSTEM_GPS;
                removeMock = true;
            }
        }
        health = evaluateHealth(nowMs);
        return new Transition(false, removeMock, false, activeSource, health);
    }

    /** Called if addTestProvider/setTestProviderLocation throws SecurityException. */
    public synchronized Transition onMockPermissionDenied(long nowMs) {
        mockPermitted = false;
        boolean removeMock = false;
        if (activeSource == ActiveSource.RACEBOX_BT) {
            activeSource = ActiveSource.SYSTEM_GPS;
            removeMock = true;
        }
        health = evaluateHealth(nowMs);
        return new Transition(false, removeMock, false, activeSource, health);
    }

    /** Called on every parsed RaceBox 0xFF 0x01 packet. */
    public synchronized Transition onRaceBoxPacket(
            long nowMs, boolean fixOk, int fixStatus, int satellites, double hAccMeters) {
        lastBtAnyPacketMs = nowMs;
        lastBtFixOk = fixOk;
        lastBtFixStatus = fixStatus;
        lastBtSats = satellites;
        lastBtHAcc = hAccMeters;
        recordRateSample(btPacketTimesMs, nowMs);

        boolean activateMock = false;
        boolean removeMock = false;
        boolean shouldInject = false;

        boolean usableForPromote = fixOk && Double.isFinite(hAccMeters) && hAccMeters > 0.0 && hAccMeters <= BT_PROMOTE_MAX_HACC_M;
        boolean usableWhileActive = fixOk && Double.isFinite(hAccMeters) && hAccMeters > 0.0 && hAccMeters <= BT_USABLE_MAX_HACC_M;

        if (usableForPromote) {
            if (btGoodStreakCount == 0) {
                btGoodStreakStartMs = nowMs;
            }
            btGoodStreakCount++;
            lastBtGoodFixMs = nowMs;
        } else if (usableWhileActive && activeSource == ActiveSource.RACEBOX_BT) {
            // Keep active during moderate hAcc degradation (25..50m) without instantly tearing down
            lastBtGoodFixMs = nowMs;
        } else {
            resetBtStreak();
        }

        if (!bridgeEnabled || !mockPermitted || btState != BtLinkState.CONNECTED) {
            if (activeSource == ActiveSource.RACEBOX_BT) {
                activeSource = ActiveSource.SYSTEM_GPS;
                removeMock = true;
            }
            health = evaluateHealth(nowMs);
            return new Transition(false, removeMock, false, activeSource, health);
        }

        if (activeSource == ActiveSource.SYSTEM_GPS) {
            boolean cooldownOk = (lastDemoteMs == Long.MIN_VALUE) || (nowMs - lastDemoteMs >= DEMOTE_COOLDOWN_MS);
            boolean streakReady = btGoodStreakCount >= PROMOTE_MIN_CONSECUTIVE_FIXES
                    && btGoodStreakStartMs != Long.MIN_VALUE
                    && (nowMs - btGoodStreakStartMs >= PROMOTE_MIN_SPAN_MS);
            if (cooldownOk && streakReady) {
                activeSource = ActiveSource.RACEBOX_BT;
                activateMock = true;
                lastInjectMs = Long.MIN_VALUE;
                lastInjectedElapsedNanos = Long.MIN_VALUE;
            }
        }

        if (activeSource == ActiveSource.RACEBOX_BT) {
            if (usableWhileActive) {
                if (canInjectNow(nowMs)) {
                    shouldInject = true;
                    lastInjectMs = nowMs;
                    recordRateSample(injectTimesMs, nowMs);
                }
            } else if (lastBtGoodFixMs != Long.MIN_VALUE && (nowMs - lastBtGoodFixMs > BT_STALE_FALLBACK_MS)) {
                // RaceBox lost 3D fix for >2.5s -> release mock provider seamlessly back to System GPS
                activeSource = ActiveSource.SYSTEM_GPS;
                lastDemoteMs = nowMs;
                removeMock = true;
                resetBtStreak();
            }
        }

        health = evaluateHealth(nowMs);
        return new Transition(activateMock, removeMock, shouldInject, activeSource, health);
    }

    /** Called when real Android System GPS delivers a non-mock fix. */
    public synchronized Transition onSystemGpsFix(long nowMs, double hAccMeters, int satellites) {
        lastSysFixMs = nowMs;
        lastSysHAcc = hAccMeters;
        if (satellites >= 0) {
            lastSysSats = satellites;
        }
        recordRateSample(sysFixTimesMs, nowMs);
        health = evaluateHealth(nowMs);
        return new Transition(false, false, false, activeSource, health);
    }

    /** Called when Android hardware GnssStatus updates. */
    public synchronized Transition onSystemGnssStatus(long nowMs, int usedSats, int visibleSats) {
        lastGnssStatusMs = nowMs;
        gnssUsedSats = Math.max(0, usedSats);
        gnssVisibleSats = Math.max(0, visibleSats);
        health = evaluateHealth(nowMs);
        return new Transition(false, false, false, activeSource, health);
    }

    /** Periodic watchdog tick (e.g. every 500ms) for stale-stream fallback & dot refresh. */
    public synchronized Transition tick(long nowMs) {
        boolean removeMock = false;
        if (activeSource == ActiveSource.RACEBOX_BT) {
            boolean disabled = !bridgeEnabled || !mockPermitted || btState != BtLinkState.CONNECTED;
            boolean pktStale = (lastBtAnyPacketMs == Long.MIN_VALUE) || (nowMs - lastBtAnyPacketMs > BT_STALE_FALLBACK_MS);
            boolean fixStale = (lastBtGoodFixMs == Long.MIN_VALUE) || (nowMs - lastBtGoodFixMs > BT_STALE_FALLBACK_MS);
            if (disabled || pktStale || fixStale) {
                activeSource = ActiveSource.SYSTEM_GPS;
                lastDemoteMs = nowMs;
                removeMock = true;
                resetBtStreak();
            }
        }
        health = evaluateHealth(nowMs);
        return new Transition(false, removeMock, false, activeSource, health);
    }

    /**
     * Computes a strictly monotonic, jitter-cleaned elapsedRealtimeNanos timestamp for Android
     * Location injection so 25 Hz updates are never dropped or reordered by LocationManagerService.
     */
    public synchronized long nextMonotonicElapsedNanos(double alignedLocalSec, long nowElapsedNanos) {
        long candidate = nowElapsedNanos;
        if (!Double.isNaN(alignedLocalSec) && Double.isFinite(alignedLocalSec)) {
            long aligned = Math.round(alignedLocalSec * 1e9);
            // Allow up to 500ms BLE latency back-dating, never future timestamps
            long minAllowed = nowElapsedNanos - 500_000_000L;
            if (aligned >= minAllowed && aligned <= nowElapsedNanos) {
                candidate = aligned;
            }
        }
        if (lastInjectedElapsedNanos != Long.MIN_VALUE && candidate <= lastInjectedElapsedNanos) {
            candidate = Math.min(nowElapsedNanos, lastInjectedElapsedNanos + 1_000_000L);
            if (candidate <= lastInjectedElapsedNanos) {
                candidate = lastInjectedElapsedNanos + 1L;
            }
        }
        lastInjectedElapsedNanos = candidate;
        return candidate;
    }

    public synchronized boolean isBtStreamStalled(long nowMs, long stallThresholdMs) {
        if (btState != BtLinkState.CONNECTED) return false;
        return lastBtAnyPacketMs != Long.MIN_VALUE && (nowMs - lastBtAnyPacketMs > stallThresholdMs);
    }

    private boolean canInjectNow(long nowMs) {
        // 0 = Native RaceBox sync: inject EVERY valid fix 1:1 with RaceBox!
        if (injectMaxHz <= 0) return true;
        if (lastInjectMs == Long.MIN_VALUE) return true;
        // Use 90% of nominal period so jitter doesn't skip every other packet
        long minIntervalMs = Math.max(1L, Math.round((1000.0 / injectMaxHz) * 0.90));
        return (nowMs - lastInjectMs) >= minIntervalMs;
    }

    private void resetBtStreak() {
        btGoodStreakCount = 0;
        btGoodStreakStartMs = Long.MIN_VALUE;
    }

    private HealthState evaluateHealth(long nowMs) {
        if (!locationEnabled) return HealthState.NO_FIX;

        if (activeSource == ActiveSource.RACEBOX_BT) {
            long fixAge = (lastBtGoodFixMs == Long.MIN_VALUE) ? Long.MAX_VALUE : (nowMs - lastBtGoodFixMs);
            if (lastBtFixOk && fixAge <= 1500L && Double.isFinite(lastBtHAcc) && lastBtHAcc <= BT_HEALTHY_MAX_HACC_M) {
                return HealthState.BT_LOCKED;
            }
            if (fixAge <= BT_STALE_FALLBACK_MS) {
                return HealthState.DEGRADED;
            }
            return HealthState.NO_FIX;
        }

        // Active source is SYSTEM_GPS
        long sysAge = (lastSysFixMs == Long.MIN_VALUE) ? Long.MAX_VALUE : (nowMs - lastSysFixMs);
        if (sysAge <= SYS_FRESH_MS) {
            if (Double.isFinite(lastSysHAcc) && lastSysHAcc <= SYS_HEALTHY_MAX_HACC_M) {
                return HealthState.SYS_LOCKED;
            }
            return HealthState.DEGRADED;
        }
        if (sysAge <= SYS_DEGRADED_STALE_MS) {
            return HealthState.DEGRADED;
        }

        // Neither source has a fresh fix yet: show DEGRADED (Amber) while actively acquiring,
        // otherwise NO_FIX (Red).
        boolean btAcquiring = bridgeEnabled && btState == BtLinkState.CONNECTED
                && lastBtAnyPacketMs != Long.MIN_VALUE
                && (nowMs - lastBtAnyPacketMs <= 3000L)
                && (lastBtFixStatus > 0 || lastBtSats > 0);
        boolean sysSearching = (lastGnssStatusMs != Long.MIN_VALUE)
                && (nowMs - lastGnssStatusMs <= GNSS_SEARCH_FRESH_MS)
                && (gnssVisibleSats > 0);
        if (btAcquiring || sysSearching) {
            return HealthState.DEGRADED;
        }
        return HealthState.NO_FIX;
    }

    private static void recordRateSample(ArrayDeque<Long> q, long nowMs) {
        q.addLast(nowMs);
        pruneRateQueue(q, nowMs);
    }

    private static void pruneRateQueue(ArrayDeque<Long> q, long nowMs) {
        long cutoff = nowMs - RATE_WINDOW_MS;
        while (!q.isEmpty() && q.peekFirst() < cutoff) {
            q.removeFirst();
        }
    }

    private static double computeRateHz(ArrayDeque<Long> q, long nowMs) {
        pruneRateQueue(q, nowMs);
        int count = q.size();
        if (count < 2) return 0.0;
        long span = nowMs - q.peekFirst();
        if (span < 250L) return count / (RATE_WINDOW_MS / 1000.0);
        double secs = Math.min(RATE_WINDOW_MS, Math.max(span, 250L)) / 1000.0;
        return (count - 1) / secs;
    }
}
