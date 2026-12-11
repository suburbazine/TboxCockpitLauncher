package com.xtremission.stinger.navaudio;

public final class TestVoiceGuardState {
    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("FAIL: " + msg);
        }
    }

    public static void main(String[] args) {
        NavAudioBridgeMain.VoiceGuardState g = new NavAudioBridgeMain.VoiceGuardState();
        final int MODE_NORMAL = 0;
        final int MODE_IN_CALL = 2;
        final int MODE_IN_COMM = 3;
        final long HOLDOFF = 3500L;
        final long COOLDOWN = 5000L;

        // 1. Media mode (1) or Idle (0) never triggers
        check(!g.shouldRecover("1", MODE_NORMAL, 0, "", 1000L, HOLDOFF, COOLDOWN), "media=1");
        check(!g.shouldRecover("0", MODE_NORMAL, 0, "", 5000L, HOLDOFF, COOLDOWN), "idle=0");

        // 2. Active voice recording keeps stuckSinceMs reset
        check(!g.shouldRecover("3", MODE_NORMAL, 1, "", 10000L, HOLDOFF, COOLDOWN), "active rec t=10s");
        check(!g.shouldRecover("3", MODE_NORMAL, 1, "", 20000L, HOLDOFF, COOLDOWN), "active rec t=20s");
        check(g.stuckSinceMs == 0L, "stuck timer must stay 0 while recording");

        // 3. Active phone / VoIP call never triggers
        check(!g.shouldRecover("3", MODE_IN_CALL, 0, "", 25000L, HOLDOFF, COOLDOWN), "in call");
        check(!g.shouldRecover("3", MODE_IN_COMM, 0, "", 30000L, HOLDOFF, COOLDOWN), "in comm");
        check(g.stuckSinceMs == 0L, "stuck timer must stay 0 in call");

        // 4. Non-empty sys.mpu.mic.pkg never triggers
        check(!g.shouldRecover("3", MODE_NORMAL, 0, "com.google.android.tts", 35000L, HOLDOFF, COOLDOWN), "mic pkg active");
        check(g.stuckSinceMs == 0L, "stuck timer must stay 0 with mic pkg");

        // 5. Recording stops -> starts holdoff countdown, does NOT fire early
        check(!g.shouldRecover("3", MODE_NORMAL, 0, "", 40000L, HOLDOFF, COOLDOWN), "t0 arms timer");
        check(g.stuckSinceMs == 40000L, "armed at 40000");
        check(!g.shouldRecover("3", MODE_NORMAL, 0, "", 43000L, HOLDOFF, COOLDOWN), "t+3000 still waiting");

        // 6. Reaches holdoff (>= 3500 ms) -> fires recovery!
        check(g.shouldRecover("3", MODE_NORMAL, 0, "", 43500L, HOLDOFF, COOLDOWN), "t+3500 must trigger");
        check(g.stuckSinceMs == 0L, "timer cleared after recovery");
        check(g.lastRecoverMs == 43500L, "lastRecoverMs recorded");

        // 7. Cooldown blocks thrashing during next 5000 ms, then allows recovery again
        check(!g.shouldRecover("3", MODE_NORMAL, 0, "", 45000L, HOLDOFF, COOLDOWN), "cooldown active t=45000");
        check(!g.shouldRecover("3", MODE_NORMAL, 0, "", 48000L, HOLDOFF, COOLDOWN), "cooldown active t=48000");
        check(!g.shouldRecover("3", MODE_NORMAL, 0, "", 49000L, HOLDOFF, COOLDOWN), "re-arms after cooldown");
        check(g.shouldRecover("3", MODE_NORMAL, 0, "", 52500L, HOLDOFF, COOLDOWN), "recovers again after holdoff");

        System.out.println("PASS: all 7 VoiceGuardState unit tests passed!");
    }
}
