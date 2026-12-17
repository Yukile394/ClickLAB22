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

    /** Trigger sound is capped below 12 clicks/s: at least this many ms between two trigger sounds (1000/12 + margin). */
    public static final double TRIGGER_MIN_SOUND_GAP_MS = 85.0;
    /** While a macro clicks, trigger sounds are muted; the mute window follows the macro's own click interval. */
    public static final double MACRO_PRIORITY_MIN_MS = 350.0;
    public static final double MACRO_PRIORITY_MAX_MS = 900.0;
    /** Random pitch spread of the played sample (+-), removes the "same recording every time" feel. */
    public static final double RATE_SPREAD = 0.03;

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

    /**
     * Decides which dispatched clicks may make a sound.
     *  - macro clicks always do;
     *  - trigger clicks are muted while a macro is active, and are capped below 12 sounds per second.
     * Not thread-safe: callers synchronize.
     */
    public static final class Gate {
        private long lastMacroNs = Long.MIN_VALUE;
        private double macroGapMs = 0.0;
        private long lastTriggerNs = Long.MIN_VALUE;

        public boolean allow(boolean isTrigger, long nowNs) {
            if (!isTrigger) {
                double gap = (lastMacroNs == Long.MIN_VALUE) ? 0.0 : (nowNs - lastMacroNs) / 1.0e6;
                macroGapMs = (gap > 0.0 && gap < 1000.0) ? gap : 0.0;
                lastMacroNs = nowNs;
                return true;
            }
            if (lastMacroNs != Long.MIN_VALUE) {
                double since = (nowNs - lastMacroNs) / 1.0e6;
                double window = macroGapMs > 0.0
                    ? Math.max(MACRO_PRIORITY_MIN_MS, Math.min(MACRO_PRIORITY_MAX_MS, 2.2 * macroGapMs))
                    : 450.0;
                if (since < window) return false;
            }
            if (lastTriggerNs != Long.MIN_VALUE) {
                double since = (nowNs - lastTriggerNs) / 1.0e6;
                if (since >= 0.0 && since < TRIGGER_MIN_SOUND_GAP_MS) return false;
            }
            lastTriggerNs = nowNs;
            return true;
        }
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
     * rand1..rand3 are uniform values in [0,1).
     */
    public static Plan plan(Tracker t, long nowNs, double targetCps, int volumePercent, double rand1, double rand2, double rand3) {
        float base = volumeToGain(volumePercent);
        if (base <= 0.0f || !shouldPlaySound(targetCps)) return new Plan(true, 0, 1.0f, 0.0f);
        double r1 = unit(rand1), r2 = unit(rand2), r3 = unit(rand3);
        float jitter = (float) (1.0 + RATE_SPREAD * (2.0 * r3 - 1.0));

        double gapMs = (t.lastNs == Long.MIN_VALUE) ? Double.POSITIVE_INFINITY : (nowNs - t.lastNs) / 1.0e6;
        if (gapMs < 0.0) gapMs = Double.POSITIVE_INFINITY;
        t.lastNs = nowNs;

        if (gapMs > SINGLE_GAP_MS) {
            t.burstRun = 0;
            t.emaIntervalMs = Double.NaN;
            float g = (float) (base * (0.95 + 0.10 * r1));
            return new Plan(true, 0, jitter, Math.min(1.0f, g));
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
        return new Plan(false, next, jitter, Math.max(0.0f, Math.min(1.0f, g)));
    }
}
