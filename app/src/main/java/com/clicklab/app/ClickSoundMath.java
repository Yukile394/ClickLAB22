package com.clicklab.app;

/**
 * Click Sounds v6: 1-e-1 CPS senkronizasyon, özgün ses karakteri (yavaşlatma/kısma/filtre yok),
 * 4 dosya arası anti-tekrar seçim ve kullanıcı kontrollü ses seviyesi.
 */
public final class ClickSoundMath {

    private ClickSoundMath() {}

    public static final int VARIATION_COUNT = 4;
    public static final int MACRO_DEFAULT_CPS = 5;
    public static final int TRIGGER_DEFAULT_CPS = 7;

    /** Yüksek CPS'te kesilme olmadan üst üste binmesi için yeterli akış havuzu. */
    public static final int MAX_STREAMS = 12;

    /** Varsayılan ses seviyesi (%0..%100). Kullanıcı ClickGUI kaydırıcısından anlık ayarlayabilir. */
    public static final int DEFAULT_VOLUME_PERCENT = 75;

    public static final double UNSET = Double.NaN;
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

    /** Arka arkaya aynı ses dosyasını seçmeden dengeli rastgele seçim yapar. */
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

    /** Doğrudan kullanıcı kontrollü doğal ses eğrisi (%0 -> 0.0f, %100 -> 1.0f). */
    public static float volumeToGain(int volumePercent) {
        int v = Math.max(0, Math.min(100, volumePercent));
        if (v == 0) return 0.0f;
        double norm = v / 100.0;
        return (float) Math.min(1.0, Math.pow(norm, 1.25));
    }

    /**
     * Özgün tonu bozmadan yalnızca çok hafif (±%3) doğal parmak mikro-varyasyonu verir.
     * Hız veya tıklama düşürme yapılmaz; her tıklama kendi hızında 1-e-1 çalar.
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
        boolean even = (burstStep & 1L) == 0L;
        float rate = even ? 0.98f : 1.02f;
        float gainScale = even ? 1.00f : 0.93f;
        return new PlaybackParams(rate, Math.max(0.0f, Math.min(1.0f, baseGain * gainScale)));
    }
}
