package com.clicklab.app

import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool
import android.util.Log
import java.util.concurrent.ThreadLocalRandom

/**
 * Gerçek kayıtlardan türetilmiş sesleri çalan SoundPool motoru.
 * - Tek tıklama: single_click kaydı.
 * - Hızlı tıklama: click_sound kaydından kesilmiş 21 tek-tıklama dilimi, her tıklamaya kendi dilimi çalar
 *   (ClickSoundMath.plan karar verir; tıklama atlanmaz, yapay yavaşlatma yoktur).
 * - CoreService.onCreate() içinde preload edilir ve sessiz warm-up yapılır.
 */
class ClickSoundEngine private constructor(context: Context) {

    companion object {
        private const val TAG = "ClickSound"

        /** Index 0 = tek tıklama, 1..BURST_COUNT = hızlı tıklama dilimleri (kayıt sırasıyla). */
        /** Sıra ClickSoundMath.plan ile aynı: önce SINGLE_VARIANTS tek tıklama, sonra dilim*BURST_VARIANTS+varyant. */
        private val RES_IDS = intArrayOf(
            R.raw.click_single,
            R.raw.click_single_2,
            R.raw.click_single_3,
            R.raw.click_single_4,
            R.raw.click_single_5,
            R.raw.click_single_6,
            R.raw.click_burst_01,
            R.raw.click_burst_01_2,
            R.raw.click_burst_01_3,
            R.raw.click_burst_02,
            R.raw.click_burst_02_2,
            R.raw.click_burst_02_3,
            R.raw.click_burst_03,
            R.raw.click_burst_03_2,
            R.raw.click_burst_03_3,
            R.raw.click_burst_04,
            R.raw.click_burst_04_2,
            R.raw.click_burst_04_3,
            R.raw.click_burst_05,
            R.raw.click_burst_05_2,
            R.raw.click_burst_05_3,
            R.raw.click_burst_06,
            R.raw.click_burst_06_2,
            R.raw.click_burst_06_3,
            R.raw.click_burst_07,
            R.raw.click_burst_07_2,
            R.raw.click_burst_07_3,
            R.raw.click_burst_08,
            R.raw.click_burst_08_2,
            R.raw.click_burst_08_3,
            R.raw.click_burst_09,
            R.raw.click_burst_09_2,
            R.raw.click_burst_09_3,
            R.raw.click_burst_10,
            R.raw.click_burst_10_2,
            R.raw.click_burst_10_3,
            R.raw.click_burst_11,
            R.raw.click_burst_11_2,
            R.raw.click_burst_11_3,
            R.raw.click_burst_12,
            R.raw.click_burst_12_2,
            R.raw.click_burst_12_3,
            R.raw.click_burst_13,
            R.raw.click_burst_13_2,
            R.raw.click_burst_13_3,
            R.raw.click_burst_14,
            R.raw.click_burst_14_2,
            R.raw.click_burst_14_3,
            R.raw.click_burst_15,
            R.raw.click_burst_15_2,
            R.raw.click_burst_15_3,
            R.raw.click_burst_16,
            R.raw.click_burst_16_2,
            R.raw.click_burst_16_3,
            R.raw.click_burst_17,
            R.raw.click_burst_17_2,
            R.raw.click_burst_17_3,
            R.raw.click_burst_18,
            R.raw.click_burst_18_2,
            R.raw.click_burst_18_3,
            R.raw.click_burst_19,
            R.raw.click_burst_19_2,
            R.raw.click_burst_19_3,
            R.raw.click_burst_20,
            R.raw.click_burst_20_2,
            R.raw.click_burst_20_3,
            R.raw.click_burst_21,
            R.raw.click_burst_21_2,
            R.raw.click_burst_21_3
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

    private val tracker = ClickSoundMath.Tracker()
    private val planLock = Any()
    private val gate = ClickSoundMath.Gate()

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
                    markUnavailable("Ses #${idx + 1} yüklenemedi (status=$status)")
                } else {
                    loaded[idx] = true
                    loadedCount++
                    poolRef.play(sampleId, 0f, 0f, 0, 0, 1.0f)
                }
            }
            for (i in RES_IDS.indices) {
                val sid = sp.load(appCtx, RES_IDS[i], 1)
                if (sid == 0) {
                    markUnavailable("Ses #${i + 1} kaynağı yüklenemedi")
                    return
                }
                soundIds[i] = sid
            }
        } catch (t: Throwable) {
            markUnavailable("Ses havuzu başlatılamadı: ${t.message ?: t.javaClass.simpleName}")
        }
    }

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

        val plan = synchronized(planLock) {
            if (!gate.allow(isTrigger, t0Ns)) return
            val rnd = ThreadLocalRandom.current()
            ClickSoundMath.plan(tracker, t0Ns, targetCps, volumePercent, rnd)
        }
        if (plan.gain <= 0f) return

        var idx = plan.sample
        if (idx !in loaded.indices || !loaded[idx]) {
            idx = loaded.indexOfFirst { it }
            if (idx < 0) return
        }
        val sid = soundIds[idx]
        if (sid == 0) return

        val streamId = sp.play(sid, plan.gain, plan.gain, 1, 0, plan.rate)
        if (streamId != 0) {
            synchronized(streamLock) {
                val prev = activeStreams[streamCursor]
                if (prev != 0) sp.stop(prev)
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
