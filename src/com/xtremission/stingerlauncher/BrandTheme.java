package com.xtremission.stingerlauncher;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Locale;

/**
 * Pure-Java vehicle branding palette, string sanitization, and startup-media helpers.
 * Kept free of Android framework calls so it can be unit-tested directly on a standard JVM.
 */
public final class BrandTheme {
    public static final String DEFAULT_BRAND_NAME = "CAR HUD";
    public static final String DEFAULT_VEHICLE_SUBTITLE = "COCKPIT  •  HUD";
    public static final String DEFAULT_OEM_BUTTON_LABEL = "OEM";
    public static final int DEFAULT_ACCENT_COLOR = 0xFFE51E2A;

    public static final String MODE_SPLASH = "SPLASH";
    public static final String MODE_CUSTOM = "CUSTOM";
    public static final String MODE_BUILTIN = "BUILTIN";
    public static final String MODE_OFF = "OFF";

    public static final String KIND_AUTO = "AUTO";
    public static final String KIND_VIDEO = "VIDEO";
    public static final String KIND_IMAGE = "IMAGE";

    public static final String SCALE_CROP = "CROP";
    public static final String SCALE_FIT = "FIT";

    public static final int DEFAULT_HOLD_MS = 3500;
    public static final int MIN_HOLD_MS = 1000;
    public static final int MAX_HOLD_MS = 15000;
    public static final long MAX_MEDIA_BYTES = 100L * 1024L * 1024L; // 100 MB safety ceiling

    public static final class AccentPreset {
        public final String name;
        public final int color;

        public AccentPreset(String name, int color) {
            this.name = name;
            this.color = color;
        }
    }

    public static final AccentPreset[] ACCENT_PRESETS = new AccentPreset[]{
            new AccentPreset("Crimson", 0xFFE51E2A),
            new AccentPreset("M-Blue", 0xFF2563EB),
            new AccentPreset("Racing Green", 0xFF16A34A),
            new AccentPreset("Amber Gold", 0xFFF59E0B),
            new AccentPreset("Electric Cyan", 0xFF06B6D4),
            new AccentPreset("Track Orange", 0xFFF97316),
            new AccentPreset("Ultraviolet", 0xFF8B5CF6),
            new AccentPreset("Titanium", 0xFF94A3B8)
    };

    private BrandTheme() {}

    public static String sanitizeBrandName(String raw) {
        if (raw == null) return DEFAULT_BRAND_NAME;
        String clean = raw.replace('\n', ' ').replace('\r', ' ').trim().replaceAll("\\s+", " ");
        if (clean.isEmpty()) return DEFAULT_BRAND_NAME;
        return clean.length() > 28 ? clean.substring(0, 28).trim() : clean;
    }

    public static String sanitizeSubtitle(String raw) {
        if (raw == null) return DEFAULT_VEHICLE_SUBTITLE;
        String clean = raw.replace('\n', ' ').replace('\r', ' ').trim().replaceAll("\\s+", " ");
        if (clean.isEmpty()) return DEFAULT_VEHICLE_SUBTITLE;
        return clean.length() > 36 ? clean.substring(0, 36).trim() : clean;
    }

    public static String sanitizeOemLabel(String raw) {
        if (raw == null) return DEFAULT_OEM_BUTTON_LABEL;
        String clean = raw.replace('\n', ' ').replace('\r', ' ').trim().replaceAll("\\s+", " ");
        if (clean.isEmpty()) return DEFAULT_OEM_BUTTON_LABEL;
        return clean.length() > 12 ? clean.substring(0, 12).trim() : clean;
    }

    public static String menuPrefix(String brandName) {
        String clean = sanitizeBrandName(brandName).toUpperCase(Locale.US);
        if (clean.length() <= 16) return clean;
        String firstWord = clean.split("\\s+")[0];
        if (firstWord.length() >= 3 && firstWord.length() <= 16) return firstWord;
        return clean.substring(0, 16).trim();
    }

    public static int normalizeAccentColor(int argb) {
        int rgb = argb & 0x00FFFFFF;
        int r = (rgb >> 16) & 0xFF;
        int g = (rgb >> 8) & 0xFF;
        int b = rgb & 0xFF;
        // Avoid completely invisible near-black accent colors on OLED dark theme
        if (r < 24 && g < 24 && b < 24) {
            return DEFAULT_ACCENT_COLOR;
        }
        return 0xFF000000 | rgb;
    }

