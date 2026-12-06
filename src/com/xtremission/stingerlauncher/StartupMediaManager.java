package com.xtremission.stingerlauncher;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Environment;
import android.os.UserManager;
import android.provider.OpenableColumns;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Manages Direct-Boot-safe storage, local scanning, and resolution of custom startup media
 * (MP4/WebM/MKV/MOV video, animated GIF/WebP, or static PNG/JPG/WebP logos).
 *
 * Copying selected media into Device-Protected (DE) internal storage guarantees that cold-boot
 * animations play immediately at LOCKED_BOOT_COMPLETED before /sdcard or SAF URIs unlock.
 */
public final class StartupMediaManager {
    private static final String TAG = "StartupMedia";
    private static final String DIR_NAME = "boot_media";
    private static final String BASE_NAME = "startup_media";
    private static final int MAX_SCAN_RESULTS = 100;

    private StartupMediaManager() {}

    public static final class ImportResult {
        public final boolean ok;
        public final File file;
        public final String displayName;
        public final String kind;
        public final long sizeBytes;
        public final String error;

        private ImportResult(boolean ok, File file, String displayName, String kind, long sizeBytes, String error) {
            this.ok = ok;
            this.file = file;
            this.displayName = displayName;
            this.kind = kind;
            this.sizeBytes = sizeBytes;
            this.error = error;
        }

        public static ImportResult success(File file, String displayName, String kind) {
            return new ImportResult(true, file, displayName, kind, file.length(), null);
        }

        public static ImportResult failure(String error) {
            return new ImportResult(false, null, "", "", 0L, error);
        }
    }

    public static final class LocalMediaItem {
        public final File file;
        public final String displayName;
        public final String folderLabel;
        public final String kind;
        public final long sizeBytes;
        public final long lastModified;

        public LocalMediaItem(File file, String folderLabel, String kind) {
            this.file = file;
            this.displayName = file.getName();
            this.folderLabel = folderLabel;
            this.kind = kind;
            this.sizeBytes = file.length();
            this.lastModified = file.lastModified();
        }
    }

    public static File getDeMediaDir(Context ctx) {
        Context de = ctx.getApplicationContext().createDeviceProtectedStorageContext();
        return new File(de.getFilesDir(), DIR_NAME);
    }

    public static int getBuiltInBootVideoResId(Context ctx) {
        try {
            return ctx.getResources().getIdentifier("boot_loading", "raw", ctx.getPackageName());
        } catch (Exception e) {
            return 0;
        }
    }

    public static boolean hasBuiltInBootVideo(Context ctx) {
        return getBuiltInBootVideoResId(ctx) != 0;
    }

