package com.xtremission.stinger.navaudio;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioRecordingConfiguration;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Looper;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * Standalone Android 15 system-UID (app_process) AudioPolicy dynamic loopback capture daemon.
 *
 * Captures ONLY USAGE_ASSISTANCE_NAVIGATION_GUIDANCE (12) — or custom usages via
 * persist.stinger.alt_usages — at 48 kHz / 16-bit / Stereo via Android's built-in
 * remote_submix AudioPolicy mix, and streams 10 ms SALT-framed PCM packets over the
 * Linux abstract Unix socket "@stinger_nav_alt" into libstinger_alt_audio.so inside
 * sdCarplaySvc (which outputs them concurrently on CarPlay AltAudio streamType=101).
 *
 * Live runtime modes (via persist.stinger.alt_audio, polled every 1 s):
 *   0 = Disabled (unregisters AudioPolicy -> 100% stock Android routing immediately)
 *   1 = Dry-Run  (ROUTE_FLAG_LOOP_BACK_RENDER: captures PCM to shim AND still plays on Speaker)
 *   2 = Live     (ROUTE_FLAG_LOOP_BACK: peels Navigation off Media/Speaker onto CarPlay AltAudio)
 */
public final class NavAudioBridgeMain {
    private static final String TAG = "StingerNavCapture";
    private static final String SOCKET_NAME = "stinger_nav_alt";
    private static final String DISABLE_FILE = "/data/local/tmp/stinger_alt_audio_disable";

    private static final int MODE_DISABLED = 0;
    private static final int MODE_DRYRUN   = 1;
    private static final int MODE_LIVE     = 2;

    /* AudioMix route flags (android.media.audiopolicy.AudioMix) */
    private static final int ROUTE_FLAG_RENDER           = 0x1;
    private static final int ROUTE_FLAG_LOOP_BACK        = 0x2;
    private static final int ROUTE_FLAG_LOOP_BACK_RENDER = 0x3;

    /* Android internal audio device constants (AudioSystem) */
    private static final int DEVICE_OUT_BUS              = 0x01000000;
    private static final String SUBMIX_RENDER_ADDR       = "stinger_nav";

    /* AudioMixingRule.RULE_MATCH_ATTRIBUTE_USAGE */
    private static final int RULE_MATCH_ATTRIBUTE_USAGE  = 0x1;

    /* SALT wire protocol constants (must match alt_audio_proto.h) */
    private static final int PROTO_MAGIC     = 0x544C4153; // 'SALT'
    private static final int PROTO_VERSION   = 1;
    private static final int MSG_PCM_FRAME   = 1;
    private static final int MSG_HEARTBEAT   = 2;
    private static final int MSG_FLUSH_STOP  = 3;

    private static final int SAMPLE_RATE_HZ  = 48000;
    private static final int CHANNELS        = 2;
    private static final int FRAME_BYTES     = 1920; // 10 ms @ 48kHz stereo 16-bit

    /* Self-healing guard against SudingMediaFocusControl leaving suding.rplay.audio stuck at 3 (Voice) */
    private static final String PROP_RPLAY_AUDIO      = "suding.rplay.audio";
    private static final String PROP_MIC_PKG          = "sys.mpu.mic.pkg";
    private static final String PROP_VOICE_GUARD      = "persist.stinger.voice_guard";
    private static final String PROP_VOICE_GUARD_MS   = "persist.stinger.voice_guard_ms";
    private static final long VOICE_GUARD_DEFAULT_MS  = 3500L;
    private static final long VOICE_GUARD_COOLDOWN_MS = 5000L;
    private static final long VOICE_GUARD_SETTLE_MS   = 350L;

    static final class VoiceGuardState {
        private static final String[] SUDING_VOICE_PACKAGES = {
                "com.google.android.tts",
                "com.google.android.googlequicksearchbox",
                "com.google.android.inputmethod.latin",
                "com.aispeech.lyra.daemon",
                "com.atoto.speechtotext",
                "com.lindong.android.speech.program",
                "syntax.org.il.suzukitalk",
        };

        long stuckSinceMs = 0L;
        long lastRecoverMs = 0L;

