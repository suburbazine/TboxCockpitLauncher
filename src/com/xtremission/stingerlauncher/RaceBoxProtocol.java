package com.xtremission.stingerlauncher;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * RaceBox BLE protocol parser (RaceBox BLE Protocol Documentation, revision 9;
 * RaceBox Mini, Mini S, and Micro).
 *
 * UBX-framed packets over Nordic UART service:
 *   0xB5 0x62 | cls (1) | id (1) | len LE (2) | payload (len) | ckA (1) | ckB (1)
 * Checksum is 8-bit Fletcher over cls through end of payload.
 */
public final class RaceBoxProtocol {
    public static final String UART_SERVICE = "6e400001-b5a3-f393-e0a9-e50e24dcca9e";
    public static final String UART_RX      = "6e400002-b5a3-f393-e0a9-e50e24dcca9e";
    public static final String UART_TX      = "6e400003-b5a3-f393-e0a9-e50e24dcca9e";
    public static final String CCCD         = "00002902-0000-1000-8000-00805f9b34fb";
    public static final String DEVICE_INFO  = "0000180a-0000-1000-8000-00805f9b34fb";
    public static final String MODEL        = "00002a24-0000-1000-8000-00805f9b34fb";
    public static final String SERIAL       = "00002a25-0000-1000-8000-00805f9b34fb";
    public static final String FIRMWARE     = "00002a26-0000-1000-8000-00805f9b34fb";

    public static final int CLASS_RACEBOX = 0xFF;
    public static final int ID_DATA       = 0x01;
    public static final int DATA_SIZE     = 80;

    private RaceBoxProtocol() {}

    /** Advertised names: "RaceBox Mini ", "RaceBox Mini S ", or "RaceBox Micro " + 10-digit serial. */
    public static boolean isRaceBox(String name) {
        if (name == null) return false;
        return name.startsWith("RaceBox Mini") || name.startsWith("RaceBox Micro");
    }

    public static final class Packet {
        public final int cls;
        public final int id;
        public final byte[] payload;

        public Packet(int cls, int id, byte[] payload) {
            this.cls = cls;
            this.id = id;
            this.payload = payload;
        }
    }

    /** Returns packed (ckA << 8) | ckB over [from, until). */
    public static int checksum(byte[] bytes, int from, int until) {
        int a = 0;
        int b = 0;
        for (int i = from; i < until; i++) {
            a = (a + (bytes[i] & 0xFF)) & 0xFF;
            b = (b + a) & 0xFF;
        }
        return (a << 8) | b;
    }

    /** Builds a full UBX packet with header and checksum for commands. */
    public static byte[] packet(int cls, int id, byte[] payload) {
        byte[] p = (payload != null) ? payload : new byte[0];
        byte[] out = new byte[8 + p.length];
        out[0] = (byte) 0xB5;
        out[1] = 0x62;
        out[2] = (byte) cls;
        out[3] = (byte) id;
        out[4] = (byte) (p.length & 0xFF);
        out[5] = (byte) ((p.length >>> 8) & 0xFF);
        System.arraycopy(p, 0, out, 6, p.length);
        int ck = checksum(out, 2, 6 + p.length);
        out[6 + p.length] = (byte) ((ck >>> 8) & 0xFF);
        out[7 + p.length] = (byte) (ck & 0xFF);
        return out;
    }

    /** Reassembles UBX packets from arbitrary BLE notification chunks. */
    public static final class Framer {
        private byte[] buf = new byte[1024];
        private int n = 0;
        private int badChecksums = 0;

        public int getBadChecksums() {
            return badChecksums;
        }

        public void reset() {
            n = 0;
        }