    public static int parseHexColor(String raw, int fallback) {
        if (raw == null) return normalizeAccentColor(fallback);
        String s = raw.trim();
        if (s.startsWith("#")) s = s.substring(1);
        else if (s.startsWith("0x") || s.startsWith("0X")) s = s.substring(2);
        if (s.length() == 6) {
            try {
                int rgb = Integer.parseInt(s, 16);
                return normalizeAccentColor(0xFF000000 | rgb);
            } catch (NumberFormatException ignored) {
                return normalizeAccentColor(fallback);
            }
        }
        if (s.length() == 8) {
            try {
                long argb = Long.parseLong(s, 16);
                return normalizeAccentColor((int) argb);
            } catch (NumberFormatException ignored) {
                return normalizeAccentColor(fallback);
            }
        }
        return normalizeAccentColor(fallback);
    }

    public static String formatHexColor(int argb) {
        return String.format(Locale.US, "#%06X", normalizeAccentColor(argb) & 0x00FFFFFF);
    }

    private static int blend(int c1, int c2, float ratioC2) {
        float t = Math.max(0f, Math.min(1f, ratioC2));
        float inv = 1f - t;
        int r = Math.round(((c1 >> 16) & 0xFF) * inv + ((c2 >> 16) & 0xFF) * t);
        int g = Math.round(((c1 >> 8) & 0xFF) * inv + ((c2 >> 8) & 0xFF) * t);
        int b = Math.round((c1 & 0xFF) * inv + (c2 & 0xFF) * t);
        return 0xFF000000
                | (Math.max(0, Math.min(255, r)) << 16)
                | (Math.max(0, Math.min(255, g)) << 8)
                | Math.max(0, Math.min(255, b));
    }

    /** Brightened accent for headings & active badges on dark surfaces. */
    public static int brightAccent(int accent) {
        int base = normalizeAccentColor(accent);
        if (base == DEFAULT_ACCENT_COLOR) return 0xFFFF2A36;
        return blend(base, 0xFFFFFFFF, 0.18f);
    }

    /** Crisp highlight border tint for primary buttons & active tabs. */
    public static int borderAccent(int accent) {
        int base = normalizeAccentColor(accent);
        if (base == DEFAULT_ACCENT_COLOR) return 0xFFFF6B73;
        return blend(base, 0xFFFFFFFF, 0.36f);
    }

    /** Subtle dark surface fill for selected split-screen items & badges. */
    public static int darkTintAccent(int accent) {
        return blend(0xFF0D131F, normalizeAccentColor(accent), 0.26f);
    }

    /** Subtle day-mode surface fill for accented secondary buttons. */
    public static int lightTintAccent(int accent) {
        return blend(0xFFFFFFFF, normalizeAccentColor(accent), 0.14f);
    }

    /** Dark foreground ink for day-mode soft tinted buttons. */
    public static int darkInkAccent(int accent) {
        return blend(normalizeAccentColor(accent), 0xFF000000, 0.25f);
    }

    /** High-contrast foreground text color on top of solid accent backgrounds. */
    public static int onAccentTextColor(int accent) {
        int c = normalizeAccentColor(accent);
        double r = ((c >> 16) & 0xFF) / 255.0;
        double g = ((c >> 8) & 0xFF) / 255.0;
        double b = (c & 0xFF) / 255.0;
        double lum = 0.299 * r + 0.587 * g + 0.114 * b;
        return lum > 0.66 ? 0xFF0A0E17 : 0xFFFFFFFF;
    }

    public static String normalizeBootMediaMode(String mode) {
        if (mode == null) return MODE_SPLASH;
        String u = mode.trim().toUpperCase(Locale.US);
        if (MODE_CUSTOM.equals(u) || MODE_BUILTIN.equals(u) || MODE_OFF.equals(u) || MODE_SPLASH.equals(u)) {
            return u;
        }
        return MODE_SPLASH;
    }

    public static String normalizeBootMediaKind(String kind) {
        if (kind == null) return KIND_AUTO;
        String u = kind.trim().toUpperCase(Locale.US);
        if (KIND_VIDEO.equals(u) || KIND_IMAGE.equals(u) || KIND_AUTO.equals(u)) {
            return u;
        }
        return KIND_AUTO;
    }

    public static String normalizeBootMediaScale(String scale) {
        if (scale == null) return SCALE_CROP;
        String u = scale.trim().toUpperCase(Locale.US);
        return SCALE_FIT.equals(u) ? SCALE_FIT : SCALE_CROP;
    }

    public static int clampHoldMs(int ms) {
        return Math.max(MIN_HOLD_MS, Math.min(MAX_HOLD_MS, ms));
    }

