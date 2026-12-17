package com.clicklab.app;

/**
 * CPS'e bağlı tıklama sesi için tek, adlandırılmış, düzenlenebilir yapılandırma
 * ve saf (işletim sistemi/Android bağımsız) matematik fonksiyonları.
 */
public final class ClickSoundMath {

    private ClickSoundMath() {}

    /** Varsayılan eşikler: (0, 2) -> 1, [2, 6) -> 2, [6, 12) -> 3, >= 12 -> 4. */
    public static final double TIER_2_MIN_CPS = 2.0;
    public static final double TIER_3_MIN_CPS = 6.0;
    public static final double TIER_4_MIN_CPS = 12.0;

    /** Aynı anda çalabilen maksimum üst üste ses sayısı (kalibre edilmemiş başlangıç değeri). */
    public static final int MAX_STREAMS = 8;

    /** Dört ses için ortak kazanç (0.0f - 1.0f). */
    public static final float SHARED_GAIN = 0.85f;

    /** Hata ayıklama zamanlama istatistiği logu (varsayılan KAPALI). */
    public static final boolean DEBUG_TIMING_LOG = false;

    /** İstatistik penceresi boyutu (son N tıklama). */
    public static final int STATS_WINDOW = 50;

    /** Ayarlanmamış değer işareti (gerçek 0'dan ayırt edilir). */
    public static final double UNSET = Double.NaN;

    /**
     * Hedef CPS değerine göre 1..4 arası ses seviyesini döndürür.
     * Geçersiz değerlerde (NaN, sonsuz, 0 veya negatif) 0 (ses yok) döndürür.
     */
    public static int selectSoundTier(double targetCps) {
        if (Double.isNaN(targetCps) || Double.isInfinite(targetCps) || targetCps <= 0.0) {
            return 0;
        }
        if (targetCps < TIER_2_MIN_CPS) {
            return 1;
        }
        if (targetCps < TIER_3_MIN_CPS) {
            return 2;
        }
        if (targetCps < TIER_4_MIN_CPS) {
            return 3;
        }
        return 4;
    }

    /**
     * Hedef CPS için ideal aralığı milisaniye cinsinden döndürür (double hassasiyetinde).
     * Geçersiz CPS için Double.NaN döndürür.
     */
    public static double intervalMs(double cps) {
        if (Double.isNaN(cps) || Double.isInfinite(cps) || cps <= 0.0) {
            return Double.NaN;
        }
        return 1000.0 / cps;
    }

    /**
     * Bir ses örneğinin kendi üzerine binmeye başladığı CPS eşiği (1000 / süre_ms).
     * Geçersiz süre için Double.NaN döndürür.
     */
    public static double overlapCps(double durationMs) {
        if (Double.isNaN(durationMs) || Double.isInfinite(durationMs) || durationMs <= 0.0) {
            return Double.NaN;
        }
        return 1000.0 / durationMs;
    }

    /** Son ölçülen tıklama aralıklarının özeti. */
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

    /**
     * Verilen aralık dizisi (ms) üzerinden ortalama, standart sapma, min ve max hesaplar.
     * Geçersiz (NaN/sonsuz/negatif) değerleri yok sayar; geçerli örnek yoksa null döndürür.
     */
    public static IntervalStats computeIntervalStats(double[] intervalsMs, int len) {
        if (intervalsMs == null || len <= 0) {
            return null;
        }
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
        if (count == 0) {
            return null;
        }
        double mean = sum / count;
        double varSum = 0.0;
        for (int i = 0; i < limit; i++) {
            double v = intervalsMs[i];
            if (Double.isNaN(v) || Double.isInfinite(v) || v < 0.0) continue;
            double d = v - mean;
            varSum += d * d;
        }
        double stdDev = Math.sqrt(varSum / count);
        return new IntervalStats(count, mean, stdDev, min, max);
    }
}
