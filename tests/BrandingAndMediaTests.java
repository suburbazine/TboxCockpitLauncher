import com.xtremission.stingerlauncher.BrandTheme;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

/**
 * JVM unit tests for BrandTheme: vehicle identity sanitization, accent color derivation & contrast,
 * startup media format classification, and atomic bounded Device-Encrypted file staging.
 */
public final class BrandingAndMediaTests {
    private static int passed = 0;

    private static void assertEq(String name, Object expected, Object actual) {
        if ((expected == null && actual != null) || (expected != null && !expected.equals(actual))) {
            throw new AssertionError(name + ": expected <" + expected + "> but got <" + actual + ">");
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

    public static void main(String[] args) {
        System.out.println("Running TboxCockpitLauncher Branding & Startup Media unit tests...");

        runTest("Vehicle name, subtitle, OEM label sanitization and defaults", () -> {
            assertEq("null brand", BrandTheme.DEFAULT_BRAND_NAME, BrandTheme.sanitizeBrandName(null));
            assertEq("blank brand", BrandTheme.DEFAULT_BRAND_NAME, BrandTheme.sanitizeBrandName("   \n\t "));
            assertEq("trimmed brand", "GOLF R", BrandTheme.sanitizeBrandName("  GOLF   R \n "));
            assertEq("long brand capped", 28, BrandTheme.sanitizeBrandName("ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789").length());

            assertEq("null sub", BrandTheme.DEFAULT_VEHICLE_SUBTITLE, BrandTheme.sanitizeSubtitle(null));
            assertEq("custom sub", "EA888 • HUD", BrandTheme.sanitizeSubtitle(" EA888   • HUD "));

            assertEq("null oem", BrandTheme.DEFAULT_OEM_BUTTON_LABEL, BrandTheme.sanitizeOemLabel(""));
            assertEq("custom oem", "BMW", BrandTheme.sanitizeOemLabel(" BMW "));
            assertEq("long oem capped", 12, BrandTheme.sanitizeOemLabel("Mercedes-Benz OEM").length());

            assertEq("short menuPrefix", "M3 COMP", BrandTheme.menuPrefix("M3 Comp"));
            assertEq("long menuPrefix uses first word", "LAMBORGHINI", BrandTheme.menuPrefix("Lamborghini Huracan STO"));
        });

        runTest("Accent color parsing, near-black guard, and WCAG text contrast", () -> {
            assertEq("parse #RRGGBB", 0xFF2563EB, BrandTheme.parseHexColor("#2563EB", BrandTheme.DEFAULT_ACCENT_COLOR));
            assertEq("parse RRGGBB lowercase", 0xFF16A34A, BrandTheme.parseHexColor("16a34a", BrandTheme.DEFAULT_ACCENT_COLOR));
            assertEq("parse 0xAARRGGBB", 0xFFF59E0B, BrandTheme.parseHexColor("0x80F59E0B", BrandTheme.DEFAULT_ACCENT_COLOR));
            assertEq("invalid hex fallback", 0xFF2563EB, BrandTheme.parseHexColor("not-a-color", 0xFF2563EB));
            assertEq("near-black guard", BrandTheme.DEFAULT_ACCENT_COLOR, BrandTheme.normalizeAccentColor(0xFF080808));
            assertEq("format hex", "#2563EB", BrandTheme.formatHexColor(0xFF2563EB));

            assertEq("white text on crimson", 0xFFFFFFFF, BrandTheme.onAccentTextColor(0xFFE51E2A));
            assertEq("white text on M-blue", 0xFFFFFFFF, BrandTheme.onAccentTextColor(0xFF2563EB));
            assertEq("dark text on bright yellow", 0xFF0A0E17, BrandTheme.onAccentTextColor(0xFFFACC15));
            assertEq("dark text on pure white", 0xFF0A0E17, BrandTheme.onAccentTextColor(0xFFFFFFFF));

            assertEq("crimson bright match", 0xFFFF2A36, BrandTheme.brightAccent(BrandTheme.DEFAULT_ACCENT_COLOR));
            assertEq("crimson border match", 0xFFFF6B73, BrandTheme.borderAccent(BrandTheme.DEFAULT_ACCENT_COLOR));
            assertTrue("blue bright opaque", (BrandTheme.brightAccent(0xFF2563EB) & 0xFF000000) == 0xFF000000);
        });

        runTest("Startup media mode, scale, hold, and format classification", () -> {
            assertEq("default mode", BrandTheme.MODE_SPLASH, BrandTheme.normalizeBootMediaMode("unknown"));
            assertEq("custom mode", BrandTheme.MODE_CUSTOM, BrandTheme.normalizeBootMediaMode(" custom "));
            assertEq("off mode", BrandTheme.MODE_OFF, BrandTheme.normalizeBootMediaMode("OFF"));
            assertEq("builtin mode", BrandTheme.MODE_BUILTIN, BrandTheme.normalizeBootMediaMode("builtin"));

            assertEq("crop scale", BrandTheme.SCALE_CROP, BrandTheme.normalizeBootMediaScale("other"));
            assertEq("fit scale", BrandTheme.SCALE_FIT, BrandTheme.normalizeBootMediaScale("fit"));

            assertEq("hold min clamp", BrandTheme.MIN_HOLD_MS, BrandTheme.clampHoldMs(200));
            assertEq("hold max clamp", BrandTheme.MAX_HOLD_MS, BrandTheme.clampHoldMs(99_000));
            assertEq("hold normal", 5000, BrandTheme.clampHoldMs(5000));

            assertEq("mp4 video", BrandTheme.KIND_VIDEO, BrandTheme.detectMediaKindFromName("/sdcard/Download/porsche.MP4"));
            assertEq("webm video", BrandTheme.KIND_VIDEO, BrandTheme.detectMediaKindFromName("intro.webm"));
            assertEq("mkv video", BrandTheme.KIND_VIDEO, BrandTheme.detectMediaKindFromName("intro.mkv"));
            assertEq("gif image", BrandTheme.KIND_IMAGE, BrandTheme.detectMediaKindFromName("emblem.gif"));
            assertEq("webp image", BrandTheme.KIND_IMAGE, BrandTheme.detectMediaKindFromName("badge.webp"));
            assertEq("png image", BrandTheme.KIND_IMAGE, BrandTheme.detectMediaKindFromName("logo.PNG"));
            assertEq("jpg image", BrandTheme.KIND_IMAGE, BrandTheme.detectMediaKindFromName("car.jpeg"));
            assertEq("reject pdf", "", BrandTheme.detectMediaKindFromName("manual.pdf"));
            assertEq("mime video fallback", BrandTheme.KIND_VIDEO, BrandTheme.resolveEffectiveKind("AUTO", "document_123", "video/mp4"));
            assertEq("mime gif fallback", BrandTheme.KIND_IMAGE, BrandTheme.resolveEffectiveKind("AUTO", "document_124", "image/gif"));
            assertEq("ext from mime", "gif", BrandTheme.sanitizeExtension("document_124", "image/gif"));
            assertEq("ext from name", "webm", BrandTheme.sanitizeExtension("my.car.intro.WEBM", "video/mp4"));
        });

        runTest("Atomic bounded media staging replaces stale extensions and enforces size ceiling", () -> {
            try {
                File tmpDir = Files.createTempDirectory("cockpit_media_test").toFile();
                try {
                    byte[] payload1 = new byte[4096];
                    for (int i = 0; i < payload1.length; i++) payload1[i] = (byte) (i & 0xFF);

                    File f1 = BrandTheme.copyStreamBounded(
                            new ByteArrayInputStream(payload1), tmpDir, "startup_media", "mp4", 1024 * 1024);
                    assertTrue("f1 exists", f1.exists());
                    assertEq("f1 name", "startup_media.mp4", f1.getName());
                    assertEq("f1 len", 4096L, f1.length());

                    // Replace with .gif -> stale .mp4 MUST be cleaned up automatically
                    byte[] payload2 = "GIF89a_mock_payload".getBytes();
                    File f2 = BrandTheme.copyStreamBounded(
                            new ByteArrayInputStream(payload2), tmpDir, "startup_media", "gif", 1024 * 1024);
                    assertTrue("f2 exists", f2.exists());
                    assertEq("f2 name", "startup_media.gif", f2.getName());
                    assertFalse("old mp4 removed", f1.exists());

                    // Oversized stream MUST fail and clean up .tmp without destroying f2!
                    boolean threwSize = false;
                    try {
                        BrandTheme.copyStreamBounded(
                                new ByteArrayInputStream(new byte[2048]), tmpDir, "startup_media", "png", 1024);
                    } catch (IOException expected) {
                        threwSize = true;
                    }
                    assertTrue("size ceiling rejected", threwSize);
                    assertFalse("no leftover tmp", new File(tmpDir, "startup_media.tmp").exists());
                    assertTrue("previous valid file preserved on failed import", f2.exists());

                    // Empty stream MUST fail cleanly
                    boolean threwEmpty = false;
                    try {
                        BrandTheme.copyStreamBounded(
                                new ByteArrayInputStream(new byte[0]), tmpDir, "startup_media", "png", 1024);
                    } catch (IOException expected) {
                        threwEmpty = true;
                    }
                    assertTrue("empty stream rejected", threwEmpty);
                } finally {
                    File[] children = tmpDir.listFiles();
                    if (children != null) {
                        for (File c : children) c.delete();
                    }
                    tmpDir.delete();
                }
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });

        System.out.println("ALL " + passed + " BRANDING & STARTUP MEDIA TESTS PASSED!");
    }
}
