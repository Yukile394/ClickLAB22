package com.clicklab.app;

/**
 * Adaptive click-sound planner. Pure logic, no Android dependencies.
 *
 * Sound set (all derived from the recordings supplied by the user):
 *  - one single-click sample (single_click.wav),
 *  - BURST_COUNT per-click slices cut from the fast-clicking recording (click_sound.wav).
 *
 * Rules, learned from the burst recording (about 172 ms between clicks, ie. ~5.8 clicks/s):
 *  - a click after a pause longer than SINGLE_GAP_MS is a "single" click;
 *  - clicks that follow each other closer than that form a burst; every click in the burst plays the next
 *    recorded slice in the original order, so the rhythm and the natural loudness changes of the real
 *    recording are kept at any click rate (each sound is tied to its own click, nothing is dropped).
 */
public final class ClickSoundMath {

    private ClickSoundMath() {}

    public static final int BURST_COUNT = 21;
    public static final int MACRO_DEFAULT_CPS = 5;
    public static final int TRIGGER_DEFAULT_CPS = 7;
    public static final int MAX_STREAMS = 12;
    public static final int DEFAULT_VOLUME_PERCENT = 75;

    /** Pause (ms) after which the next click is treated as a lone click again. */
    public static final double SINGLE_GAP_MS = 260.0;
    /** Above this click rate the gain is lowered so overlapping clicks do not stack into distortion. */
    public static final double DENSITY_KNEE_CPS = 10.0;

    public static final double UNSET = Double.NaN;
    public static final boolean DEBUG_TIMING_LOG = false;

    public static final class Plan {
        /** true: play the single-click sample, false: play burst slice {@link #slice}. */
        public final boolean single;
        public final int slice;
        public final float rate;
        public final float gain;
        public Plan(boolean single, int slice, float rate, float gain) {
            this.single = single; this.slice = slice; this.rate = rate; this.gain = gain;
        }
    }

    /** Per-session state of the adaptive planner. Not thread-safe: callers synchronize. */
    public static final class Tracker {
        long lastNs = Long.MIN_VALUE;
        double emaIntervalMs = Double.NaN;
        int burstRun = 0;
        int cursor = -1;
        int last1 = -1, last2 = -1;

        public double estimatedCps() {
            return (Double.isNaN(emaIntervalMs) || emaIntervalMs <= 0.0) ? 0.0 : 1000.0 / emaIntervalMs;
        }
        public int burstRun() { return burstRun; }
    }

    public static boolean shouldPlaySound(double targetCps) {
        return !Double.isNaN(targetCps) && !Double.isInfinite(targetCps) && targetCps > 0.0;
    }

    public static int resolveDefaultCps(Integer savedCps, int defaultCps, int minCps, int maxCps) {
        int raw = (savedCps != null) ? savedCps : defaultCps;
        if (raw < minCps) return minCps;
        if (raw > maxCps) return maxCps;
        return raw;
    }

    public static float volumeToGain(int volumePercent) {
        int v = Math.max(0, Math.min(100, volumePercent));
        if (v == 0) return 0.0f;
        return (float) Math.min(1.0, Math.pow(v / 100.0, 1.25));
    }

    private static double unit(double r) {
        if (Double.isNaN(r) || r < 0.0) return 0.0;
        return r >= 1.0 ? 0.9999999 : r;
    }

    /**
     * Decides what to play for a click dispatched at {@code nowNs} (System.nanoTime() clock).
     * rand1/rand2 are uniform values in [0,1).
     */
    public static Plan plan(Tracker t, long nowNs, double targetCps, int volumePercent, double rand1, double rand2) {
        float base = volumeToGain(volumePercent);
        if (base <= 0.0f || !shouldPlaySound(targetCps)) return new Plan(true, 0, 1.0f, 0.0f);
        double r1 = unit(rand1), r2 = unit(rand2);

        double gapMs = (t.lastNs == Long.MIN_VALUE) ? Double.POSITIVE_INFINITY : (nowNs - t.lastNs) / 1.0e6;
        if (gapMs < 0.0) gapMs = Double.POSITIVE_INFINITY;
        t.lastNs = nowNs;

        if (gapMs > SINGLE_GAP_MS) {
            t.burstRun = 0;
            t.emaIntervalMs = Double.NaN;
            float g = (float) (base * (0.95 + 0.10 * r1));
            float rate = (float) (0.99 + 0.02 * r2);
            return new Plan(true, 0, rate, Math.min(1.0f, g));
        }

        t.emaIntervalMs = Double.isNaN(t.emaIntervalMs) ? gapMs : 0.6 * t.emaIntervalMs + 0.4 * gapMs;
        t.burstRun++;

        int next;
        if (t.cursor < 0) next = (int) (r2 * BURST_COUNT);
        else next = t.cursor + 1 + ((r2 < 0.15) ? 1 : 0);
        next %= BURST_COUNT;
        for (int guard = 0; guard < BURST_COUNT && (next == t.last1 || next == t.last2); guard++) {
            next = (next + 1) % BURST_COUNT;
        }
        t.cursor = next;
        t.last2 = t.last1;
        t.last1 = next;

        double cps = t.estimatedCps();
        double density = cps > DENSITY_KNEE_CPS ? Math.sqrt(DENSITY_KNEE_CPS / cps) : 1.0;
        float g = (float) (base * density * (0.96 + 0.08 * r1));
        return new Plan(false, next, 1.0f, Math.max(0.0f, Math.min(1.0f, g)));
    }
}