    public static void clearImportedMedia(Context ctx) {
        try {
            File dir = getDeMediaDir(ctx);
            File[] files = dir.listFiles();
            if (files != null) {
                for (File f : files) {
                    if (f != null && f.getName().startsWith(BASE_NAME + ".")) {
                        //noinspection ResultOfMethodCallIgnored
                        f.delete();
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "clearImportedMedia warning: " + e.getMessage());
        }
    }

    public static ImportResult importFromUri(Context ctx, Uri uri) {
        if (ctx == null || uri == null) return ImportResult.failure("No media selected");
        try {
            ContentResolver cr = ctx.getContentResolver();
            String mime = cr.getType(uri);
            String displayName = queryDisplayName(cr, uri);
            if (displayName == null || displayName.trim().isEmpty()) {
                String seg = uri.getLastPathSegment();
                if (seg != null && seg.contains("/")) seg = seg.substring(seg.lastIndexOf('/') + 1);
                displayName = (seg != null && !seg.trim().isEmpty()) ? seg.trim() : "custom_startup_media";
            }

            String kind = BrandTheme.resolveEffectiveKind(BrandTheme.KIND_AUTO, displayName, mime);
            if (kind.isEmpty()) {
                return ImportResult.failure("Unsupported file type (choose MP4, WebM, MKV, GIF, WebP, PNG, or JPG)");
            }

            String ext = BrandTheme.sanitizeExtension(displayName, mime);
            File destDir = getDeMediaDir(ctx);
            try (InputStream in = cr.openInputStream(uri)) {
                if (in == null) return ImportResult.failure("Could not open selected file");
                File saved = BrandTheme.copyStreamBounded(in, destDir, BASE_NAME, ext, BrandTheme.MAX_MEDIA_BYTES);
                Log.i(TAG, "Imported startup media from URI: " + displayName + " (" + kind + ", "
                        + BrandTheme.formatByteSize(saved.length()) + ") -> " + saved.getAbsolutePath());
                return ImportResult.success(saved, displayName, kind);
            }
        } catch (Exception e) {
            Log.e(TAG, "importFromUri failed", e);
            return ImportResult.failure(e.getMessage() != null ? e.getMessage() : "Import failed");
        }
    }

    public static ImportResult importFromFile(Context ctx, File src) {
        if (ctx == null || src == null) return ImportResult.failure("No file selected");
        if (!src.exists() || !src.isFile() || !src.canRead()) {
            return ImportResult.failure("File not readable: " + src.getName());
        }
        String kind = BrandTheme.detectMediaKindFromName(src.getName());
        if (kind.isEmpty()) {
            return ImportResult.failure("Unsupported media format: " + src.getName());
        }
        String ext = BrandTheme.sanitizeExtension(src.getName(), null);
        File destDir = getDeMediaDir(ctx);
        try (InputStream in = new FileInputStream(src)) {
            File saved = BrandTheme.copyStreamBounded(in, destDir, BASE_NAME, ext, BrandTheme.MAX_MEDIA_BYTES);
            Log.i(TAG, "Imported startup media from file: " + src.getAbsolutePath() + " -> " + saved.getAbsolutePath());
            return ImportResult.success(saved, src.getName(), kind);
        } catch (Exception e) {
            Log.e(TAG, "importFromFile failed", e);
            return ImportResult.failure(e.getMessage() != null ? e.getMessage() : "Copy failed");
        }
    }

    /**
     * Resolves the currently active custom startup media file. Works in Direct Boot (DE storage)
     * as well as external /sdcard paths edited directly in stinger_launcher.json.
     */
    public static File resolveCustomMediaFile(Context ctx, ConfigStore cfg) {
        if (ctx == null || cfg == null) return null;
        File deDir = getDeMediaDir(ctx);
        String configuredPath = (cfg.bootMediaPath != null) ? cfg.bootMediaPath.trim() : "";

        if (!configuredPath.isEmpty()) {
            File f = new File(configuredPath);
            if (f.exists() && f.isFile() && f.canRead() && f.length() > 0) {
                // If user pointed JSON at /sdcard/foo.mp4, cache a DE copy in background for next cold boot
                if (!isInsideDir(f, deDir) && isUserUnlocked(ctx)) {
                    cacheExternalAsync(ctx, f);
                }
                return f;
            }
        }

        // Fallback to any cached DE startup_media.* file (e.g. cold boot before /sdcard unlocks)
        return findCachedDeMedia(deDir);
    }

    private static File findCachedDeMedia(File deDir) {
        if (deDir == null || !deDir.exists()) return null;
        File[] files = deDir.listFiles();
        if (files == null) return null;
        for (File f : files) {
            if (f != null && f.isFile() && f.canRead() && f.length() > 0
                    && f.getName().startsWith(BASE_NAME + ".")
                    && !f.getName().endsWith(".tmp")) {
                return f;
            }
        }
        return null;
    }

    private static boolean isInsideDir(File file, File dir) {
        try {
            String fPath = file.getCanonicalPath();
            String dPath = dir.getCanonicalPath();
            return fPath.startsWith(dPath + File.separator);
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isUserUnlocked(Context ctx) {
        try {
            UserManager um = (UserManager) ctx.getSystemService(Context.USER_SERVICE);
            return um == null || um.isUserUnlocked();
        } catch (Exception e) {
            return false;
        }
    }

    private static void cacheExternalAsync(Context ctx, File externalFile) {
        final Context app = ctx.getApplicationContext();
        new Thread(() -> {
            try {
                File deDir = getDeMediaDir(app);
                File existing = findCachedDeMedia(deDir);
                if (existing != null && existing.length() == externalFile.length()) {
                    return;
                }
                importFromFile(app, externalFile);
            } catch (Exception e) {
                Log.w(TAG, "Background DE cache skipped: " + e.getMessage());
            }
        }, "StartupMediaCache").start();
    }

    private static String queryDisplayName(ContentResolver cr, Uri uri) {
        try (Cursor c = cr.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) return c.getString(idx);
            }
        } catch (Exception ignored) {}
        return null;
    }

    /**
     * Scans common /sdcard folders for video, animated GIF/WebP, and static image files
     * so head-unit users can pick custom boot media even without DocumentsUI.
     */
    public static List<LocalMediaItem> scanLocalMediaFiles() {
        List<LocalMediaItem> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        File extRoot = Environment.getExternalStorageDirectory();
        if (extRoot == null || !extRoot.exists()) return out;

        String[] subDirs = new String[]{
                "BootMedia", "Download", "Movies", "Pictures", "DCIM", ""
        };
        for (String sub : subDirs) {
            File dir = sub.isEmpty() ? extRoot : new File(extRoot, sub);
            if (!dir.exists() || !dir.isDirectory()) continue;
            String label = sub.isEmpty() ? "/sdcard" : ("/sdcard/" + sub);
            scanDir(dir, label, sub.isEmpty() ? 0 : 1, seen, out);
            if (out.size() >= MAX_SCAN_RESULTS) break;
        }

        Collections.sort(out, (a, b) -> Long.compare(b.lastModified, a.lastModified));
        return out;
    }

    private static void scanDir(File dir, String label, int depthRemaining, Set<String> seen, List<LocalMediaItem> out) {
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (out.size() >= MAX_SCAN_RESULTS) return;
            if (f == null || f.getName().startsWith(".")) continue;
            if (f.isDirectory()) {
                if (depthRemaining > 0 && !"Android".equalsIgnoreCase(f.getName())) {
                    scanDir(f, label + "/" + f.getName(), depthRemaining - 1, seen, out);
                }
                continue;
            }
            if (!f.isFile() || !f.canRead() || f.length() <= 0 || f.length() > BrandTheme.MAX_MEDIA_BYTES) continue;
            String kind = BrandTheme.detectMediaKindFromName(f.getName());
            if (kind.isEmpty()) continue;
            String key;
            try {
                key = f.getCanonicalPath();
            } catch (Exception e) {
                key = f.getAbsolutePath();
            }
            if (seen.add(key)) {
                out.add(new LocalMediaItem(f, label, kind));
            }
        }
    }
}