        public List<Packet> feed(byte[] chunk) {
            List<Packet> out = new ArrayList<>();
            if (chunk == null || chunk.length == 0) return out;
            if (n + chunk.length > buf.length) {
                buf = Arrays.copyOf(buf, Math.max(buf.length * 2, n + chunk.length));
            }
            System.arraycopy(chunk, 0, buf, n, chunk.length);
            n += chunk.length;

            int i = 0;
            while (true) {
                while (i + 1 < n && !(buf[i] == (byte) 0xB5 && buf[i + 1] == 0x62)) {
                    i++;
                }
                if (i + 6 > n) break;
                int len = (buf[i + 4] & 0xFF) | ((buf[i + 5] & 0xFF) << 8);
                if (len > 504) {
                    i++;
                    continue;
                }
                if (i + 8 + len > n) break;
                int ck = checksum(buf, i + 2, i + 6 + len);
                int ckA = (ck >>> 8) & 0xFF;
                int ckB = ck & 0xFF;
                if (ckA == (buf[i + 6 + len] & 0xFF) && ckB == (buf[i + 7 + len] & 0xFF)) {
                    byte[] payload = Arrays.copyOfRange(buf, i + 6, i + 6 + len);
                    out.add(new Packet(buf[i + 2] & 0xFF, buf[i + 3] & 0xFF, payload));
                    i += 8 + len;
                } else {
                    badChecksums++;
                    i++;
                }
            }
            if (i > 0) {
                int rem = n - i;
                if (rem > 0) {
                    System.arraycopy(buf, i, buf, 0, rem);
                }
                n = rem;
            }
            return out;
        }
    }

    /** RaceBox Data Message (0xFF 0x01): GNSS + IMU solution up to 25 Hz. */
    public static final class Data {
        public final long iTow;
        /** UTC epoch seconds (with nanoseconds), or Double.NaN if date/time invalid. */
        public final double utc;
        public final int fixStatus;
        /** True for valid 3D fix (fixStatus == 3, gnssFixOK flag set, valid lat/lon). */
        public final boolean fixOk;
        public final int satellites;
        public final double lat;
        public final double lon;
        /** Altitude above WGS84 reference ellipsoid, meters (Android Location.setAltitude). */
        public final double altWgs84;
        /** Altitude above Mean Sea Level, meters (Android API 34+ Location.setMslAltitudeMeters). */
        public final double altMsl;
        public final double hAcc;
        public final double vAcc;
        /** Ground speed (m/s) and speed accuracy (m/s). */
        public final double speed;
        public final double speedAcc;
        /** Heading of motion (degrees) and heading accuracy (degrees). */
        public final double heading;
        public final double headingAcc;
        public final double pdop;
        /** Battery percent (0..100) for Mini/Mini S, or -1 for Micro. */
        public final int battery;
        public final boolean charging;
        /** Input voltage (V) for Micro, or Double.NaN for Mini/Mini S. */
        public final double inputVolts;
        public final double gX, gY, gZ;
        public final double rotX, rotY, rotZ;

        public Data(
                long iTow, double utc, int fixStatus, boolean fixOk, int satellites,
                double lat, double lon, double altWgs84, double altMsl,
                double hAcc, double vAcc, double speed, double speedAcc,
                double heading, double headingAcc, double pdop,
                int battery, boolean charging, double inputVolts,
                double gX, double gY, double gZ, double rotX, double rotY, double rotZ
        ) {
            this.iTow = iTow;
            this.utc = utc;
            this.fixStatus = fixStatus;
            this.fixOk = fixOk;
            this.satellites = satellites;
            this.lat = lat;
            this.lon = lon;
            this.altWgs84 = altWgs84;
            this.altMsl = altMsl;
            this.hAcc = hAcc;
            this.vAcc = vAcc;
            this.speed = speed;
            this.speedAcc = speedAcc;
            this.heading = heading;
            this.headingAcc = headingAcc;
            this.pdop = pdop;
            this.battery = battery;
            this.charging = charging;
            this.inputVolts = inputVolts;
            this.gX = gX;
            this.gY = gY;
            this.gZ = gZ;
            this.rotX = rotX;
            this.rotY = rotY;
            this.rotZ = rotZ;
        }

        private static int u8(byte[] p, int o) {
            return p[o] & 0xFF;
        }

        private static int u16(byte[] p, int o) {
            return u8(p, o) | (u8(p, o + 1) << 8);
        }

        private static int i16(byte[] p, int o) {
            return (short) u16(p, o);
        }