        static boolean isVoiceLegitActive(int audioMode, int activeRecorderCount, String micPkg) {
            return (audioMode != AudioManager.MODE_NORMAL)
                    || (activeRecorderCount > 0)
                    || (micPkg != null && !micPkg.trim().isEmpty());
        }

        private static boolean isSudingVoicePackage(String entry) {
            if (entry == null || entry.isEmpty()) return false;
            int at = entry.lastIndexOf('@');
            String pkg = (at >= 0 && at + 1 < entry.length()) ? entry.substring(at + 1).trim() : entry.trim();
            for (String voicePkg : SUDING_VOICE_PACKAGES) {
                if (voicePkg.equals(pkg)) return true;
            }
            return false;
        }

        /**
         * Strips leaked Suding "voice" packages (such as com.google.android.tts left behind by
         * DesonAudioTrack) from AudioManager's rawAudioWriter string whenever no real call or
         * microphone recording is active. Without this, SudingMediaFocusControl.isVoicePackage()
         * slams suding.rplay.audio=3 (24 kHz Voice) on every subsequent app AudioTrack write.
         */
        static String sanitizeRawAudioWriter(String rawWriter, boolean voiceLegitActive) {
            if (rawWriter == null || rawWriter.isEmpty()) return "";
            if (voiceLegitActive) return rawWriter;
            String[] parts = rawWriter.split("&");
            StringBuilder sb = new StringBuilder(rawWriter.length());
            for (String part : parts) {
                String trimmed = part.trim();
                if (trimmed.isEmpty()) continue;
                if (isSudingVoicePackage(trimmed)) continue;
                if (sb.length() > 0) sb.append('&');
                sb.append(trimmed);
            }
            return sb.toString();
        }

        /**
         * Returns true when suding.rplay.audio has remained pinned at "3" (24 kHz Voice/Speech)
         * for at least [holdoffMs] while Android is in MODE_NORMAL with zero active mic recorders
         * and no active sys.mpu.mic.pkg owner (and outside recovery cooldown).
         */
        boolean shouldRecover(
                String rplayAudio,
                int audioMode,
                int activeRecorderCount,
                String micPkg,
                long nowMs,
                long holdoffMs,
                long cooldownMs) {
            if (!"3".equals(rplayAudio == null ? "" : rplayAudio.trim())) {
                stuckSinceMs = 0L;
                return false;
            }
            if (isVoiceLegitActive(audioMode, activeRecorderCount, micPkg)) {
                stuckSinceMs = 0L;
                return false;
            }
            if (lastRecoverMs > 0L && (nowMs - lastRecoverMs) < cooldownMs) {
                return false;
            }
            if (stuckSinceMs == 0L) {
                stuckSinceMs = nowMs;
                return false;
            }
            if ((nowMs - stuckSinceMs) >= holdoffMs) {
                stuckSinceMs = 0L;
                lastRecoverMs = nowMs;
                return true;
            }
            return false;
        }
    }

    private static volatile boolean sRunning = true;

    private static AudioManager sAudioManager;
    private static Method sGetRawAudioWriterMethod;
    private static Method sSetRawAudioWriterMethod;
    private static boolean sRawAudioWriterLookupDone = false;
    private static final VoiceGuardState sVoiceGuard = new VoiceGuardState();
    private static Object sActivePolicy;
    private static AudioRecord sActiveRecord;
    private static LocalSocket sSocket;
    private static OutputStream sOut;

