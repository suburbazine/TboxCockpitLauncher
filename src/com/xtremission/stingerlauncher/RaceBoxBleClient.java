package com.xtremission.stingerlauncher;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothStatusCodes;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.Log;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Dedicated Android 14/15 BLE client for RaceBox Mini, Mini S, and Micro.
 *
 * Designed for non-intrusive automotive operation:
 * - Runs all GATT lifecycle & serialized operations on a dedicated background HandlerThread.
 * - Requests MTU 247 + CONNECTION_PRIORITY_HIGH (7.5-15ms interval) for full 25 Hz streaming.
 * - Uses gentle scan-then-connect when RaceBox is absent so it never spams failed connectGatt()
 *   calls into the Tbox Bluetooth stack (keeping CarPlay, phone HFP, and OBD/ECS interference-free).
 * - Automatically detects zombie/stalled GATT streams (>4s silence) and recovers cleanly.
 */
public final class RaceBoxBleClient {
    private static final String TAG = "StingerRaceBoxBle";

    private static final long AUTO_SCAN_WINDOW_MS = 4500L;
    private static final long AUTO_SCAN_PAUSE_MS = 10_000L;
    private static final long CONNECT_TIMEOUT_MS = 12_000L;
    private static final long QUICK_RETRY_DELAY_MS = 2500L;
    private static final long STALE_STREAM_TIMEOUT_MS = 4500L;
    private static final long WATCHDOG_PERIOD_MS = 2000L;

    private static final UUID UUID_UART_SERVICE = UUID.fromString(RaceBoxProtocol.UART_SERVICE);
    private static final UUID UUID_UART_TX = UUID.fromString(RaceBoxProtocol.UART_TX);
    private static final UUID UUID_CCCD = UUID.fromString(RaceBoxProtocol.CCCD);
    private static final UUID UUID_DEVICE_INFO = UUID.fromString(RaceBoxProtocol.DEVICE_INFO);
    private static final UUID UUID_MODEL = UUID.fromString(RaceBoxProtocol.MODEL);
    private static final UUID UUID_SERIAL = UUID.fromString(RaceBoxProtocol.SERIAL);
    private static final UUID UUID_FIRMWARE = UUID.fromString(RaceBoxProtocol.FIRMWARE);

    public static final class FoundDevice {
        public final String name;
        public final String address;
        public final int rssi;

        public FoundDevice(String name, String address, int rssi) {
            this.name = name;
            this.address = address;
            this.rssi = rssi;
        }
    }

    public interface Listener {
        void onData(RaceBoxProtocol.Data data, long arrivalElapsedNanos);
        void onStateChanged(GpsSwitchController.BtLinkState state);
        void onScanResults(List<FoundDevice> found);
    }

    private interface GattOp {
        boolean run(BluetoothGatt gatt);
    }

    private final Context appCtx;
    private final Listener listener;
    private final HandlerThread bleThread;
    private final Handler h;
    private final RaceBoxProtocol.Framer framer = new RaceBoxProtocol.Framer();
    private final ArrayDeque<GattOp> ops = new ArrayDeque<>();
    private final Map<String, FoundDevice> foundMap = new LinkedHashMap<>();

    private BluetoothGatt gatt;
    private boolean opBusy = false;
    private boolean scanning = false;
    private boolean manualScanActive = false;
    private boolean started = false;
    private boolean btReceiverRegistered = false;
    private boolean triedQuickRetry = false;

    private String targetAddress = "";
    private boolean autoConnectAny = true;

    private volatile GpsSwitchController.BtLinkState state = GpsSwitchController.BtLinkState.OFF;
    private volatile String connectedName = "";
    private volatile String connectedAddress = "";
    private volatile String model = "";
    private volatile String serial = "";
    private volatile String firmware = "";
    private volatile String lastError = "";
    private volatile long lastPacketMs = 0L;