    public static String detectMediaKindFromName(String filenameOrPath) {
        if (filenameOrPath == null) return "";
        String lower = filenameOrPath.trim().toLowerCase(Locale.US);
        int dot = lower.lastIndexOf('.');
        if (dot < 0 || dot == lower.length() - 1) return "";
        String ext = lower.substring(dot + 1);
        switch (ext) {
            case "mp4":
            case "m4v":
            case "mkv":
            case "webm":
            case "mov":
            case "3gp":
                return KIND_VIDEO;
            case "png":
            case "jpg":
            case "jpeg":
            case "webp":
            case "gif":
            case "bmp":
                return KIND_IMAGE;
            default:
                return "";
        }
    }

    public static String detectMediaKindFromMime(String mime) {
        if (mime == null) return "";
        String lower = mime.trim().toLowerCase(Locale.US);
        if (lower.startsWith("video/")) return KIND_VIDEO;
        if (lower.startsWith("image/")) return KIND_IMAGE;
        return "";
    }

    public static String resolveEffectiveKind(String storedKind, String pathOrName, String mime) {
        String norm = normalizeBootMediaKind(storedKind);
        if (KIND_VIDEO.equals(norm) || KIND_IMAGE.equals(norm)) return norm;
        String byName = detectMediaKindFromName(pathOrName);
        if (!byName.isEmpty()) return byName;
        return detectMediaKindFromMime(mime);
    }

    public static String sanitizeExtension(String filenameOrPath, String mime) {
        if (filenameOrPath != null) {
            String lower = filenameOrPath.trim().toLowerCase(Locale.US);
            int dot = lower.lastIndexOf('.');
            if (dot >= 0 && dot < lower.length() - 1) {
                String rawExt = lower.substring(dot + 1).replaceAll("[^a-z0-9]", "");
                if (!rawExt.isEmpty() && rawExt.length() <= 6 && !detectMediaKindFromName("x." + rawExt).isEmpty()) {
                    return rawExt;
                }
            }
        }
        if (mime != null) {
            String m = mime.trim().toLowerCase(Locale.US);
            if (m.contains("mp4")) return "mp4";
            if (m.contains("webm")) return "webm";
            if (m.contains("matroska") || m.contains("mkv")) return "mkv";
            if (m.contains("quicktime")) return "mov";
            if (m.contains("3gpp")) return "3gp";
            if (m.contains("gif")) return "gif";
            if (m.contains("webp")) return "webp";
            if (m.contains("png")) return "png";
            if (m.contains("jpeg") || m.contains("jpg")) return "jpg";
            if (m.contains("bmp")) return "bmp";
        }
        return "mp4";
    }

    public static String formatByteSize(long bytes) {
        if (bytes < 0) return "--";
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024L * 1024L) return String.format(Locale.US, "%.0f KB", bytes / 1024.0);
        return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0));
    }

    /**
     * Atomically writes an input stream into destDir/baseName.ext, enforcing a byte ceiling
     * and removing any stale baseName.* files on success.
     */
    public static File copyStreamBounded(
            InputStream in, File destDir, String baseName, String ext, long maxBytes) throws IOException {
        if (in == null) throw new IOException("Null input stream");
        if (!destDir.exists() && !destDir.mkdirs()) {
            throw new IOException("Could not create media directory: " + destDir);
        }
        String safeExt = (ext == null || ext.isEmpty()) ? "bin" : ext.replaceAll("[^a-zA-Z0-9]", "").toLowerCase(Locale.US);
        if (safeExt.isEmpty()) safeExt = "bin";

        File tmp = new File(destDir, baseName + ".tmp");
        File target = new File(destDir, baseName + "." + safeExt);
        long total = 0L;
        byte[] buf = new byte[16384];
        boolean success = false;
        try (FileOutputStream fos = new FileOutputStream(tmp, false)) {
            int n;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (maxBytes > 0 && total > maxBytes) {
                    throw new IOException("Media file exceeds maximum allowed size (" + formatByteSize(maxBytes) + ")");
                }
                fos.write(buf, 0, n);
            }
            fos.flush();
            if (total <= 0) {
                throw new IOException("Media file is empty");
            }
            success = true;
        } finally {
            if (!success) {
                // Clean up partial temp file
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        }

        // Remove older startup_media.* files (including previous target if extension differs)
        File[] existing = destDir.listFiles();
        if (existing != null) {
            for (File f : existing) {
                if (f == null || f.equals(tmp)) continue;
                String name = f.getName();
                if (name.startsWith(baseName + ".")) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
            }
        }
        if (!tmp.renameTo(target)) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw new IOException("Failed finalizing media file: " + target.getName());
        }
        return target;
    }
}
