package com.clicklab.app;

/**
 * Click Sounds v4 için saf matematik, doğal arka plan ses seviyesi eğrisi,
 * yavaşlatılmış parmak tıklama ritmi ve 4 dosya arası anti-tekrar seçici.
 */
public final class ClickSoundMath {

    private ClickSoundMath() {}

    /** Yalnızca kullanıcının verdiği 4 optimize ses dosyası kullanılır. */
    public static final int VARIATION_COUNT = 4;

    /** Varsayılan hedef CPS değerleri (yalnızca kayıtlı değer yoksa uygulanır). */
    public static final int MACRO_DEFAULT_CPS = 5;
    public static final int TRIGGER_DEFAULT_CPS = 7;

    /** Ses yoğunluğu üst sınırları (gerçek tıklama hızını etkilemez; yapay makine tüfeği etkisini önler). */
    public static final double NORMAL_MAX_AUDIO_CPS = 7.5;
    public static final double TRIGGER_MAX_AUDIO_CPS = 6.5;

    /** Üst üste binme için SoundPool akış havuzu. */
    public static final int MAX_STREAMS = 8;

    /** Ekran kaydında arkadan duyulan doğal parmak tıklaması için varsayılan ses (%55). */
    public static final int DEFAULT_VOLUME_PERCENT = 55;

    /** %100 ayarında bile oyun içi SFX gibi bağırmaması için yumuşak tavan kazanç. */
    public static final float MAX_NATURAL_GAIN = 0.68f;

    /** Ayarlanmamış double işareti. */
    public static final double UNSET = Double.NaN;

    /** Hata ayıklama zamanlama logu (varsayılan KAPALI). */
    public static final boolean DEBUG_TIMING_LOG = false;

    public static final class PlaybackParams {
        public final float rate;
        public final float gain;

        public PlaybackParams(float rate, float gain) {
            this.rate = rate;
            this.gain = gain;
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

    public static int selectVariation(int lastIndex, double randomUnit) {
        if (VARIATION_COUNT <= 1) return 0;
        double u = Double.isNaN(randomUnit) ? 0.0 : randomUnit;
        if (u < 0.0) u = 0.0;
        if (u >= 1.0) u = 0.9999999;
        if (lastIndex < 0 || lastIndex >= VARIATION_COUNT) {
            return (int) (u * VARIATION_COUNT);
        }
        int pick = (int) (u * (VARIATION_COUNT - 1));
        if (pick >= lastIndex) pick++;
        return pick;
    }

    /**
     * Yumuşak, doğal ekran kaydı arka plan ses seviyesi eğrisi.
     * %0 -> 0.0f; %1..%100 -> MAX_NATURAL_GAIN tavanlı doğal eğri.
     */
    public static float volumeToGain(int volumePercent) {
        int v = Math.max(0, Math.min(100, volumePercent));
        if (v == 0) return 0.0f;
        double norm = v / 100.0;
        double curved = 0.05 + (MAX_NATURAL_GAIN - 0.05) * Math.pow(norm, 1.4);
        return (float) Math.min(MAX_NATURAL_GAIN, curved);
    }

    /**
     * Daha yavaş, sıcak ve doğal parmak tıklaması / çift tıklama karakteri için rate ve gain.
     */
    public static PlaybackParams computePlaybackParams(
        double targetCps,
        boolean isTrigger,
        long burstStep,
        int volumePercent
    ) {
        float baseGain = volumeToGain(volumePercent);
        if (baseGain <= 0.0f || !shouldPlaySound(targetCps)) {
            return new PlaybackParams(1.0f, 0.0f);
        }

        double maxAudioCps = isTrigger ? TRIGGER_MAX_AUDIO_CPS : NORMAL_MAX_AUDIO_CPS;
        double effCps = Math.min(targetCps, maxAudioCps);
        boolean even = (burstStep & 1L) == 0L;

        // Tüm hızlarda önceki sürüme göre daha yavaş, tok ve doğal perde (0.89..0.99).
        double t = Math.min(1.0, Math.max(0.0, (effCps - 1.0) / (maxAudioCps - 1.0)));
        double rate;
        double scale;
        if (isTrigger) {
            rate = 0.89 + 0.07 * t + (even ? -0.015 : 0.015);
            scale = 0.92 - 0.14 * t + (even ? 0.03 : -0.05);
        } else {
            rate = 0.90 + 0.08 * t + (even ? -0.018 : 0.020);
            scale = 0.95 - 0.20 * t + (even ? 0.05 : -0.08);
        }

        float finalRate = (float) Math.max(0.80, Math.min(1.04, rate));
        float finalGain = (float) Math.max(0.0, Math.min(MAX_NATURAL_GAIN, baseGain * scale));
        return new PlaybackParams(finalRate, finalGain);
    }

    public static double minAudioGapNs(boolean isTrigger) {
        double maxCps = isTrigger ? TRIGGER_MAX_AUDIO_CPS : NORMAL_MAX_AUDIO_CPS;
        return 1_000_000_000.0 / maxCps;
    }

    public static double intervalMs(double cps) {
        if (!shouldPlaySound(cps)) return Double.NaN;
        return 1000.0 / cps;
    }

    public static double overlapCps(double durationMs) {
        if (Double.isNaN(durationMs) || Double.isInfinite(durationMs) || durationMs <= 0.0) {
            return Double.NaN;
        }
        return 1000.0 / durationMs;
    }
}