    private final BroadcastReceiver btStateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || !BluetoothAdapter.ACTION_STATE_CHANGED.equals(intent.getAction())) return;
            int btState = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
            h.post(() -> {
                if (btState == BluetoothAdapter.STATE_OFF || btState == BluetoothAdapter.STATE_TURNING_OFF) {
                    Log.i(TAG, "Bluetooth turned OFF -> closing RaceBox GATT cleanly");
                    stopScanInternal();
                    closeGattInternal();
                    setState(GpsSwitchController.BtLinkState.OFF);
                } else if (btState == BluetoothAdapter.STATE_ON && started) {
                    Log.i(TAG, "Bluetooth turned ON -> resuming RaceBox discovery");
                    scheduleNextDiscovery(800L);
                }
            });
        }
    };

    private final Runnable stopAutoScanTask = () -> {
        if (!scanning || manualScanActive) return;
        stopScanInternal();
        if (started && state == GpsSwitchController.BtLinkState.SCANNING) {
            setState(GpsSwitchController.BtLinkState.OFF);
            scheduleNextDiscovery(AUTO_SCAN_PAUSE_MS);
        }
    };

    private final Runnable stopManualScanTask = () -> {
        manualScanActive = false;
        stopScanInternal();
        if (state == GpsSwitchController.BtLinkState.SCANNING) {
            setState(GpsSwitchController.BtLinkState.OFF);
        }
        if (started && gatt == null) {
            scheduleNextDiscovery(AUTO_SCAN_PAUSE_MS);
        }
    };

    private final Runnable startDiscoveryTask = this::runDiscoveryCycle;

    private final Runnable connectTimeoutTask = () -> {
        if (state == GpsSwitchController.BtLinkState.CONNECTING) {
            Log.w(TAG, "RaceBox connect attempt timed out -> falling back to scan-then-connect");
            closeGattInternal();
            setState(GpsSwitchController.BtLinkState.OFF);
            if (started) {
                scheduleNextDiscovery(1500L);
            }
        }
    };

    private final Runnable watchdogTask = new Runnable() {
        @Override
        public void run() {
            if (!started) return;
            if (state == GpsSwitchController.BtLinkState.CONNECTED) {
                long now = SystemClock.elapsedRealtime();
                if (lastPacketMs > 0L && (now - lastPacketMs) > STALE_STREAM_TIMEOUT_MS) {
                    Log.w(TAG, "RaceBox BLE notification stream stalled (" + (now - lastPacketMs) + "ms) -> reconnecting");
                    String prevAddr = connectedAddress;
                    closeGattInternal();
                    setState(GpsSwitchController.BtLinkState.OFF);
                    if (!TextUtils.isEmpty(prevAddr)) {
                        h.postDelayed(() -> {
                            if (started && gatt == null) connectDirectInternal(prevAddr, connectedName);
                        }, 800L);
                    } else {
                        scheduleNextDiscovery(800L);
                    }
                }
            }
            h.postDelayed(this, WATCHDOG_PERIOD_MS);
        }
    };

    public RaceBoxBleClient(Context context, Listener listener) {
        this.appCtx = context.getApplicationContext();
        this.listener = listener;
        this.bleThread = new HandlerThread("StingerRaceBoxBle");
        this.bleThread.start();
        this.h = new Handler(bleThread.getLooper());
    }

    public GpsSwitchController.BtLinkState getState() {
        return state;
    }

    public String getConnectedName() {
        return connectedName;
    }

    public String getConnectedAddress() {
        return connectedAddress;
    }

    public String getModel() {
        return model;
    }

    public String getSerial() {
        return serial;
    }

    public String getFirmware() {
        return firmware;
    }

    public String getLastError() {
        return lastError;
    }

    public String describeDevice() {
        String base = !TextUtils.isEmpty(model) ? model : connectedName;
        if (TextUtils.isEmpty(base)) return "RaceBox";
        if (!TextUtils.isEmpty(firmware)) return base + " (fw " + firmware + ")";
        return base;
    }

    public boolean hasPermissions() {
        return appCtx.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
                && appCtx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
    }

    private BluetoothAdapter getAdapter() {
        try {
            BluetoothManager bm = (BluetoothManager) appCtx.getSystemService(Context.BLUETOOTH_SERVICE);
            return (bm != null) ? bm.getAdapter() : null;
        } catch (Exception e) {
            return null;
        }
    }

    public boolean isBluetoothEnabled() {
        try {
            BluetoothAdapter a = getAdapter();
            return a != null && a.isEnabled();
        } catch (Exception e) {
            return false;
        }
    }

    public void configure(String savedAddress, boolean autoAny) {
        final String cleanAddr = (savedAddress == null) ? "" : savedAddress.trim();
        h.post(() -> {
            boolean targetChanged = !cleanAddr.equalsIgnoreCase(targetAddress) || (autoConnectAny != autoAny);
            targetAddress = cleanAddr;
            autoConnectAny = autoAny;
            if (!started) return;

            if (targetChanged && !TextUtils.isEmpty(cleanAddr)
                    && !TextUtils.isEmpty(connectedAddress)
                    && !cleanAddr.equalsIgnoreCase(connectedAddress)) {
                Log.i(TAG, "Pinned RaceBox changed -> switching to " + cleanAddr);
                closeGattInternal();
                setState(GpsSwitchController.BtLinkState.OFF);
                connectDirectInternal(cleanAddr, "");
            } else if (gatt == null && !scanning) {
                scheduleNextDiscovery(300L);
            }
        });
    }

    public void start(String savedAddress, boolean autoAny) {
        final String cleanAddr = (savedAddress == null) ? "" : savedAddress.trim();
        h.post(() -> {
            targetAddress = cleanAddr;
            autoConnectAny = autoAny;
            if (!btReceiverRegistered) {
                try {
                    appCtx.registerReceiver(btStateReceiver, new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED));
                    btReceiverRegistered = true;
                } catch (Exception e) {
                    Log.w(TAG, "BT state receiver failed: " + e.getMessage());
                }
            }
            if (started) {
                if (gatt == null && !scanning) {
                    scheduleNextDiscovery(300L);
                }
                return;
            }
            started = true;
            triedQuickRetry = false;
            lastError = "";
            h.removeCallbacks(watchdogTask);
            h.postDelayed(watchdogTask, WATCHDOG_PERIOD_MS);

            if (!TextUtils.isEmpty(targetAddress)) {
                // One fast direct connect attempt on boot/start if RaceBox is already powered on;
                // if offline, timeout cleanly transitions into gentle scan-then-connect.
                connectDirectInternal(targetAddress, "");
            } else {
                scheduleNextDiscovery(250L);
            }
        });
    }

    /** Disconnects and stops all BLE scanning/reconnecting (frees RaceBox for Module Master). */
    public void stop() {
        h.post(() -> {
            started = false;
            manualScanActive = false;
            h.removeCallbacks(startDiscoveryTask);
            h.removeCallbacks(stopAutoScanTask);
            h.removeCallbacks(stopManualScanTask);
            h.removeCallbacks(connectTimeoutTask);
            h.removeCallbacks(watchdogTask);
            stopScanInternal();
            closeGattInternal();
            setState(GpsSwitchController.BtLinkState.OFF);
        });
    }

    public void shutdown() {
        stop();
        h.post(() -> {
            if (btReceiverRegistered) {
                try { appCtx.unregisterReceiver(btStateReceiver); } catch (Exception ignored) {}
                btReceiverRegistered = false;
            }
            bleThread.quitSafely();
        });
    }

    /** Explicit interactive scan for pairing UI; populates found RaceBoxes sorted by RSSI. */
    public void startManualScan(long durationMs) {
        final long clamped = Math.max(3000L, Math.min(15_000L, durationMs));
        h.post(() -> {
            foundMap.clear();
            manualScanActive = true;
            h.removeCallbacks(startDiscoveryTask);
            h.removeCallbacks(stopAutoScanTask);
            h.removeCallbacks(stopManualScanTask);
            if (!beginScanInternal(ScanSettings.SCAN_MODE_LOW_LATENCY)) {
                manualScanActive = false;
                return;
            }
            h.postDelayed(stopManualScanTask, clamped);
        });
    }

    public void connectNow(String address, String name) {
        if (TextUtils.isEmpty(address)) return;
        final String addr = address.trim();
        final String nm = (name == null) ? "" : name.trim();
        h.post(() -> {
            manualScanActive = false;
            targetAddress = addr;
            h.removeCallbacks(startDiscoveryTask);
            h.removeCallbacks(stopAutoScanTask);
            h.removeCallbacks(stopManualScanTask);
            stopScanInternal();
            started = true;
            h.removeCallbacks(watchdogTask);
            h.postDelayed(watchdogTask, WATCHDOG_PERIOD_MS);
            connectDirectInternal(addr, nm);
        });
    }

    public List<FoundDevice> getFoundSnapshot() {
        synchronized (foundMap) {
            return sortedFoundLocked();
        }
    }

    private List<FoundDevice> sortedFoundLocked() {
        List<FoundDevice> list = new ArrayList<>(foundMap.values());
        Collections.sort(list, (a, b) -> Integer.compare(b.rssi, a.rssi));
        return list;
    }

    private void scheduleNextDiscovery(long delayMs) {
        h.removeCallbacks(startDiscoveryTask);
        if (!started || manualScanActive || gatt != null) return;
        h.postDelayed(startDiscoveryTask, delayMs);
    }

    private void runDiscoveryCycle() {
        if (!started || manualScanActive || gatt != null) return;
        if (TextUtils.isEmpty(targetAddress) && !autoConnectAny) {
            setState(GpsSwitchController.BtLinkState.OFF);
            return;
        }
        if (!hasPermissions()) {
            lastError = "Bluetooth permission needed";
            setState(GpsSwitchController.BtLinkState.OFF);
            scheduleNextDiscovery(10_000L);
            return;
        }
        if (!isBluetoothEnabled()) {
            lastError = "Bluetooth is off";
            setState(GpsSwitchController.BtLinkState.OFF);
            return;
        }
        if (beginScanInternal(ScanSettings.SCAN_MODE_BALANCED)) {
            h.removeCallbacks(stopAutoScanTask);
            h.postDelayed(stopAutoScanTask, AUTO_SCAN_WINDOW_MS);
        } else {
            scheduleNextDiscovery(AUTO_SCAN_PAUSE_MS);
        }
    }

    @SuppressLint("MissingPermission")
    private boolean beginScanInternal(int scanMode) {
        if (!hasPermissions()) {
            lastError = "Bluetooth permission needed";
            return false;
        }
        if (!isBluetoothEnabled()) {
            lastError = "Bluetooth is off";
            return false;
        }
        BluetoothAdapter adapter = getAdapter();
        BluetoothLeScanner scanner = (adapter != null) ? adapter.getBluetoothLeScanner() : null;
        if (scanner == null) {
            lastError = "BLE scanner unavailable";
            return false;
        }
        stopScanInternal();
        try {
            ScanSettings settings = new ScanSettings.Builder()
                    .setScanMode(scanMode)
                    .build();
            scanner.startScan(null, settings, scanCallback);
            scanning = true;
            lastError = "";
            if (gatt == null) {
                setState(GpsSwitchController.BtLinkState.SCANNING);
            }
            return true;
        } catch (Exception e) {
            lastError = "BLE scan failed: " + e.getMessage();
            Log.w(TAG, lastError);
            scanning = false;
            return false;
        }
    }

    @SuppressLint("MissingPermission")
    private void stopScanInternal() {
        if (!scanning) return;
        scanning = false;
        try {
            BluetoothAdapter adapter = getAdapter();
            BluetoothLeScanner scanner = (adapter != null) ? adapter.getBluetoothLeScanner() : null;
            if (scanner != null && hasPermissions()) {
                scanner.stopScan(scanCallback);
            }
        } catch (Exception ignored) {}
    }

    @SuppressLint("MissingPermission")
    private void connectDirectInternal(String address, String knownName) {
        if (!hasPermissions()) {
            lastError = "Bluetooth permission needed";
            setState(GpsSwitchController.BtLinkState.OFF);
            return;
        }
        if (!isBluetoothEnabled()) {
            lastError = "Bluetooth is off";
            setState(GpsSwitchController.BtLinkState.OFF);
            return;
        }
        BluetoothAdapter adapter = getAdapter();
        if (adapter == null) return;
        BluetoothDevice dev;
        try {
            dev = adapter.getRemoteDevice(address);
        } catch (Exception e) {
            lastError = "Invalid Bluetooth address";
            setState(GpsSwitchController.BtLinkState.OFF);
            return;
        }

        stopScanInternal();
        closeGattInternal();
        connectedAddress = address;
        if (!TextUtils.isEmpty(knownName)) {
            connectedName = knownName;
        }
        model = "";
        serial = "";
        firmware = "";
        lastError = "";
        synchronized (framer) {
            framer.reset();
        }
        setState(GpsSwitchController.BtLinkState.CONNECTING);

        Log.i(TAG, "Connecting to RaceBox " + address + (TextUtils.isEmpty(knownName) ? "" : (" (" + knownName + ")")));
        try {
            gatt = dev.connectGatt(appCtx, false, gattCallback, BluetoothDevice.TRANSPORT_LE);
            if (gatt == null) {
                lastError = "connectGatt returned null";
                setState(GpsSwitchController.BtLinkState.OFF);
                scheduleNextDiscovery(AUTO_SCAN_PAUSE_MS);
                return;
            }
            h.removeCallbacks(connectTimeoutTask);
            h.postDelayed(connectTimeoutTask, CONNECT_TIMEOUT_MS);
        } catch (Exception e) {
            lastError = "connectGatt failed: " + e.getMessage();
            Log.w(TAG, lastError);
            closeGattInternal();
            setState(GpsSwitchController.BtLinkState.OFF);
            scheduleNextDiscovery(AUTO_SCAN_PAUSE_MS);
        }
    }

    @SuppressLint("MissingPermission")
    private void closeGattInternal() {
        h.removeCallbacks(connectTimeoutTask);
        ops.clear();
        opBusy = false;
        synchronized (framer) {
            framer.reset();
        }
        lastPacketMs = 0L;
        BluetoothGatt g = gatt;
        gatt = null;
        if (g != null) {
            try { g.disconnect(); } catch (Exception ignored) {}
            try { g.close(); } catch (Exception ignored) {}
        }
    }

    private void enqueue(GattOp op) {
        ops.addLast(op);
        drainOps();
    }

    private void drainOps() {
        if (opBusy || gatt == null) return;
        GattOp op = ops.pollFirst();
        if (op == null) return;
        opBusy = true;
        boolean startedOp = false;
        try {
            startedOp = op.run(gatt);
        } catch (Exception e) {
            Log.w(TAG, "GATT op threw: " + e.getMessage());
        }
        if (!startedOp) {
            opBusy = false;
            drainOps();
        }
    }

    private void finishOp() {
        opBusy = false;
        drainOps();
    }

    private void setState(GpsSwitchController.BtLinkState next) {
        if (state == next) return;
        state = next;
        if (listener != null) {
            listener.onStateChanged(next);
        }
    }

    private final ScanCallback scanCallback = new ScanCallback() {
        @SuppressLint("MissingPermission")
        @Override
        public void onScanResult(int callbackType, ScanResult result) {
            if (result == null || result.getDevice() == null) return;
            String devName = null;
            if (result.getScanRecord() != null) {
                devName = result.getScanRecord().getDeviceName();
            }
            if (TextUtils.isEmpty(devName)) {
                try { devName = result.getDevice().getName(); } catch (Exception ignored) {}
            }
            if (!RaceBoxProtocol.isRaceBox(devName)) return;

            final String addr = result.getDevice().getAddress();
            final String finalName = devName;
            final int rssi = result.getRssi();

            List<FoundDevice> snapshot;
            synchronized (foundMap) {
                foundMap.put(addr, new FoundDevice(finalName, addr, rssi));
                snapshot = sortedFoundLocked();
            }
            if (listener != null) {
                listener.onScanResults(snapshot);
            }

            // In automatic discovery mode, connect immediately when our target (or any RaceBox) appears
            h.post(() -> {
                if (!started || manualScanActive || gatt != null) return;
                boolean matchTarget = !TextUtils.isEmpty(targetAddress) && targetAddress.equalsIgnoreCase(addr);
                boolean matchAny = TextUtils.isEmpty(targetAddress) && autoConnectAny;
                if (matchTarget || matchAny) {
                    h.removeCallbacks(stopAutoScanTask);
                    connectDirectInternal(addr, finalName);
                }
            });
        }

        @Override
        public void onScanFailed(int errorCode) {
            h.post(() -> {
                scanning = false;
                manualScanActive = false;
                lastError = "BLE scan failed (" + errorCode + ")";
                Log.w(TAG, lastError);
                if (state == GpsSwitchController.BtLinkState.SCANNING) {
                    setState(GpsSwitchController.BtLinkState.OFF);
                }
                if (started && gatt == null) {
                    scheduleNextDiscovery(AUTO_SCAN_PAUSE_MS);
                }
            });
        }
    };

    private final BluetoothGattCallback gattCallback = new BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        @Override
        public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            h.post(() -> {
                if (g != gatt) {
                    try { g.close(); } catch (Exception ignored) {}
                    return;
                }
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    h.removeCallbacks(connectTimeoutTask);
                    triedQuickRetry = false;
                    try {
                        String n = g.getDevice().getName();
                        if (!TextUtils.isEmpty(n)) connectedName = n;
                    } catch (Exception ignored) {}
                    ops.clear();
                    opBusy = false;
                    synchronized (framer) {
                        framer.reset();
                    }
                    Log.i(TAG, "RaceBox GATT connected (" + connectedAddress + ") -> requesting MTU 247");
                    enqueue(gg -> gg.requestMtu(247));
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                    boolean wasConnected = (state == GpsSwitchController.BtLinkState.CONNECTED);
                    String prevAddr = connectedAddress;
                    Log.i(TAG, "RaceBox GATT disconnected (status=" + status + ", wasConnected=" + wasConnected + ")");
                    closeGattInternal();
                    setState(GpsSwitchController.BtLinkState.OFF);
                    if (!started) return;

                    // If we dropped from an active connection, do 1 fast retry for transient RF glitches;
                    // otherwise fall back to gentle scan-then-connect so we don't spam GATT while powered off.
                    if (wasConnected && !triedQuickRetry && !TextUtils.isEmpty(prevAddr)) {
                        triedQuickRetry = true;
                        h.postDelayed(() -> {
                            if (started && gatt == null && !manualScanActive) {
                                connectDirectInternal(prevAddr, connectedName);
                            }
                        }, QUICK_RETRY_DELAY_MS);
                    } else {
                        scheduleNextDiscovery(AUTO_SCAN_PAUSE_MS);
                    }
                }
            });
        }

        @SuppressLint("MissingPermission")
        @Override
        public void onMtuChanged(BluetoothGatt g, int mtu, int status) {
            h.post(() -> {
                if (g != gatt) return;
                Log.i(TAG, "RaceBox MTU negotiated: " + mtu + " (status=" + status + ")");
                try { g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH); } catch (Exception ignored) {}
                finishOp();
                enqueue(BluetoothGatt::discoverServices);
            });
        }

        @SuppressLint("MissingPermission")
        @Override
        public void onServicesDiscovered(BluetoothGatt g, int status) {
            h.post(() -> {
                if (g != gatt) return;
                finishOp();
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    lastError = "Service discovery failed (" + status + ")";
                    Log.w(TAG, lastError);
                    closeGattInternal();
                    setState(GpsSwitchController.BtLinkState.OFF);
                    scheduleNextDiscovery(AUTO_SCAN_PAUSE_MS);
                    return;
                }

                BluetoothGattService info = g.getService(UUID_DEVICE_INFO);
                if (info != null) {
                    UUID[] infoChars = new UUID[]{UUID_MODEL, UUID_SERIAL, UUID_FIRMWARE};
                    for (UUID u : infoChars) {
                        BluetoothGattCharacteristic ch = info.getCharacteristic(u);
                        if (ch != null) {
                            final BluetoothGattCharacteristic targetCh = ch;
                            enqueue(gg -> gg.readCharacteristic(targetCh));
                        }
                    }
                }

                BluetoothGattService uart = g.getService(UUID_UART_SERVICE);
                BluetoothGattCharacteristic tx = (uart != null) ? uart.getCharacteristic(UUID_UART_TX) : null;
                if (tx == null) {
                    lastError = "Device has no RaceBox UART service";
                    Log.w(TAG, lastError);
                    closeGattInternal();
                    setState(GpsSwitchController.BtLinkState.OFF);
                    scheduleNextDiscovery(AUTO_SCAN_PAUSE_MS);
                    return;
                }

                final BluetoothGattCharacteristic txChar = tx;
                enqueue(gg -> {
                    gg.setCharacteristicNotification(txChar, true);
                    BluetoothGattDescriptor cccd = txChar.getDescriptor(UUID_CCCD);
                    if (cccd == null) return false;
                    return gg.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                            == BluetoothStatusCodes.SUCCESS;
                });
            });
        }

        @Override
        public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] value, int status) {
            h.post(() -> {
                if (g != gatt) return;
                if (status == BluetoothGatt.GATT_SUCCESS && value != null) {
                    String text = new String(value, StandardCharsets.UTF_8).replace("\0", "").trim();
                    UUID u = c.getUuid();
                    if (UUID_MODEL.equals(u)) model = text;
                    else if (UUID_SERIAL.equals(u)) serial = text;
                    else if (UUID_FIRMWARE.equals(u)) firmware = text;
                }
                finishOp();
            });
        }

        @SuppressLint("MissingPermission")
        @Override
        public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) {
            h.post(() -> {
                if (g != gatt) return;
                if (UUID_CCCD.equals(d.getUuid())) {
                    if (status == BluetoothGatt.GATT_SUCCESS) {
                        // Re-assert high connection priority after discovery/CCCD write for 25 Hz cadence
                        try { g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH); } catch (Exception ignored) {}
                        lastPacketMs = SystemClock.elapsedRealtime();
                        lastError = "";
                        Log.i(TAG, "RaceBox data stream subscribed: " + describeDevice());
                        setState(GpsSwitchController.BtLinkState.CONNECTED);
                    } else {
                        lastError = "CCCD subscribe failed (" + status + ")";
                        Log.w(TAG, lastError);
                        closeGattInternal();
                        setState(GpsSwitchController.BtLinkState.OFF);
                        scheduleNextDiscovery(AUTO_SCAN_PAUSE_MS);
                    }
                }
                finishOp();
            });
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] value) {
            if (value == null || value.length == 0) return;
            final long arrivalNanos = SystemClock.elapsedRealtimeNanos();
            final long arrivalMs = arrivalNanos / 1_000_000L;
            lastPacketMs = arrivalMs;

            // Parse immediately in synchronized framer on callback thread to preserve microsecond arrival timing
            List<RaceBoxProtocol.Packet> packets;
            synchronized (framer) {
                packets = framer.feed(value);
            }
            if (packets.isEmpty()) return;

            boolean isMicro = (model != null && model.contains("Micro"))
                    || (connectedName != null && connectedName.contains("Micro"));
            for (RaceBoxProtocol.Packet pkt : packets) {
                if (pkt.cls == RaceBoxProtocol.CLASS_RACEBOX && pkt.id == RaceBoxProtocol.ID_DATA) {
                    RaceBoxProtocol.Data data = RaceBoxProtocol.Data.parse(pkt.payload, isMicro);
                    if (data != null && listener != null) {
                        listener.onData(data, arrivalNanos);
                    }
                }
            }
        }
    };
}
