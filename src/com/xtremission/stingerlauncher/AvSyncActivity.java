package com.xtremission.stingerlauncher;

import android.app.Activity;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTimestamp;
import android.media.AudioTrack;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Choreographer;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.nio.charset.StandardCharsets;

/**
 * Interactive system-wide AV Sync Metronome & Calibration Slider (800x480 automotive layout).
 *
 * Drives a sample-accurate 48 kHz stereo woodblock/click AudioTrack (USAGE_MEDIA / CONTENT_TYPE_MOVIE)
 * and renders a 60 Hz pendulum + center flash synchronized directly to AudioTrack.getTimestamp() —
 * the exact presentation clock used by YouTube, Netflix, Plex, Chrome, ExoPlayer, and MediaPlayer.
 *
 * Adjusting the slider writes the offset (ms) live to /data/local/tmp/stinger_avsync_ms, which
 * stinger_audio_avsync.so reads within 50 ms inside vendor.audio-hal to shift Android's reported
 * presentation latency system-wide without restarting playback or rebooting.
 */
public class AvSyncActivity extends Activity implements Choreographer.FrameCallback {

    public static final String OFFSET_FILE_PATH = "/data/local/tmp/stinger_avsync_ms";
    private static final int MIN_MS = -200;
    private static final int MAX_MS = 700;
    private static final int STEP_MS = 5;
    private static final int SAMPLE_RATE = 48000;

    private int offsetMs = 0;
    private int bpm = 60; // 60 BPM (1000 ms/beat) or 90 BPM (667 ms/beat)
    private int brandAccentBright = BrandTheme.brightAccent(BrandTheme.DEFAULT_ACCENT_COLOR);
    private String brandPrefix = BrandTheme.menuPrefix(BrandTheme.DEFAULT_BRAND_NAME);
    private volatile boolean playing = true;
    private volatile long totalFramesWritten = 0;

    private AudioTrack audioTrack;
    private Thread audioThread;
    private final AudioTimestamp ts = new AudioTimestamp();
    private boolean hasValidTs = false;
    private long lastTsFrame = 0;
    private long lastTsNano = 0;
    private int measuredPipeMs = 0;

