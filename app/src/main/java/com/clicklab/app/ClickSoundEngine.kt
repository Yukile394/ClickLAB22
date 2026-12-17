package com.clicklab.app

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaMetadataRetriever
import android.media.SoundPool
import android.net.Uri
import android.util.Log
import java.util.Locale

/**
 * Dört tıklama sesini açılışta bir kez belleğe yükleyen, bloklamayan SoundPool motoru.
 * - Tıklama yolunda diske veya çözücüye asla dokunmaz.
 * - MAX_STREAMS (8) ses havuzuyla üst üste binen sesleri destekler; dolduğunda en eski/düşük öncelikli ses kesilir.
 * - Hata durumunda "kullanılamıyor" durumuna geçer, tek kez log yazar, çökmez.
 */
class ClickSoundEngine(
    context: Context,
    private val resIds: IntArray = DEFAULT_RES_IDS
) {
    companion object {
        private const val TAG = "ClickSound"

        /**
         * Dosya eşleştirmesi (yüklenen dosyalar değiştirilmeden res/raw içine kopyalandı):
         * 1 -> click_sound_1.mp3 (4153.47 ms, örtüşme CPS: 0.24)
         * 2 -> click_sound_2.wav (4109.93 ms, örtüşme CPS: 0.24)
         * 3 -> click_sound_3.mp3 (130.61 ms, örtüşme CPS: 7.66)
         * 4 -> click_sound_4.wav (100.00 ms, örtüşme CPS: 10.00)
         */
        val DEFAULT_RES_IDS = intArrayOf(
            R.raw.click_sound_1,
            R.raw.click_sound_2,
            R.raw.click_sound_3,
            R.raw.click_sound_4
        )
    }

    private val appCtx = context.applicationContext
    private var pool: SoundPool? = null
    private val soundIds = IntArray(4)
    private val loaded = BooleanArray(4)

    @Volatile private var released = false
    @Volatile var unavailable = false
        private set
    @Volatile var unavailableReason = ""
        private set
    private var errorLogged = false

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
        if (resIds.size != 4) {
            markUnavailable("4 ses kaynağı gerekli (bulunan: ${resIds.size})")
            return
        }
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
            sp.setOnLoadCompleteListener { _, sampleId, status ->
                if (released) return@setOnLoadCompleteListener
                val idx = soundIds.indexOf(sampleId)
                if (idx < 0) return@setOnLoadCompleteListener
                if (status != 0) {
                    markUnavailable("Ses #$idx yüklenemedi (status=$status)")
                } else {
                    loaded[idx] = true
                }
            }
            for (i in 0 until 4) {
                logSampleDuration(i, resIds[i])
                val sid = sp.load(appCtx, resIds[i], 1)
                if (sid == 0) {
                    markUnavailable("Ses #$i kaynağı yüklenemedi")
                    return
                }
                soundIds[i] = sid
            }
        } catch (t: Throwable) {
            markUnavailable("Ses havuzu başlatılamadı: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    private fun logSampleDuration(idx: Int, resId: Int) {
        val mmr = MediaMetadataRetriever()
        try {
            val uri = Uri.parse("android.resource://${appCtx.packageName}/$resId")
            mmr.setDataSource(appCtx, uri)
            val durStr = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
            val durMs = durStr?.toDoubleOrNull() ?: ClickSoundMath.UNSET
            val overlap = ClickSoundMath.overlapCps(durMs)
            if (durMs.isFinite() && durMs > 0.0) {
                Log.i(
                    TAG,
                    String.format(
                        Locale.ROOT,
                        "Ses %d yüklendi: süre=%.2fms, üst üste binme eşiği=%.2f CPS",
                        idx + 1, durMs, overlap
                    )
                )
            } else {
                Log.i(TAG, "Ses ${idx + 1} yüklendi: süre=bilinmiyor")
            }
        } catch (e: Exception) {
            Log.i(TAG, "Ses ${idx + 1} süresi okunamadı: ${e.javaClass.simpleName}")
        } finally {
            try { mmr.release() } catch (e: Exception) { }
        }
    }

    /**
     * Tıklama başarıyla gönderildikten sonra çağrılır.
     * - Kapalı veya yetkisizse tek bir ucuz bayrak kontrolü yapıp çıkar.
     * - O(1), bloklamayan çağrı.
     */
    fun playForCps(targetCps: Double, enabled: Boolean, authorized: Boolean) {
        if (!enabled || !authorized || unavailable || released) return
        val tier = ClickSoundMath.selectSoundTier(targetCps)
        if (tier <= 0 || tier > 4) return
        val idx = tier - 1
        if (!loaded[idx]) return
        val sp = pool ?: return
        val sid = soundIds[idx]
        if (sid == 0) return

        val gain = ClickSoundMath.SHARED_GAIN
        val streamId = sp.play(sid, gain, gain, 1, 0, 1.0f)
        if (streamId != 0) {
            synchronized(streamLock) {
                val prev = activeStreams[streamCursor]
                if (prev != 0) {
                    // Havuz dolduğunda en eski sesi temizle (SoundPool ayrıca maxStreams sınırını da uygular).
                    sp.stop(prev)
                }
                activeStreams[streamCursor] = streamId
                streamCursor = (streamCursor + 1) % activeStreams.size
            }
        }
    }

    /** Başarısız başlatma ve normal kapanışta ortak temizlik yolu. */
    fun release() {
        if (released) return
        released = true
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
