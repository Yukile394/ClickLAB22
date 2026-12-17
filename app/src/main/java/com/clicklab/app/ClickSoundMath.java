package com.clicklab.app;

/**
 * Click Sounds v2 için tek, adlandırılmış, düzenlenebilir yapılandırma
 * ve saf (işletim sistemi/Android bağımsız) fonksiyonlar.
 */
public final class ClickSoundMath {

    private ClickSoundMath() {}

    /** Kullanılan tek ses dosyası (eski ses 2). */
    public static final String CLICK_SOUND_FILE = "click_sound_2.wav";

    /** Ölçülmüş başlangıç sessizliği (-40 dBFS eşiği, dosya değiştirilmeden ölçüldü). */
    public static final double MEASURED_LEADING_SILENCE_MS = 96.94;

    /** Varsayılan hedef CPS değerleri (yalnızca kayıtlı değer yoksa uygulanır). */
    public static final int MACRO_DEFAULT_CPS = 5;
    public static final int TRIGGER_DEFAULT_CPS = 7;

    /** Aynı anda çalabilen maksimum üst üste ses sayısı (kalibre edilmemiş başlangıç değeri). */
    public static final int MAX_STREAMS = 8;

    /** Ortak kazanç sabiti (0.0f - 1.0f). */
    public static final float SHARED_GAIN = 0.85f;

    /** Ayarlanmamış double değeri işareti (gerçek 0.0'dan ayırt edilir). */
    public static final double UNSET = Double.NaN;

    /**
     * İsteğe bağlı çıkış gecikmesi telafisi (ms).
     * Varsayılan: ayarlanmamış (Double.NaN). Yalnızca ölçülmüş bir değerle doldurulmalıdır.
     */
    public static final double OUTPUT_LATENCY_COMPENSATION_MS = UNSET;

    /** Hata ayıklama zamanlama logu (t0/t1 ve aralık istatistiği, varsayılan KAPALI). */
    public static final boolean DEBUG_TIMING_LOG = false;

    /** İstatistik penceresi boyutu. */
    public static final int STATS_WINDOW = 50;

    /**
     * Tek ses modunda ses çalınıp çalınmayacağını belirler.
     * Geçerli ve sıfırdan büyük (sonlu) CPS -> true; NaN, sonsuz, 0 veya negatif -> false.
     */
    public static boolean shouldPlaySound(double targetCps) {
        return !Double.isNaN(targetCps) && !Double.isInfinite(targetCps) && targetCps > 0.0;
    }

    /**
     * Kayıtlı değer yoksa varsayılan CPS'i, varsa kayıtlı değeri [minCps, maxCps] aralığına sıkıştırarak döndürür.
     */
    public static int resolveDefaultCps(Integer savedCps, int defaultCps, int minCps, int maxCps) {
        int raw = (savedCps != null) ? savedCps : defaultCps;
        if (raw < minCps) return minCps;
        if (raw > maxCps) return maxCps;
        return raw;
    }

    /** Hedef CPS için ideal aralık (ms). Geçersiz CPS için Double.NaN döndürür. */
    public static double intervalMs(double cps) {
        if (!shouldPlaySound(cps)) return Double.NaN;
        return 1000.0 / cps;
    }

    /** Ses örneğinin kendi üzerine binmeye başladığı CPS eşiği (1000 / süre_ms). */
    public static double overlapCps(double durationMs) {
        if (Double.isNaN(durationMs) || Double.isInfinite(durationMs) || durationMs <= 0.0) {
            return Double.NaN;
        }
        return 1000.0 / durationMs;
    }

    public static final class IntervalStats {
        public final int count;
        public final double meanMs;
        public final double stdDevMs;
        public final double minMs;
        public final double maxMs;

        public IntervalStats(int count, double meanMs, double stdDevMs, double minMs, double maxMs) {
            this.count = count;
            this.meanMs = meanMs;
            this.stdDevMs = stdDevMs;
            this.minMs = minMs;
            this.maxMs = maxMs;
        }

        @Override
        public String toString() {
            return String.format(
                java.util.Locale.ROOT,
                "n=%d mean=%.2fms std=%.2fms min=%.2fms max=%.2fms",
                count, meanMs, stdDevMs, minMs, maxMs
            );
        }
    }

    public static IntervalStats computeIntervalStats(double[] intervalsMs, int len) {
        if (intervalsMs == null || len <= 0) return null;
        int limit = Math.min(len, intervalsMs.length);
        int count = 0;
        double sum = 0.0;
        double min = Double.POSITIVE_INFINITY;
        double max = Double.NEGATIVE_INFINITY;
        for (int i = 0; i < limit; i++) {
            double v = intervalsMs[i];
            if (Double.isNaN(v) || Double.isInfinite(v) || v < 0.0) continue;
            sum += v;
            if (v < min) min = v;
            if (v > max) max = v;
            count++;
        }
        if (count == 0) return null;
        double mean = sum / count;
        double varSum = 0.0;
        for (int i = 0; i < limit; i++) {
            double v = intervalsMs[i];
            if (Double.isNaN(v) || Double.isInfinite(v) || v < 0.0) continue;
            double d = v - mean;
            varSum += d * d;
        }
        return new IntervalStats(count, mean, Math.sqrt(varSum / count), min, max);
    }
}