    private MetronomeView metroView;
    private TextView tvOffsetVal;
    private TextView tvTelemetry;
    private TextView btnPlayPause;
    private TextView btnBpm;
    private SeekBar seekBar;
    private boolean updatingSeek = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        ConfigStore cfg = ConfigStore.load(this);
        brandAccentBright = cfg.getAccentBright();
        brandPrefix = cfg.getBrandMenuPrefix();
        offsetMs = readOffsetMs();
        buildUi();
        syncControlsFromOffset();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (playing) {
            startAudioEngine();
        }
        Choreographer.getInstance().postFrameCallback(this);
    }

    @Override
    protected void onPause() {
        Choreographer.getInstance().removeFrameCallback(this);
        stopAudioEngine();
        super.onPause();
    }

    private int px(int dp) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, dp, getResources().getDisplayMetrics()));
    }

    public static int readOffsetMs() {
        File f = new File(OFFSET_FILE_PATH);
        if (f.exists() && f.canRead()) {
            try (BufferedReader br = new BufferedReader(new FileReader(f))) {
                String line = br.readLine();
                if (line != null) {
                    int v = Integer.parseInt(line.trim());
                    return Math.max(MIN_MS, Math.min(MAX_MS, v));
                }
            } catch (Exception ignored) {}
        }
        return 0;
    }

    private boolean writeOffsetMs(int ms) {
        int clamped = Math.max(MIN_MS, Math.min(MAX_MS, ms));
        offsetMs = clamped;
        try (FileOutputStream fos = new FileOutputStream(OFFSET_FILE_PATH, false)) {
            fos.write((clamped + "\n").getBytes(StandardCharsets.UTF_8));
            fos.flush();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private void applyOffset(int newMs) {
        int clamped = Math.max(MIN_MS, Math.min(MAX_MS, newMs));
        // Snap to 5 ms increments
        clamped = Math.round(clamped / (float) STEP_MS) * STEP_MS;
        boolean ok = writeOffsetMs(clamped);
        syncControlsFromOffset();
        if (!ok) {
            Toast.makeText(this, "Cannot write " + OFFSET_FILE_PATH, Toast.LENGTH_SHORT).show();
        }
    }

    private void syncControlsFromOffset() {
        if (tvOffsetVal != null) {
            String sign = offsetMs > 0 ? "+" : "";
            tvOffsetVal.setText(sign + offsetMs + " ms");
            tvOffsetVal.setTextColor(offsetMs == 0 ? 0xFF94A3B8 : 0xFF38BDF8);
        }
        if (seekBar != null) {
            updatingSeek = true;
            seekBar.setProgress((offsetMs - MIN_MS) / STEP_MS);
            updatingSeek = false;
        }
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF090D16);
        root.setPadding(px(16), px(12), px(16), px(10));

        // Top Header Row
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(0, 0, 0, px(8));

        TextView title = new TextView(this);
        title.setText(brandPrefix + " AV SYNC CALIBRATOR");
        title.setTextColor(brandAccentBright);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(title, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        tvTelemetry = new TextView(this);
        tvTelemetry.setText("Lag: -- ms | 60 BPM");
        tvTelemetry.setTextColor(0xFF94A3B8);
        tvTelemetry.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        tvTelemetry.setTypeface(Typeface.MONOSPACE);
        header.addView(tvTelemetry);

        root.addView(header);

        // Visual Metronome Canvas (sweeping pendulum + center hit flash)
        metroView = new MetronomeView(this, brandAccentBright);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        mlp.setMargins(0, px(2), 0, px(8));
        root.addView(metroView, mlp);

        // Value + Hint row
        LinearLayout infoRow = new LinearLayout(this);
        infoRow.setOrientation(LinearLayout.HORIZONTAL);
        infoRow.setGravity(Gravity.CENTER_VERTICAL);
        infoRow.setPadding(px(4), 0, px(4), px(6));

        tvOffsetVal = new TextView(this);
        tvOffsetVal.setText("0 ms");
        tvOffsetVal.setTextColor(0xFF38BDF8);
        tvOffsetVal.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f);
        tvOffsetVal.setTypeface(Typeface.DEFAULT_BOLD);
        infoRow.addView(tvOffsetVal, new LinearLayout.LayoutParams(px(160), LinearLayout.LayoutParams.WRAP_CONTENT));

        TextView hint = new TextView(this);
        hint.setText("Audio late behind flash? Increase (+ms) until flash & speaker click lock together.");
        hint.setTextColor(0xFFCBD5E1);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        infoRow.addView(hint, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(infoRow);

        // Slider + Fine Step Buttons Row
        LinearLayout sliderRow = new LinearLayout(this);
        sliderRow.setOrientation(LinearLayout.HORIZONTAL);
        sliderRow.setGravity(Gravity.CENTER_VERTICAL);
        sliderRow.setPadding(0, px(2), 0, px(10));

        sliderRow.addView(makeStepBtn("-25", v -> applyOffset(offsetMs - 25)));
        sliderRow.addView(makeStepBtn("-5", v -> applyOffset(offsetMs - 5)));

        seekBar = new SeekBar(this);
        seekBar.setMax((MAX_MS - MIN_MS) / STEP_MS);
        seekBar.setPadding(px(14), px(8), px(14), px(8));
        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                if (!updatingSeek && fromUser) {
                    applyOffset(MIN_MS + progress * STEP_MS);
                }
            }
            @Override public void onStartTrackingTouch(SeekBar sb) {}
            @Override public void onStopTrackingTouch(SeekBar sb) {}
        });
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0, px(46), 1f);
        slp.setMargins(px(6), 0, px(6), 0);
        sliderRow.addView(seekBar, slp);

        sliderRow.addView(makeStepBtn("+5", v -> applyOffset(offsetMs + 5)));
        sliderRow.addView(makeStepBtn("+25", v -> applyOffset(offsetMs + 25)));
        root.addView(sliderRow);

        // Bottom Controls Row
        LinearLayout bottomRow = new LinearLayout(this);
        bottomRow.setOrientation(LinearLayout.HORIZONTAL);

        btnPlayPause = makeActionBtn("⏸ Pause", 0xFF1DB954, Color.WHITE, v -> {
            playing = !playing;
            if (playing) {
                startAudioEngine();
                btnPlayPause.setText("⏸ Pause");
            } else {
                stopAudioEngine();
                btnPlayPause.setText("▶ Play");
            }
        });
        bottomRow.addView(btnPlayPause);

        btnBpm = makeActionBtn("60 BPM", 0xFF232F44, Color.WHITE, v -> {
            bpm = (bpm == 60) ? 90 : 60;
            btnBpm.setText(bpm + " BPM");
            if (playing) {
                stopAudioEngine();
                startAudioEngine();
            }
        });
        bottomRow.addView(btnBpm);

        bottomRow.addView(makeActionBtn("Reset 0 ms", 0xFF232F44, 0xFFFCA5A5, v -> applyOffset(0)));
        bottomRow.addView(makeActionBtn("✓ Save & Close", 0xFF2563EB, Color.WHITE, v -> finish()));
        root.addView(bottomRow);

        setContentView(root);
    }

    private TextView makeStepBtn(String label, View.OnClickListener click) {
        TextView tv = new TextView(this);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(px(62), px(48));
        lp.setMargins(px(3), 0, px(3), 0);
        tv.setLayoutParams(lp);
        tv.setText(label);
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setGravity(Gravity.CENTER);
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(0xFF1E293B);
        gd.setCornerRadius(px(8));
        gd.setStroke(px(1), 0xFF475569);
        tv.setBackground(gd);
        tv.setOnClickListener(click);
        return tv;
    }

    private TextView makeActionBtn(String label, int bgCol, int txtCol, View.OnClickListener click) {
        TextView tv = new TextView(this);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, px(48), 1f);
        lp.setMargins(px(4), 0, px(4), 0);
        tv.setLayoutParams(lp);
        tv.setText(label);
        tv.setTextColor(txtCol);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setGravity(Gravity.CENTER);
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(bgCol);
        gd.setCornerRadius(px(10));
        gd.setStroke(px(1), 0x44FFFFFF);
        tv.setBackground(gd);
        tv.setOnClickListener(click);
        return tv;
    }

    private synchronized void startAudioEngine() {
        stopAudioEngine();
        hasValidTs = false;
        totalFramesWritten = 0;

        final int beatFrames = (int) Math.round(SAMPLE_RATE * (60.0 / bpm));
        int minBuf = AudioTrack.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        int bufBytes = Math.max(minBuf * 2, 16384);

        AudioTrack track = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build())
                .setAudioFormat(new AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build())
                .setBufferSizeInBytes(bufBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build();

        audioTrack = track;
        track.play();

        // Pre-synthesize two crisp 15 ms percussive clicks (1500 Hz accent, 1000 Hz regular)
        final int clickFrames = (SAMPLE_RATE * 15) / 1000; // 720 frames
        final short[] accentClick = synthClick(clickFrames, 1500.0);
        final short[] normalClick = synthClick(clickFrames, 1000.0);

        final int chunkFrames = 480; // 10 ms chunks
        final short[] chunkBuf = new short[chunkFrames * 2];

        audioThread = new Thread(() -> {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO);
            long frameCursor = 0;
            while (playing && !Thread.currentThread().isInterrupted()) {
                for (int i = 0; i < chunkFrames; i++) {
                    long f = frameCursor + i;
                    int posInBeat = (int) (f % beatFrames);
                    int beatIdx = (int) ((f / beatFrames) % 4);
                    short sample = 0;
                    if (posInBeat < clickFrames) {
                        sample = (beatIdx == 0) ? accentClick[posInBeat] : normalClick[posInBeat];
                    }
                    chunkBuf[i * 2] = sample;
                    chunkBuf[i * 2 + 1] = sample;
                }
                int writtenShorts = track.write(chunkBuf, 0, chunkBuf.length);
                if (writtenShorts > 0) {
                    frameCursor += (writtenShorts / 2);
                    totalFramesWritten = frameCursor;
                } else {
                    break;
                }
            }
        }, "StingerAvSyncAudio");
        audioThread.start();
    }

    private short[] synthClick(int frames, double freqHz) {
        short[] pcm = new short[frames];
        for (int i = 0; i < frames; i++) {
            double t = i / (double) SAMPLE_RATE;
            // Fast 1 ms attack, crisp exponential decay for unmistakable transient alignment
            double env = (i < 48) ? (i / 48.0) : Math.exp(-6.0 * (i - 48) / (double) (frames - 48));
            double val = Math.sin(2.0 * Math.PI * freqHz * t) * env * 26000.0;
            pcm[i] = (short) Math.max(-32767, Math.min(32767, Math.round(val)));
        }
        return pcm;
    }

    private synchronized void stopAudioEngine() {
        Thread t = audioThread;
        audioThread = null;
        if (t != null) {
            t.interrupt();
        }
        AudioTrack tr = audioTrack;
        audioTrack = null;
        if (tr != null) {
            try { tr.pause(); } catch (Exception ignored) {}
            try { tr.flush(); } catch (Exception ignored) {}
            try { tr.stop(); } catch (Exception ignored) {}
            try { tr.release(); } catch (Exception ignored) {}
        }
        if (t != null) {
            try { t.join(250); } catch (InterruptedException ignored) {}
        }
        hasValidTs = false;
    }

    @Override
    public void doFrame(long frameTimeNanos) {
        AudioTrack tr = audioTrack;
        final int beatFrames = (int) Math.round(SAMPLE_RATE * (60.0 / bpm));
        if (playing && tr != null) {
            if (tr.getTimestamp(ts) && ts.nanoTime > 0) {
                lastTsFrame = ts.framePosition;
                lastTsNano = ts.nanoTime;
                hasValidTs = true;
            }
            if (hasValidTs) {
                long nowNs = System.nanoTime();
                double deltaFrames = ((nowNs - lastTsNano) * (double) SAMPLE_RATE) / 1_000_000_000.0;
                // Clamp huge interpolation gaps cleanly
                if (deltaFrames < -SAMPLE_RATE) deltaFrames = 0;
                if (deltaFrames > SAMPLE_RATE * 2.0) deltaFrames = 0;
                double curFrame = lastTsFrame + deltaFrames;
                if (curFrame < 0) curFrame = 0;

                double beatFloat = curFrame / (double) beatFrames;
                double phase = beatFloat - Math.floor(beatFloat); // [0, 1)
                int beatNum = ((int) Math.floor(beatFloat)) % 4;
                metroView.update(phase, beatNum, true);

                long written = totalFramesWritten;
                long queued = Math.max(0L, written - (long) curFrame);
                measuredPipeMs = (int) Math.round((queued * 1000.0) / SAMPLE_RATE);
                tvTelemetry.setText(String.format(
                        "Lag: %d ms | %d BPM", measuredPipeMs, bpm));
            } else {
                metroView.update(0.5, 0, false);
            }
        } else {
            metroView.update(0.5, 0, false);
        }
        Choreographer.getInstance().postFrameCallback(this);
    }

    /** Custom high-contrast 60 Hz visual metronome view tailored for 800x480 automotive glare. */
    private static class MetronomeView extends View {
        private double phase = 0.5;
        private int beatNum = 0;
        private boolean active = false;
        private final int beatOneColor;

        private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint tickPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint centerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint flashPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF cardRect = new RectF();
        private final RectF barRect = new RectF();

        MetronomeView(Context ctx, int beatOneColor) {
            super(ctx);
            this.beatOneColor = beatOneColor;
            bgPaint.setColor(0xFF111827);
            trackPaint.setColor(0xFF1E293B);
            tickPaint.setColor(0xFF475569);
            tickPaint.setStrokeWidth(3f);
            centerPaint.setColor(0xFFFFFFFF);
            centerPaint.setStrokeWidth(5f);
            textPaint.setColor(0xFFFFFFFF);
            textPaint.setTypeface(Typeface.DEFAULT_BOLD);
            textPaint.setTextAlign(Paint.Align.CENTER);
        }

        void update(double p, int beat, boolean isActive) {
            phase = p;
            beatNum = beat;
            active = isActive;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas c) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;

            cardRect.set(0, 0, w, h);
            c.drawRoundRect(cardRect, 20f, 20f, bgPaint);

            // Distance from beat hit instant (phase == 0.0 or 1.0)
            double dist = Math.min(phase, 1.0 - phase);
            int flashBeat = (phase > 0.5) ? ((beatNum + 1) % 4) : beatNum;
            boolean isHit = active && dist < 0.065; // crisp ~65 ms hit flash window
            float flashAlpha = isHit ? (float) Math.max(0.0, 1.0 - (dist / 0.065)) : 0f;

            // Flash panel pulse on beat instant
            if (flashAlpha > 0.02f) {
                int col = (flashBeat == 0) ? beatOneColor : 0xFF38BDF8;
                int a = Math.round(flashAlpha * 160f);
                flashPaint.setColor((a << 24) | (col & 0x00FFFFFF));
                c.drawRoundRect(cardRect, 20f, 20f, flashPaint);
            }

            // Horizontal pendulum rail: crosses dead center at phase == 0.0!
            float padX = w * 0.08f;
            float railY = h * 0.62f;
            float railH = Math.max(18f, h * 0.14f);
            barRect.set(padX, railY - railH / 2f, w - padX, railY + railH / 2f);
            c.drawRoundRect(barRect, railH / 2f, railH / 2f, trackPaint);

            // Tick marks at -250 ms, 0 ms (center), +250 ms
            float cx = w * 0.5f;
            float span = (w - 2f * padX) * 0.45f;
            c.drawLine(cx - span * 0.5f, railY - railH, cx - span * 0.5f, railY + railH, tickPaint);
            c.drawLine(cx + span * 0.5f, railY - railH, cx + span * 0.5f, railY + railH, tickPaint);
            c.drawLine(cx, railY - railH * 1.4f, cx, railY + railH * 1.4f, centerPaint);

            // Pendulum puck: sin(pi * (beatNum + phase)) crosses 0 (dead center!) on EVERY beat!
            double angle = Math.PI * (beatNum + phase);
            float puckX = cx + (float) (Math.sin(angle) * span);
            float puckR = Math.max(18f, railH * 0.95f);
            dotPaint.setColor(isHit ? ((flashBeat == 0) ? beatOneColor : 0xFF38BDF8) : 0xFFE2E8F0);
            c.drawCircle(puckX, railY, isHit ? puckR * 1.25f : puckR, dotPaint);

            // Top beat indicator dots (1 2 3 4)
            float topY = h * 0.26f;
            textPaint.setTextSize(Math.max(22f, h * 0.17f));
            textPaint.setColor(isHit ? Color.WHITE : 0xFF64748B);
            String label = !active ? "PAUSED" : (isHit ? ("●  CLICK  (BEAT " + (flashBeat + 1) + ")  ●") : ("BEAT " + (beatNum + 1)));
            c.drawText(label, cx, topY, textPaint);
        }
    }
}