        private static int i32(byte[] p, int o) {
            return u8(p, o) | (u8(p, o + 1) << 8) | (u8(p, o + 2) << 16) | (u8(p, o + 3) << 24);
        }

        private static long u32(byte[] p, int o) {
            return i32(p, o) & 0xFFFFFFFFL;
        }

        public static Data parse(byte[] p, boolean micro) {
            if (p == null || p.length < DATA_SIZE) return null;

            int validity = u8(p, 11);
            double utc = Double.NaN;
            if ((validity & 0x03) == 0x03) {
                try {
                    long sec = LocalDateTime.of(
                            u16(p, 4), u8(p, 6), u8(p, 7),
                            u8(p, 8), u8(p, 9), u8(p, 10)
                    ).toEpochSecond(ZoneOffset.UTC);
                    utc = sec + i32(p, 16) / 1e9;
                } catch (Exception ignored) {
                    utc = Double.NaN;
                }
            }

            int fix = u8(p, 20);
            int flags = u8(p, 21);
            boolean latLonInvalid = (u8(p, 66) & 0x01) == 1;
            double lon = i32(p, 24) / 1e7;
            double lat = i32(p, 28) / 1e7;
            boolean coordsSane = Double.isFinite(lat) && Double.isFinite(lon)
                    && lat >= -90.0 && lat <= 90.0
                    && lon >= -180.0 && lon <= 180.0
                    && !(lat == 0.0 && lon == 0.0);
            boolean fixOk = (fix == 3) && ((flags & 0x01) == 1) && !latLonInvalid && coordsSane;

            int bat = u8(p, 67);
            int batteryPct = micro ? -1 : (bat & 0x7F);
            boolean charging = !micro && ((bat & 0x80) != 0);
            double inputVolts = micro ? (bat / 10.0) : Double.NaN;

            return new Data(
                    u32(p, 0),
                    utc,
                    fix,
                    fixOk,
                    u8(p, 23),
                    lat,
                    lon,
                    i32(p, 32) / 1000.0,
                    i32(p, 36) / 1000.0,
                    u32(p, 40) / 1000.0,
                    u32(p, 44) / 1000.0,
                    i32(p, 48) / 1000.0,
                    u32(p, 56) / 1000.0,
                    i32(p, 52) / 1e5,
                    u32(p, 60) / 1e5,
                    u16(p, 64) / 100.0,
                    batteryPct,
                    charging,
                    inputVolts,
                    i16(p, 68) / 1000.0,
                    i16(p, 70) / 1000.0,
                    i16(p, 72) / 1000.0,
                    i16(p, 74) / 100.0,
                    i16(p, 76) / 100.0,
                    i16(p, 78) / 100.0
            );
        }
    }

    /**
     * Maps RaceBox GNSS UTC timestamps onto the local monotonic clock (elapsed realtime seconds).
     * Each sample's (arrival - utc) equals (clockOffset + bleDelay); the minimum over the sliding
     * window isolates the least-delayed offset and removes BLE transport jitter so 25 Hz timestamps
     * stay smoothly spaced and strictly monotonic.
     */
    public static final class ClockAlign {
        private final int window;
        private final ArrayDeque<Double> offsets = new ArrayDeque<>();

        public ClockAlign() {
            this(250);
        }

        public ClockAlign(int window) {
            this.window = Math.max(1, window);
        }

        public void add(double utcSec, double arrivalElapsedSec) {
            if (Double.isNaN(utcSec) || Double.isInfinite(utcSec)) return;
            offsets.addLast(arrivalElapsedSec - utcSec);
            while (offsets.size() > window) {
                offsets.removeFirst();
            }
        }

        /** Converts UTC seconds to local elapsed realtime seconds, or Double.NaN if unaligned. */
        public double toLocal(double utcSec) {
            if (Double.isNaN(utcSec) || offsets.isEmpty()) return Double.NaN;
            double min = Double.POSITIVE_INFINITY;
            for (double o : offsets) {
                if (o < min) min = o;
            }
            return utcSec + min;
        }

        public void reset() {
            offsets.clear();
        }
    }
}
