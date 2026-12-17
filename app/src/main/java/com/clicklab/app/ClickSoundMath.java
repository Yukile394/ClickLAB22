package com.clicklab.app;

/**
 * Click Sounds v3 için saf (Android/işletim sistemi bağımsız) dinamik ses optimizasyonu,
 * varyasyon seçimi, ayrı Tetik profili (max 6.5 CPS), ses seviyesi eğrisi ve yapılandırma.
 */
public final class ClickSoundMath {

    private ClickSoundMath() {}

    /** 4 doğal parmak dokunuşu varyasyonu (single_click.wav kaynağından gecikmesiz üretildi). */
    public static final int VARIATION_COUNT = 4;

    /** Varsayılan hedef CPS değerleri (yalnızca kayıtlı değer yoksa uygulanır). */
    public static final int MACRO_DEFAULT_CPS = 5;
    public static final int TRIGGER_DEFAULT_CPS = 7;

    /** Tetik ses profili için üst yoğunluk eşiği (gerçek tıklama hızını etkilemez). */
    public static final double TRIGGER_MAX_AUDIO_CPS = 6.5;

    /** Yüksek CPS'te temiz üst üste binme için SoundPool akış havuzu. */
    public static final int MAX_STREAMS = 10;

    /** Varsayılan kullanıcı ses seviyesi (%0..%100). */
    public static final int DEFAULT_VOLUME_PERCENT = 80;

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

    /**
     * Arka arkaya aynı ses varyasyonunu seçmeden dengeli rastgele seçim yapar.
     * randomUnit: [0.0, 1.0) aralığında.
     */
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
     * Kullanıcı ses seviyesini (%0..%100) doğal algısal kazanca çevirir.
     * %0 -> 0.0f; %1..%100 -> alt seviyelerde bile boğulmadan doğal kalan yumuşak eğri.
     */
    public static float volumeToGain(int volumePercent) {
        int v = Math.max(0, Math.min(100, volumePercent));
        if (v == 0) return 0.0f;
        double norm = v / 100.0;
        // Minimum %1 seviyesinde bile doğal ve duyulabilir karakter (~0.08) koru.
        double curved = 0.08 + 0.92 * Math.pow(norm, 1.35);
        return (float) Math.min(1.0, curved);
    }

    /**
     * CPS hızına ve profile (Normal/Macro vs Tetik) göre doğal perde (rate) ve şiddet (gain) hesaplar.
     * burstStep: aynı seri içinde çift/tek parmak mikro-alternasyonu için artan sayaç.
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

        double effCps = isTrigger ? Math.min(targetCps, TRIGGER_MAX_AUDIO_CPS) : targetCps;
        boolean even = (burstStep & 1L) == 0L;

        double rate;
        double scale;
        if (isTrigger) {
            // Ayrı Tetik profili (max 6.5 CPS yoğunluk): daha tok ve dengeli parmak dokunuşu.
            double t = Math.min(1.0, Math.max(0.0, (effCps - 1.0) / (TRIGGER_MAX_AUDIO_CPS - 1.0)));
            rate = 0.93 + 0.11 * t + (even ? -0.015 : 0.015);
            scale = 0.98 - 0.06 * t + (even ? 0.02 : -0.03);
        } else {
            // Normal / Macro dinamik profili:
            // 1 CPS -> doğal tam gövde; 5 CPS -> daha sık/net; 10+ CPS -> hızlı çift/seri parmak hissi.
            if (effCps <= 2.0) {
                rate = 0.96 + (even ? -0.01 : 0.01);
                scale = 1.00;
            } else if (effCps <= 6.0) {
                double t = (effCps - 2.0) / 4.0;
                rate = 0.99 + 0.06 * t + (even ? -0.015 : 0.018);
                scale = 0.98 - 0.04 * t + (even ? 0.02 : -0.025);
            } else {
                double t = Math.min(1.0, (effCps - 6.0) / 14.0);
                rate = 1.07 + 0.11 * t + (even ? -0.022 : 0.028);
                scale = 0.92 - 0.08 * t + (even ? 0.04 : -0.06);
            }
        }

        // SoundPool güvenli rate aralığı: 0.5f .. 2.0f
        float finalRate = (float) Math.max(0.75, Math.min(1.45, rate));
        float finalGain = (float) Math.max(0.0, Math.min(1.0, baseGain * scale));
        return new PlaybackParams(finalRate, finalGain);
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
