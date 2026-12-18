package com.clicklab.app;

/**
 * Adaptive click-sound planner. Pure logic, no Android dependencies.
 *
 * Sound set (all derived from the recordings supplied by the user):
 *  - SINGLE_VARIANTS renderings of the single-click recording (single_click.wav),
 *  - BURST_COUNT per-click slices cut from the fast-clicking recording (click_sound.wav), BURST_VARIANTS renderings each.
 *
 * Rules, learned from the burst recording (about 172 ms between clicks, ie. ~5.8 clicks/s):
 *  - a click after a pause longer than SINGLE_GAP_MS is a "single" click;
 *  - clicks that follow each other closer than that form a burst; every click in the burst plays a random
 *    slice (not one of the last BURST_NO_REPEAT) in a random variant, so no order repeats; each sound is tied
 *    to its own click and nothing is dropped. A lone click, including the first of a series, is random too.
 */
public final class ClickSoundMath {

    private ClickSoundMath() {}

    public static final int BURST_COUNT = 21;
    /** Different renderings of the single click, and of every burst slice. Sample index: singles first, then slice-major. */
    public static final int SINGLE_VARIANTS = 6;
    public static final int BURST_VARIANTS = 3;
    public static final int SAMPLE_COUNT = SINGLE_VARIANTS + BURST_COUNT * BURST_VARIANTS;
    /** The same burst slice is not used again within this many burst clicks. */
    public static final int BURST_NO_REPEAT = 8;
    /** The same lone-click sample is not used again within this many lone clicks. */
    public static final int LONE_NO_REPEAT = 4;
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
    public static final double RATE_SPREAD = 0.04;

    public static final double UNSET = Double.NaN;
    public static final boolean DEBUG_TIMING_LOG = false;

    public static final class Plan {
        /** Index into the sample list: 0..SINGLE_VARIANTS-1 single renderings, then burst slices (slice * BURST_VARIANTS + variant). */
        public final int sample;
        public final boolean lone;
        public final float rate;
        public final float gain;
        public Plan(int sample, boolean lone, float rate, float gain) {
            this.sample = sample; this.lone = lone; this.rate = rate; this.gain = gain;
        }
    }

    /** Per-session state of the adaptive planner. Not thread-safe: callers synchronize. */
    public static final class Tracker {
        long lastNs = Long.MIN_VALUE;
        double emaIntervalMs = Double.NaN;
        int burstRun = 0;
        final int[] recentSlices = new int[BURST_NO_REPEAT];
        final int[] recentLone = new int[LONE_NO_REPEAT];
        int sliceHead = 0, loneHead = 0;
        { java.util.Arrays.fill(recentSlices, -1); java.util.Arrays.fill(recentLone, -1); }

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

    private static boolean contains(int[] a, int v) {
        for (int x : a) if (x == v) return true;
        return false;
    }

    /** Random value below {@code bound} that is not in {@code recent}; gives up after a few tries so it always terminates. */
    private static int pickAvoiding(java.util.Random rng, int bound, int[] recent) {
        int v = rng.nextInt(bound);
        for (int i = 0; i < 24 && contains(recent, v); i++) v = rng.nextInt(bound);
        return v;
    }

    private static int burstSample(int slice, int variant) { return SINGLE_VARIANTS + slice * BURST_VARIANTS + variant; }

    /**
     * Decides what to play for a click dispatched at {@code nowNs} (System.nanoTime() clock).
     * Choices are random with a no-repeat memory, so there is no fixed order the ear can learn.
     */
    public static Plan plan(Tracker t, long nowNs, double targetCps, int volumePercent, java.util.Random rng) {
        float base = volumeToGain(volumePercent);
        if (base <= 0.0f || !shouldPlaySound(targetCps)) return new Plan(0, true, 1.0f, 0.0f);
        float jitter = (float) (1.0 + RATE_SPREAD * (2.0 * rng.nextDouble() - 1.0));

        double gapMs = (t.lastNs == Long.MIN_VALUE) ? Double.POSITIVE_INFINITY : (nowNs - t.lastNs) / 1.0e6;
        if (gapMs < 0.0) gapMs = Double.POSITIVE_INFINITY;
        t.lastNs = nowNs;

        if (gapMs > SINGLE_GAP_MS) {
            t.burstRun = 0;
            t.emaIntervalMs = Double.NaN;
            // Lone click (also the first click of a series): half single-click renderings, half burst slices.
            int sample;
            if (rng.nextBoolean()) sample = pickAvoiding(rng, SINGLE_VARIANTS, t.recentLone);
            else sample = burstSample(rng.nextInt(BURST_COUNT), rng.nextInt(BURST_VARIANTS));
            for (int i = 0; i < 24 && contains(t.recentLone, sample); i++) {
                sample = rng.nextBoolean() ? rng.nextInt(SINGLE_VARIANTS)
                                           : burstSample(rng.nextInt(BURST_COUNT), rng.nextInt(BURST_VARIANTS));
            }
            t.recentLone[t.loneHead] = sample; t.loneHead = (t.loneHead + 1) % LONE_NO_REPEAT;
            float g = (float) (base * (0.90 + 0.10 * rng.nextDouble()));
            return new Plan(sample, true, jitter, Math.min(1.0f, g));
        }

        t.emaIntervalMs = Double.isNaN(t.emaIntervalMs) ? gapMs : 0.6 * t.emaIntervalMs + 0.4 * gapMs;
        t.burstRun++;
        int slice = pickAvoiding(rng, BURST_COUNT, t.recentSlices);
        t.recentSlices[t.sliceHead] = slice; t.sliceHead = (t.sliceHead + 1) % BURST_NO_REPEAT;
        int sample = burstSample(slice, rng.nextInt(BURST_VARIANTS));

        double cps = t.estimatedCps();
        double density = cps > DENSITY_KNEE_CPS ? Math.sqrt(DENSITY_KNEE_CPS / cps) : 1.0;
        float g = (float) (base * density * (0.90 + 0.10 * rng.nextDouble()));
        return new Plan(sample, false, jitter, Math.max(0.0f, Math.min(1.0f, g)));
    }
}
