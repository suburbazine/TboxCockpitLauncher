import com.xtremission.stingerlauncher.GpsSwitchController;
import com.xtremission.stingerlauncher.GpsSwitchController.ActiveSource;
import com.xtremission.stingerlauncher.GpsSwitchController.BtLinkState;
import com.xtremission.stingerlauncher.GpsSwitchController.HealthState;
import com.xtremission.stingerlauncher.GpsSwitchController.Transition;
import com.xtremission.stingerlauncher.RaceBoxProtocol;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * JVM unit tests for RaceBoxProtocol (UBX rev-9 framing, decoding, WGS84+MSL alt,
 * heading accuracy, ClockAlign) and GpsSwitchController (seamless BT <-> System GPS
 * switching, 25 Hz native rate sync, hysteresis, fallback, and 4-state health dot).
 */
public final class RaceBoxBridgeTests {
    private static int passed = 0;

    private static byte[] hex(String s) {
        String[] parts = s.trim().split("\\s+");
        byte[] out = new byte[parts.length];
        for (int i = 0; i < parts.length; i++) {
            out[i] = (byte) Integer.parseInt(parts[i], 16);
        }
        return out;
    }

    private static void assertEq(String name, Object expected, Object actual) {
        if ((expected == null && actual != null) || (expected != null && !expected.equals(actual))) {
            throw new AssertionError(name + ": expected <" + expected + "> but got <" + actual + ">");
        }
    }

    private static void assertNear(String name, double expected, double actual, double tol) {
        if (Double.isNaN(actual) || Math.abs(expected - actual) > tol) {
            throw new AssertionError(name + ": expected " + expected + " +/- " + tol + " but got " + actual);
        }
    }

    private static void assertTrue(String name, boolean cond) {
        if (!cond) throw new AssertionError(name + ": expected true");
    }

    private static void assertFalse(String name, boolean cond) {
        if (cond) throw new AssertionError(name + ": expected false");
    }

    private static void runTest(String name, Runnable fn) {
        fn.run();
        passed++;
        System.out.println("  PASS  " + name);
    }

    private static final byte[] EXAMPLE = hex(
            "B5 62 FF 01 50 00 A0 E7 0C 07 E6 07 01 0A 08 33 08 37 19 00 00 00 2A AD 4D 0E 03 01 EA 0B C6 93 E1 0D "
                    + "3B 37 6F 19 61 8C 09 00 0F 01 09 00 9C 03 00 00 2C 07 00 00 23 00 00 00 00 00 00 00 D0 00 00 00 "
                    + "88 A9 DD 00 2C 01 00 59 FD FF 71 00 CE 03 2F FF 56 00 FC FF 06 DB"
    );