    public static void main(String[] args) {
        Log.i(TAG, "Starting StingerNavCapture (Android 15 AudioPolicy -> CarPlay AltAudio)");

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            sRunning = false;
            sendControlSafe(MSG_FLUSH_STOP);
            closeSocket();
            teardownPolicy();
            Log.i(TAG, "StingerNavCapture stopped cleanly");
        }, "stinger-nav-shutdown"));

        try {
            if (Looper.getMainLooper() == null) {
                Looper.prepareMainLooper();
            }
            final Context sysCtx = obtainSystemContext();
            if (sysCtx == null) {
                Log.e(TAG, "Failed to obtain system Context via ActivityThread.systemMain()");
                return;
            }

            // Run worker loop on a dedicated thread so the Main Looper stays free for AudioPolicy callbacks
            Thread worker = new Thread(() -> runWorkerLoop(sysCtx), "stinger-nav-worker");
            worker.setPriority(Thread.MAX_PRIORITY - 1);
            worker.start();

            Looper.loop();
        } catch (Throwable t) {
            Log.e(TAG, "Fatal startup error in StingerNavCapture", t);
        }
    }

    private static void runWorkerLoop(Context ctx) {
        sAudioManager = waitForAudioManager(ctx);
        if (sAudioManager == null) {
            Log.e(TAG, "AudioManager unavailable; exiting worker");
            return;
        }

        int registeredMode = MODE_DISABLED;
        String registeredUsages = "";
        int registeredNoRec = -1;
        byte[] pcmBuf = new byte[FRAME_BYTES];
        byte[] pktBuf = new byte[16 + FRAME_BYTES];
        long lastPropPollMs = 0L;
        long lastVoiceGuardPollMs = 0L;
        long lastConnectAttemptMs = 0L;
        long lastHeartbeatMs = 0L;

        while (sRunning) {
            long now = System.currentTimeMillis();
            if (now - lastVoiceGuardPollMs >= 250L) {
                lastVoiceGuardPollMs = now;
                pollVoiceStuckGuard(now);
            }
            if (now - lastPropPollMs >= 1000L || registeredMode == MODE_DISABLED) {
                lastPropPollMs = now;
                int desiredMode = readDesiredMode();
                String desiredUsages = getSysProp("persist.stinger.alt_usages", "12");
                int desiredNoRec = "0".equals(getSysProp("persist.stinger.alt_no_record", "1").trim()) ? 0 : 1;

                if (desiredMode != registeredMode || !desiredUsages.equals(registeredUsages) || desiredNoRec != registeredNoRec) {
                    Log.i(TAG, "Mode/usages changed: mode " + registeredMode + " -> " + desiredMode
                            + " usages=" + desiredUsages + " noRecord=" + desiredNoRec);
                    sendControlSafe(MSG_FLUSH_STOP);
                    teardownPolicy();
                    registeredMode = MODE_DISABLED;
                    registeredUsages = desiredUsages;
                    registeredNoRec = desiredNoRec;

                    if (desiredMode == MODE_DRYRUN || desiredMode == MODE_LIVE) {
                        int routeFlags = (desiredMode == MODE_LIVE)
                                ? ROUTE_FLAG_LOOP_BACK
                                : ROUTE_FLAG_LOOP_BACK_RENDER;
                        if (setupPolicy(ctx, routeFlags, parseUsages(desiredUsages), desiredNoRec != 0)) {
                            registeredMode = desiredMode;
                        } else {
                            sleepQuiet(2000L);
                            continue;
                        }
                    }
                }
            }

            if (registeredMode == MODE_DISABLED) {
                closeSocket();
                sleepQuiet(1000L);
                continue;
            }

            // In HAL-tap mode (noRecord=1), audio.r_submix.default.so streams PCM directly
            // to @stinger_nav_alt without ever calling AudioRecord.startRecording()
            // (so RecordingActivityMonitor / SudingMediaFocusControl never hijacks Voice channel).
            if (registeredNoRec != 0 || sActiveRecord == null) {
                sleepQuiet(250L);
                continue;
            }

            // Ensure socket connection to libstinger_alt_audio.so inside sdCarplaySvc
            if (sOut == null && (now - lastConnectAttemptMs) >= 1000L) {
                lastConnectAttemptMs = now;
                connectSocket();
            }

            int n = 0;
            try {
                n = sActiveRecord.read(pcmBuf, 0, FRAME_BYTES, AudioRecord.READ_BLOCKING);
            } catch (Throwable t) {
                Log.w(TAG, "AudioRecord.read failed: " + t.getMessage());
                teardownPolicy();
                registeredMode = MODE_DISABLED;
                sleepQuiet(1000L);
                continue;
            }

            if (n <= 0) {
                if (sOut != null && (now - lastHeartbeatMs) >= 250L) {
                    lastHeartbeatMs = now;
                    sendControlSafe(MSG_HEARTBEAT);
                }
                sleepQuiet(10L);
                continue;
            }

            if (sOut != null) {
                // Guarantee stereo 16-bit frame alignment (multiple of 4 bytes)
                int aligned = n & ~3;
                if (aligned > 0) {
                    packHeader(pktBuf, MSG_PCM_FRAME, SAMPLE_RATE_HZ, CHANNELS, aligned);
                    System.arraycopy(pcmBuf, 0, pktBuf, 16, aligned);
                    try {
                        sOut.write(pktBuf, 0, 16 + aligned);
                    } catch (IOException e) {
                        Log.w(TAG, "Socket write failed (" + e.getMessage() + "); will reconnect");
                        closeSocket();
                    }
                }
            }
        }

        sendControlSafe(MSG_FLUSH_STOP);
        closeSocket();
        teardownPolicy();
    }

    private static Context obtainSystemContext() throws Exception {
        Class<?> atCls = Class.forName("android.app.ActivityThread");
        try {
            Method initMainline = atCls.getDeclaredMethod("initializeMainlineModules");
            initMainline.setAccessible(true);
            initMainline.invoke(null);
        } catch (Throwable ignored) {
            // Optional on some ROMs
        }
        Method sysMain = atCls.getDeclaredMethod("systemMain");
        sysMain.setAccessible(true);
        Object at = sysMain.invoke(null);
        Method getSysCtx = atCls.getDeclaredMethod("getSystemContext");
        getSysCtx.setAccessible(true);
        return (Context) getSysCtx.invoke(at);
    }

    private static AudioManager waitForAudioManager(Context ctx) {
        for (int i = 0; i < 60 && sRunning; i++) {
            try {
                AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
                if (am != null) return am;
            } catch (Throwable ignored) {
            }
            sleepQuiet(500L);
        }
        return null;
    }

    private static boolean setupPolicy(Context ctx, int routeFlags, List<Integer> usages, boolean noRecord) {
        try {
            Class<?> ruleCls = Class.forName("android.media.audiopolicy.AudioMixingRule");
            Class<?> ruleBuilderCls = Class.forName("android.media.audiopolicy.AudioMixingRule$Builder");
            Object ruleBuilder = ruleBuilderCls.getDeclaredConstructor().newInstance();
            Method addRule = ruleBuilderCls.getMethod("addRule", AudioAttributes.class, int.class);

            for (int usage : usages) {
                AudioAttributes attr = new AudioAttributes.Builder()
                        .setUsage(usage)
                        .build();
                addRule.invoke(ruleBuilder, attr, RULE_MATCH_ATTRIBUTE_USAGE);
            }
            Object rule = ruleBuilderCls.getMethod("build").invoke(ruleBuilder);

            Class<?> mixCls = Class.forName("android.media.audiopolicy.AudioMix");
            Class<?> mixBuilderCls = Class.forName("android.media.audiopolicy.AudioMix$Builder");
            Constructor<?> mixBuilderCtor = mixBuilderCls.getConstructor(ruleCls);
            Object mixBuilder = mixBuilderCtor.newInstance(rule);

            AudioFormat fmt = new AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE_HZ)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build();
            mixBuilderCls.getMethod("setFormat", AudioFormat.class).invoke(mixBuilder, fmt);

            int effectiveFlags = routeFlags;
            if (noRecord) {
                // Dedicated attached REMOTE_SUBMIX output port ("stinger_nav") opened at boot
                // via r_submix_audio_policy_configuration.xml -> ZERO AudioRecord needed!
                effectiveFlags = ROUTE_FLAG_RENDER;
                mixBuilderCls.getMethod("setRouteFlags", int.class).invoke(mixBuilder, effectiveFlags);
                Method setDev = mixBuilderCls.getDeclaredMethod("setDevice", int.class, String.class);
                setDev.setAccessible(true);
                setDev.invoke(mixBuilder, DEVICE_OUT_BUS, SUBMIX_RENDER_ADDR);
            } else {
                mixBuilderCls.getMethod("setRouteFlags", int.class).invoke(mixBuilder, effectiveFlags);
            }
            Object mix = mixBuilderCls.getMethod("build").invoke(mixBuilder);

            Class<?> policyCls = Class.forName("android.media.audiopolicy.AudioPolicy");
            Class<?> policyBuilderCls = Class.forName("android.media.audiopolicy.AudioPolicy$Builder");
            Object policyBuilder = policyBuilderCls.getConstructor(Context.class).newInstance(ctx);
            policyBuilderCls.getMethod("addMix", mixCls).invoke(policyBuilder, mix);
            policyBuilderCls.getMethod("setLooper", Looper.class).invoke(policyBuilder, Looper.getMainLooper());
            Object policy = policyBuilderCls.getMethod("build").invoke(policyBuilder);

            Method regMethod = AudioManager.class.getMethod("registerAudioPolicy", policyCls);
            int status = (Integer) regMethod.invoke(sAudioManager, policy);
            if (status != 0) {
                Log.e(TAG, "registerAudioPolicy failed with status=" + status);
                return false;
            }

            if (noRecord) {
                sActivePolicy = policy;
                sActiveRecord = null;
                Log.i(TAG, "AudioPolicy REGISTERED in ROUTE_FLAG_RENDER REMOTE_SUBMIX mode (flags=0x"
                        + Integer.toHexString(effectiveFlags) + " usages=" + usages + " addr=" + SUBMIX_RENDER_ADDR + ")");
                return true;
            }

            Method createSink = policyCls.getMethod("createAudioRecordSink", mixCls);
            AudioRecord rec = (AudioRecord) createSink.invoke(policy, mix);
            if (rec == null || rec.getState() != AudioRecord.STATE_INITIALIZED) {
                Log.e(TAG, "createAudioRecordSink failed or uninitialized");
                unregisterPolicyRaw(policy);
                return false;
            }

            rec.startRecording();
            sActivePolicy = policy;
            sActiveRecord = rec;
            Log.i(TAG, "AudioPolicy REGISTERED (routeFlags=0x" + Integer.toHexString(effectiveFlags)
                    + " usages=" + usages + " rate=" + SAMPLE_RATE_HZ + " ch=" + CHANNELS + ")");
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "setupPolicy failed: " + t.getClass().getSimpleName() + ": " + t.getMessage(), t);
            teardownPolicy();
            return false;
        }
    }

    private static void teardownPolicy() {
        AudioRecord rec = sActiveRecord;
        sActiveRecord = null;
        if (rec != null) {
            try {
                rec.stop();
            } catch (Throwable ignored) {
            }
            try {
                rec.release();
            } catch (Throwable ignored) {
            }
        }
        Object policy = sActivePolicy;
        sActivePolicy = null;
        if (policy != null) {
            unregisterPolicyRaw(policy);
            Log.i(TAG, "AudioPolicy UNREGISTERED (restored stock routing)");
        }
    }

    private static void unregisterPolicyRaw(Object policy) {
        if (sAudioManager == null || policy == null) return;
        try {
            Class<?> policyCls = Class.forName("android.media.audiopolicy.AudioPolicy");
            Method unreg = AudioManager.class.getMethod("unregisterAudioPolicy", policyCls);
            unreg.invoke(sAudioManager, policy);
        } catch (Throwable t) {
            try {
                Class<?> policyCls = Class.forName("android.media.audiopolicy.AudioPolicy");
                Method unregAsync = AudioManager.class.getMethod("unregisterAudioPolicyAsync", policyCls);
                unregAsync.invoke(sAudioManager, policy);
            } catch (Throwable ignored) {
            }
        }
    }

    private static void connectSocket() {
        closeSocket();
        try {
            LocalSocket sock = new LocalSocket(LocalSocket.SOCKET_STREAM);
            sock.connect(new LocalSocketAddress(SOCKET_NAME, LocalSocketAddress.Namespace.ABSTRACT));
            sock.setSoTimeout(500);
            sSocket = sock;
            sOut = sock.getOutputStream();
            Log.i(TAG, "Connected to @" + SOCKET_NAME);
        } catch (IOException e) {
            closeSocket();
        }
    }

    private static void closeSocket() {
        OutputStream out = sOut;
        sOut = null;
        if (out != null) {
            try {
                out.close();
            } catch (IOException ignored) {
            }
        }
        LocalSocket sock = sSocket;
        sSocket = null;
        if (sock != null) {
            try {
                sock.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static void sendControlSafe(int msgType) {
        OutputStream out = sOut;
        if (out == null) return;
        try {
            byte[] hdr = new byte[16];
            packHeader(hdr, msgType, SAMPLE_RATE_HZ, CHANNELS, 0);
            out.write(hdr);
        } catch (IOException e) {
            closeSocket();
        }
    }

    static void packHeader(byte[] out, int msgType, int sampleRate, int channels, int payloadBytes) {
        putLe32(out, 0, PROTO_MAGIC);
        putLe16(out, 4, PROTO_VERSION);
        putLe16(out, 6, msgType);
        putLe32(out, 8, sampleRate);
        putLe16(out, 12, channels);
        putLe16(out, 14, payloadBytes);
    }

    private static void putLe16(byte[] dst, int off, int v) {
        dst[off]     = (byte) (v & 0xFF);
        dst[off + 1] = (byte) ((v >>> 8) & 0xFF);
    }

    private static void putLe32(byte[] dst, int off, int v) {
        dst[off]     = (byte) (v & 0xFF);
        dst[off + 1] = (byte) ((v >>> 8) & 0xFF);
        dst[off + 2] = (byte) ((v >>> 16) & 0xFF);
        dst[off + 3] = (byte) ((v >>> 24) & 0xFF);
    }

    private static int readDesiredMode() {
        if (new File(DISABLE_FILE).exists()) {
            return MODE_DISABLED;
        }
        String raw = getSysProp("persist.stinger.alt_audio", String.valueOf(MODE_DRYRUN)).trim();
        try {
            int m = Integer.parseInt(raw);
            if (m < MODE_DISABLED) return MODE_DISABLED;
            if (m > MODE_LIVE) return MODE_LIVE;
            return m;
        } catch (NumberFormatException e) {
            return MODE_DRYRUN;
        }
    }

    private static List<Integer> parseUsages(String csv) {
        List<Integer> out = new ArrayList<>();
        if (csv != null) {
            for (String part : csv.split(",")) {
                String t = part.trim();
                if (!t.isEmpty()) {
                    try {
                        int u = Integer.parseInt(t);
                        if (u > 0 && !out.contains(u)) out.add(u);
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
        }
        if (out.isEmpty()) {
            out.add(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE);
        }
        return out;
    }

    private static void pollVoiceStuckGuard(long nowMs) {
        if (sAudioManager == null) return;
        if ("0".equals(getSysProp(PROP_VOICE_GUARD, "1").trim())) {
            sVoiceGuard.stuckSinceMs = 0L;
            return;
        }
        String rplay = getSysProp(PROP_RPLAY_AUDIO, "").trim();
        int mode = AudioManager.MODE_NORMAL;
        int activeRecs = 0;
        try {
            mode = sAudioManager.getMode();
            List<AudioRecordingConfiguration> recs = sAudioManager.getActiveRecordingConfigurations();
            if (recs != null) activeRecs = recs.size();
        } catch (Throwable t) {
            Log.w(TAG, "VoiceGuard AudioManager query failed: " + t.getMessage());
            return;
        }
        String micPkg = getSysProp(PROP_MIC_PKG, "").trim();
        boolean voiceLegitActive = VoiceGuardState.isVoiceLegitActive(mode, activeRecs, micPkg);

        // Proactively purge leaked voice/TTS entries (e.g. "4784@com.google.android.tts") from
        // AudioManager.rawAudioWriter so SudingMediaFocusControl never misclassifies normal app
        // AudioTrack writes as a Voice session and slams suding.rplay.audio=3.
        if (!voiceLegitActive) {
            String rawWriter = getRawAudioWriter();
            if (rawWriter != null && !rawWriter.isEmpty()) {
                String sanitized = VoiceGuardState.sanitizeRawAudioWriter(rawWriter, false);
                if (!rawWriter.equals(sanitized)) {
                    if (setRawAudioWriter(sanitized)) {
                        Log.w(TAG, "VoiceGuard: purged stale voice entry from rawAudioWriter: \""
                                + rawWriter + "\" -> \"" + sanitized + "\"");
                    }
                }
            }
        }

        long holdoffMs = readLongProp(PROP_VOICE_GUARD_MS, VOICE_GUARD_DEFAULT_MS, 1000L, 30000L);

        if (sVoiceGuard.shouldRecover(rplay, mode, activeRecs, micPkg, nowMs, holdoffMs, VOICE_GUARD_COOLDOWN_MS)) {
            Log.w(TAG, "VoiceGuard: suding.rplay.audio stuck at 3 with no active recorder/call for >="
                    + holdoffMs + " ms; bouncing 0 -> 1 to restore 48 kHz Media");
            if (!setSysProp(PROP_RPLAY_AUDIO, "0")) {
                Log.e(TAG, "VoiceGuard: failed to set suding.rplay.audio=0");
                return;
            }
            sleepQuiet(VOICE_GUARD_SETTLE_MS);
            // Re-check that no new call/voice recording started during settle window
            try {
                int postMode = sAudioManager.getMode();
                List<AudioRecordingConfiguration> postRecs = sAudioManager.getActiveRecordingConfigurations();
                boolean stillIdle = (postMode == AudioManager.MODE_NORMAL)
                        && (postRecs == null || postRecs.isEmpty())
                        && getSysProp(PROP_MIC_PKG, "").trim().isEmpty();
                if (stillIdle && "0".equals(getSysProp(PROP_RPLAY_AUDIO, "").trim())) {
                    setSysProp(PROP_RPLAY_AUDIO, "1");
                    Log.i(TAG, "VoiceGuard: restored suding.rplay.audio=1 (48 kHz Media)");
                }
            } catch (Throwable t) {
                Log.w(TAG, "VoiceGuard post-settle check failed: " + t.getMessage());
            }
        }
    }

    private static void ensureRawAudioWriterMethods() {
        if (sRawAudioWriterLookupDone || sAudioManager == null) return;
        sRawAudioWriterLookupDone = true;
        try {
            sGetRawAudioWriterMethod = AudioManager.class.getMethod("getRawAudioWriter");
            sSetRawAudioWriterMethod = AudioManager.class.getMethod("setRawAudioWriter", String.class);
        } catch (Throwable t) {
            Log.i(TAG, "AudioManager.get/setRawAudioWriter unavailable on this ROM: " + t.getMessage());
            sGetRawAudioWriterMethod = null;
            sSetRawAudioWriterMethod = null;
        }
    }

    private static String getRawAudioWriter() {
        ensureRawAudioWriterMethods();
        if (sGetRawAudioWriterMethod == null || sAudioManager == null) return null;
        try {
            Object v = sGetRawAudioWriterMethod.invoke(sAudioManager);
            return v != null ? v.toString() : "";
        } catch (Throwable t) {
            Log.w(TAG, "VoiceGuard getRawAudioWriter failed: " + t.getMessage());
            return null;
        }
    }

    private static boolean setRawAudioWriter(String value) {
        ensureRawAudioWriterMethods();
        if (sSetRawAudioWriterMethod == null || sAudioManager == null) return false;
        try {
            sSetRawAudioWriterMethod.invoke(sAudioManager, value == null ? "" : value);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "VoiceGuard setRawAudioWriter failed: " + t.getMessage());
            return false;
        }
    }

    private static long readLongProp(String key, long defVal, long minVal, long maxVal) {
        try {
            long v = Long.parseLong(getSysProp(key, String.valueOf(defVal)).trim());
            if (v < minVal) return minVal;
            if (v > maxVal) return maxVal;
            return v;
        } catch (NumberFormatException e) {
            return defVal;
        }
    }

    private static String getSysProp(String key, String defVal) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Method get = sp.getMethod("get", String.class, String.class);
            String val = (String) get.invoke(null, key, defVal);
            return (val == null || val.isEmpty()) ? defVal : val;
        } catch (Throwable t) {
            return defVal;
        }
    }

    private static boolean setSysProp(String key, String val) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Method set = sp.getMethod("set", String.class, String.class);
            set.invoke(null, key, val);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "SystemProperties.set(" + key + ") failed: " + t.getMessage());
            return false;
        }
    }

    private static void sleepQuiet(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }
}
