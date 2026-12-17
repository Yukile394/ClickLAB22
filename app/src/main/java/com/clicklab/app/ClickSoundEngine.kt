package com.clicklab.app

import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool
import android.util.Log
import java.util.Locale
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.atomic.AtomicLong

/**
 * Sıfır ilk-tıklama gecikmeli, önceden yüklenen (preload) 4 varyasyonlu SoundPool motoru.
 * - CoreService.onCreate() içinde preload edilir ve tüm örnekler sessiz ısınma (warm-up) ile hazır bekletilir.
 * - Tıklama yolunda diske, çözücüye veya kilitlemeye dokunmaz; O(1) bloklamayan çağrıdır.
 * - Tetik (max 6.5 CPS profili) ve Normal/Macro için ayrı dinamik zamanlama/ton profilleri uygular.
 */
class ClickSoundEngine private constructor(context: Context) {

    companion object {
        private const val TAG = "ClickSound"

        private val RES_IDS = intArrayOf(
            R.raw.click_var_1,
            R.raw.click_var_2,
            R.raw.click_var_3,
            R.raw.click_var_4
        )

        @Volatile private var shared: ClickSoundEngine? = null

        fun get(context: Context): ClickSoundEngine {
            return shared ?: synchronized(this) {
                shared ?: ClickSoundEngine(context.applicationContext).also { shared = it }
            }
        }

        fun preload(context: Context) {
            get(context)
        }

        fun releaseShared() {
            val inst: ClickSoundEngine?
            synchronized(this) {
                inst = shared
                shared = null
            }
            inst?.release()
        }
    }

    private val appCtx = context.applicationContext
    private var pool: SoundPool? = null
    private val soundIds = IntArray(RES_IDS.size)
    private val loaded = BooleanArray(RES_IDS.size)
    @Volatile private var loadedCount = 0

    @Volatile private var released = false
    @Volatile var unavailable = false
        private set
    @Volatile var unavailableReason = ""
        private set
    private var errorLogged = false

    @Volatile private var lastVariation = -1
    private val burstCounter = AtomicLong(0L)
    @Volatile private var lastTriggerSoundNs = 0L

    private val activeStreams = IntArray(ClickSoundMath.MAX_STREAMS)
    private var streamCursor = 0
    private val streamLock = Any()

    init {
        initPool()
    }

    private fun markUnavailable(reason: String) {
        unavailable = true
        unavailableReason = reason
        if (!errorLogged) {
            errorLogged = true
            Log.w(TAG, "Tıklama sesleri kullanılamıyor: $reason")
        }
        release()
    }

    private fun initPool() {
        try {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_GAME)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            val sp = SoundPool.Builder()
                .setMaxStreams(ClickSoundMath.MAX_STREAMS)
                .setAudioAttributes(attrs)
                .build()
            pool = sp
            sp.setOnLoadCompleteListener { poolRef, sampleId, status ->
                if (released) return@setOnLoadCompleteListener
                val idx = soundIds.indexOf(sampleId)
                if (idx < 0) return@setOnLoadCompleteListener
                if (status != 0) {
                    markUnavailable("Varyasyon #${idx + 1} yüklenemedi (status=$status)")
                } else {
                    loaded[idx] = true
                    loadedCount++
                    // Sessiz ısınma çağrısı: ilk gerçek tıklamada AudioFlinger uyanma gecikmesini sıfırlar.
                    poolRef.play(sampleId, 0f, 0f, 0, 0, 1.0f)
                }
            }
            for (i in RES_IDS.indices) {
                val sid = sp.load(appCtx, RES_IDS[i], 1)
                if (sid == 0) {
                    markUnavailable("Varyasyon #${i + 1} kaynağı yüklenemedi")
                    return
                }
                soundIds[i] = sid
            }
        } catch (t: Throwable) {
            markUnavailable("Ses havuzu başlatılamadı: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    /**
     * Tıklama gönderildiğinde çağrılır.
     * - Kapalı, yetkisiz veya ses seviyesi %0 ise tek ucuz kontrol yapıp çıkar.
     * - Arka arkaya aynı ses varyasyonu çalınmaz.
     */
    fun playForClick(
        targetCps: Double,
        isTrigger: Boolean,
        enabled: Boolean,
        authorized: Boolean,
        volumePercent: Int,
        t0Ns: Long = System.nanoTime()
    ) {
        if (!enabled || !authorized || volumePercent <= 0 || unavailable || released) return
        if (!ClickSoundMath.shouldPlaySound(targetCps)) return
        val sp = pool ?: return
        if (loadedCount <= 0) return

        // Tetik için ayrı max 6.5 CPS ses profili (tıklama hızını değiştirmez).
        if (isTrigger) {
            val minGapNs = (1_000_000_000.0 / ClickSoundMath.TRIGGER_MAX_AUDIO_CPS).toLong()
            val prevNs = lastTriggerSoundNs
            if (prevNs != 0L && (t0Ns - prevNs) < minGapNs) {
                return
            }
            lastTriggerSoundNs = t0Ns
        }

        val randUnit = ThreadLocalRandom.current().nextDouble()
        var idx = ClickSoundMath.selectVariation(lastVariation, randUnit)
        if (!loaded[idx]) {
            val fallback = loaded.indexOfFirst { it }
            if (fallback < 0) return
            idx = fallback
        }
        lastVariation = idx

        val sid = soundIds[idx]
        if (sid == 0) return

        val step = burstCounter.getAndIncrement()
        val params = ClickSoundMath.computePlaybackParams(targetCps, isTrigger, step, volumePercent)
        if (params.gain <= 0f) return

        val streamId = sp.play(sid, params.gain, params.gain, 1, 0, params.rate)
        if (ClickSoundMath.DEBUG_TIMING_LOG) {
            val dtUs = (System.nanoTime() - t0Ns) / 1000.0
            Log.d(
                TAG,
                String.format(
                    Locale.ROOT,
                    "CLK var=%d trg=%b cps=%.1f rate=%.3f gain=%.2f dt=%.1fµs",
                    idx + 1, isTrigger, targetCps, params.rate, params.gain, dtUs
                )
            )
        }
        if (streamId != 0) {
            synchronized(streamLock) {
                val prev = activeStreams[streamCursor]
                if (prev != 0) {
                    sp.stop(prev)
                }
                activeStreams[streamCursor] = streamId
                streamCursor = (streamCursor + 1) % activeStreams.size
            }
        }
    }

    fun release() {
        if (released) return
        released = true
        loadedCount = 0
        val sp = pool
        pool = null
        if (sp != null) {
            try { sp.setOnLoadCompleteListener(null) } catch (e: Exception) { }
            try { sp.release() } catch (e: Exception) { }
        }
        synchronized(streamLock) {
            for (i in activeStreams.indices) activeStreams[i] = 0
            streamCursor = 0
        }
        for (i in loaded.indices) {
            loaded[i] = false
            soundIds[i] = 0
        }
    }
}