    public static void main(String[] args) {
        System.out.println("Running StingerLauncher RaceBox GPS Bridge unit tests...");

        runTest("RaceBoxProtocol decodes documented rev-9 example (including WGS84 + MSL alt & headingAcc)", () -> {
            RaceBoxProtocol.Framer framer = new RaceBoxProtocol.Framer();
            List<RaceBoxProtocol.Packet> pkts = framer.feed(EXAMPLE);
            assertEq("packet count", 1, pkts.size());
            RaceBoxProtocol.Packet p = pkts.get(0);
            assertEq("cls", 0xFF, p.cls);
            assertEq("id", 0x01, p.id);

            RaceBoxProtocol.Data d = RaceBoxProtocol.Data.parse(p.payload, false);
            assertTrue("parsed", d != null);
            assertEq("iTow", 118286240L, d.iTow);
            double expectedUtc = Instant.parse("2022-01-10T08:51:08Z").getEpochSecond() + 0.239971626;
            assertNear("utc", expectedUtc, d.utc, 1e-6);
            assertTrue("fixOk", d.fixOk);
            assertEq("satellites", 11, d.satellites);
            assertNear("lon", 23.2887238, d.lon, 1e-7);
            assertNear("lat", 42.6719035, d.lat, 1e-7);
            assertNear("altWgs84", 625.761, d.altWgs84, 1e-3);
            assertNear("altMsl", 590.095, d.altMsl, 1e-3);
            assertNear("hAcc", 0.924, d.hAcc, 1e-3);
            assertNear("vAcc", 1.836, d.vAcc, 1e-3);
            assertNear("speed", 0.035, d.speed, 1e-3);
            assertNear("speedAcc", 0.208, d.speedAcc, 1e-3);
            assertNear("headingAcc", 145.26856, d.headingAcc, 1e-4);
            assertNear("pdop", 3.0, d.pdop, 1e-9);
            assertEq("battery", 89, d.battery);
            assertFalse("charging", d.charging);
            assertNear("gX", -0.003, d.gX, 1e-9);
            assertNear("gY", 0.113, d.gY, 1e-9);
            assertNear("gZ", 0.974, d.gZ, 1e-9);
            assertNear("rotX", -2.09, d.rotX, 1e-9);
            assertNear("rotY", 0.86, d.rotY, 1e-9);
            assertNear("rotZ", -0.04, d.rotZ, 1e-9);
        });

        runTest("RaceBoxProtocol reassembles split 20-byte chunks with noise & drops damaged packets", () -> {
            RaceBoxProtocol.Framer framer = new RaceBoxProtocol.Framer();
            byte[] noise = hex("00 11 B5 22");
            byte[] damaged = Arrays.copyOf(EXAMPLE, EXAMPLE.length);
            damaged[40] = (byte) (damaged[40] + 1);

            byte[] stream = new byte[noise.length + damaged.length + EXAMPLE.length * 2];
            int pos = 0;
            System.arraycopy(noise, 0, stream, pos, noise.length); pos += noise.length;
            System.arraycopy(damaged, 0, stream, pos, damaged.length); pos += damaged.length;
            System.arraycopy(EXAMPLE, 0, stream, pos, EXAMPLE.length); pos += EXAMPLE.length;
            System.arraycopy(EXAMPLE, 0, stream, pos, EXAMPLE.length);

            List<RaceBoxProtocol.Packet> got = new ArrayList<>();
            for (int i = 0; i < stream.length; i += 20) {
                got.addAll(framer.feed(Arrays.copyOfRange(stream, i, Math.min(stream.length, i + 20))));
            }
            assertEq("valid packets", 2, got.size());
            assertEq("bad checksums", 1, framer.getBadChecksums());
            assertTrue("valid second packet", RaceBoxProtocol.Data.parse(got.get(1).payload, false) != null);

            framer.reset();
            assertEq("after reset", 1, framer.feed(EXAMPLE).size());
        });

        runTest("RaceBoxProtocol builds commands and recognizes RaceBox names", () -> {
            assertTrue("cmd1", Arrays.equals(hex("B5 62 FF 22 00 00 21 62"), RaceBoxProtocol.packet(0xFF, 0x22, null)));
            assertTrue("cmd2", Arrays.equals(hex("B5 62 FF 27 03 00 08 01 02 34 0E"), RaceBoxProtocol.packet(0xFF, 0x27, hex("08 01 02"))));
            assertTrue("Mini", RaceBoxProtocol.isRaceBox("RaceBox Mini 1234567890"));
            assertTrue("Mini S", RaceBoxProtocol.isRaceBox("RaceBox Mini S 0987654321"));
            assertTrue("Micro", RaceBoxProtocol.isRaceBox("RaceBox Micro 1122334455"));
            assertFalse("Other", RaceBoxProtocol.isRaceBox("OBDLink MX+"));
            assertFalse("Null", RaceBoxProtocol.isRaceBox(null));
        });

        runTest("ClockAlign isolates least-delayed offset across BLE jitter", () -> {
            RaceBoxProtocol.ClockAlign ca = new RaceBoxProtocol.ClockAlign(250);
            double[] delays = new double[]{0.06, 0.02, 0.045, 0.03, 0.05};
            for (int i = 0; i < delays.length; i++) {
                double utc = 1_700_000_000.0 + i * 0.04;
                ca.add(utc, utc - 1000.0 + delays[i]);
            }
            assertNear("aligned", 1_700_000_010.0 - 1000.0 + 0.02, ca.toLocal(1_700_000_010.0), 1e-6);
        });

        runTest("GpsSwitchController seamless boot -> Sys GPS -> RaceBox BT 25Hz sync -> instant disconnect fallback", () -> {
            GpsSwitchController ctrl = new GpsSwitchController();
            ctrl.setInjectMaxHz(0); // Default: sync 1:1 to native RaceBox rate

            // Cold boot: no fix yet -> RED
            Transition t = ctrl.tick(1000L);
            assertEq("cold source", ActiveSource.SYSTEM_GPS, t.activeSource);
            assertEq("cold health", HealthState.NO_FIX, t.health);

            // Hardware GNSS sees satellites -> AMBER (acquiring)
            t = ctrl.onSystemGnssStatus(1500L, 0, 8);
            assertEq("gnss searching", HealthState.DEGRADED, t.health);

            // System GPS locks -> GREEN
            t = ctrl.onSystemGpsFix(2000L, 4.5, 9);
            assertEq("sys source", ActiveSource.SYSTEM_GPS, t.activeSource);
            assertEq("sys health", HealthState.SYS_LOCKED, t.health);

            // RaceBox connects over BLE, sends no-fix packets -> MUST NOT hijack System GPS!
            ctrl.onBtStateChanged(BtLinkState.CONNECTED, 2500L);
            t = ctrl.onRaceBoxPacket(2540L, false, 0, 2, 99.0);
            assertFalse("no hijack without fix", t.activateMockProvider);
            assertEq("stays sys source", ActiveSource.SYSTEM_GPS, t.activeSource);
            assertEq("stays green while sys locked", HealthState.SYS_LOCKED, t.health);

            // RaceBox acquires crisp 3D fix at 25 Hz (40ms spacing); promotes after >=3 fixes & >=300ms span
            long base = 3000L;
            boolean promoted = false;
            int injected = 0;
            for (int i = 0; i < 50; i++) { // 2.0 seconds at 25 Hz
                long now = base + i * 40L;
                t = ctrl.onRaceBoxPacket(now, true, 3, 14, 0.9);
                if (t.activateMockProvider) {
                    promoted = true;
                    assertTrue("debounce span >= 300ms", (now - base) >= 300L);
                }
                if (t.shouldInjectFix) injected++;
            }
            assertTrue("promoted to RaceBox BT", promoted);
            assertEq("active BT", ActiveSource.RACEBOX_BT, ctrl.getActiveSource());
            assertEq("BT health cyan", HealthState.BT_LOCKED, ctrl.getHealth());
            // First 8 packets (0..280ms) build 300ms streak, packet 8 (320ms) promotes + injects, then every packet injects!
            assertEq("native 25Hz sync injected count", 42, injected);
            assertNear("measured BT Rx Hz ~25", 25.0, ctrl.getBtPacketHz(base + 49 * 40L), 1.5);
            assertNear("measured Inject Hz ~25", 25.0, ctrl.getInjectHz(base + 49 * 40L), 1.5);

            // BLE disconnect -> INSTANT 0ms fallback back to System GPS!
            t = ctrl.onBtStateChanged(BtLinkState.OFF, base + 2100L);
            assertTrue("instant removeMock", t.removeMockProvider);
            assertEq("fallback sys source", ActiveSource.SYSTEM_GPS, t.activeSource);
        });

        runTest("GpsSwitchController overpass grace window vs prolonged tunnel fallback + anti-flap cooldown", () -> {
            GpsSwitchController ctrl = new GpsSwitchController();
            ctrl.onBtStateChanged(BtLinkState.CONNECTED, 1000L);
            for (int i = 0; i < 12; i++) {
                ctrl.onRaceBoxPacket(1000L + i * 40L, true, 3, 12, 1.0);
            }
            assertEq("promoted", ActiveSource.RACEBOX_BT, ctrl.getActiveSource());

            // Brief 1.6s overpass loss (packets still arrive with !fixOk) -> holds BT as DEGRADED, no flap
            Transition t = ctrl.onRaceBoxPacket(3000L, false, 0, 0, 99.0);
            assertFalse("no premature demote", t.removeMockProvider);
            assertEq("stays BT during grace", ActiveSource.RACEBOX_BT, t.activeSource);
            assertEq("amber during brief drop", HealthState.DEGRADED, t.health);

            // Recovers after 1.8s -> stays on BT smoothly -> back to BT_LOCKED
            t = ctrl.onRaceBoxPacket(3200L, true, 3, 11, 1.2);
            assertFalse("no demote on recovery", t.removeMockProvider);
            assertEq("recovered BT_LOCKED", HealthState.BT_LOCKED, t.health);

            // Prolonged 2.6s stall (no packets) -> watchdog cleanly demotes to System GPS
            t = ctrl.tick(3200L + 2600L);
            assertTrue("stale fallback removes mock", t.removeMockProvider);
            assertEq("demoted to SYSTEM_GPS", ActiveSource.SYSTEM_GPS, t.activeSource);

            // Anti-flap cooldown: good packets 500ms after demote must wait until 1500ms cooldown passes
            long demoteAt = 5800L;
            for (int i = 0; i < 12; i++) {
                t = ctrl.onRaceBoxPacket(demoteAt + 400L + i * 40L, true, 3, 12, 1.0);
                assertFalse("cooldown prevents immediate flap", t.activateMockProvider);
            }
            // After cooldown (demoteAt + 1600ms) -> promotes cleanly again!
            t = ctrl.onRaceBoxPacket(demoteAt + 1600L, true, 3, 12, 1.0);
            assertTrue("re-promotes after cooldown", t.activateMockProvider);
            assertEq("back on RACEBOX_BT", ActiveSource.RACEBOX_BT, t.activeSource);
        });

        runTest("GpsSwitchController respects optional Hz cap and enforces strictly monotonic elapsedNanos", () -> {
            GpsSwitchController ctrl = new GpsSwitchController();
            ctrl.setInjectMaxHz(5);
            ctrl.onBtStateChanged(BtLinkState.CONNECTED, 0L);
            int injected = 0;
            for (int i = 0; i < 100; i++) { // 4 seconds at 25 Hz
                Transition t = ctrl.onRaceBoxPacket(i * 40L, true, 3, 12, 1.0);
                if (t.shouldInjectFix) injected++;
            }
            // ~3.68s active * 5 Hz ≈ 18-19 fixes (definitely not 92!)
            assertTrue("5Hz cap throttled (" + injected + ")", injected >= 16 && injected <= 21);

            // Monotonic nanos even if alignedLocalSec jitters backwards
            long n1 = ctrl.nextMonotonicElapsedNanos(100.100, 100_120_000_000L);
            long n2 = ctrl.nextMonotonicElapsedNanos(100.090, 100_130_000_000L); // backward aligned jitter
            long n3 = ctrl.nextMonotonicElapsedNanos(Double.NaN, 100_130_000_000L); // same wall nanos
            assertTrue("n2 > n1", n2 > n1);
            assertTrue("n3 > n2", n3 > n2);
        });

        runTest("GpsSwitchController handles mock permission denied & bridge pause cleanly", () -> {
            GpsSwitchController ctrl = new GpsSwitchController();
            ctrl.setMockPermitted(false);
            ctrl.onBtStateChanged(BtLinkState.CONNECTED, 0L);
            for (int i = 0; i < 15; i++) {
                Transition t = ctrl.onRaceBoxPacket(i * 40L, true, 3, 14, 0.8);
                assertFalse("cannot activate without mock perm", t.activateMockProvider);
            }
            assertEq("stays sys when mock denied", ActiveSource.SYSTEM_GPS, ctrl.getActiveSource());

            // Grant mock permission -> promotes, then pause bridge -> instant fallback!
            ctrl.setMockPermitted(true);
            for (int i = 15; i < 30; i++) {
                ctrl.onRaceBoxPacket(i * 40L, true, 3, 14, 0.8);
            }
            assertEq("promoted after grant", ActiveSource.RACEBOX_BT, ctrl.getActiveSource());
            Transition pauseTr = ctrl.setBridgeEnabled(false, 1300L);
            assertTrue("pause removes mock immediately", pauseTr.removeMockProvider);
            assertEq("paused -> SYSTEM_GPS", ActiveSource.SYSTEM_GPS, pauseTr.activeSource);
        });

        System.out.println("ALL " + passed + " TESTS PASSED!");
    }
}
