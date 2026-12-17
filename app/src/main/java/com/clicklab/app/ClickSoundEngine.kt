package com.clicklab.app

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaMetadataRetriever
import android.media.SoundPool
import android.net.Uri
import android.util.Log
import java.util.Locale

/**
 * Tek sesli (click_sound_2.wav), açılışta yüklenen ve sessiz ısınma (warm-up) yapan SoundPool motoru.
 * - Ses 1, 3 ve 4 belleğe yüklenmez ve çalınmaz; dosyalar diskte korunur.
 * - MAX_STREAMS (8) ses havuzuyla üst üste binmeyi destekler; dolduğunda en eski sesi durdurur.
 * - Tıklama veya render iş parçacığında bloklamaz; diske veya çözücüye asla dokunmaz.
 */
class ClickSoundEngine(
    context: Context,
    private val resId: Int = DEFAULT_RES_ID
) {
    companion object {
        private const val TAG = "ClickSound"
        /** Eski tabloda 5 CPS'e karşılık gelen ses 2 (click_sound_2.wav). */
        val DEFAULT_RES_ID: Int = R.raw.click_sound_2
    }

    private val appCtx = context.applicationContext
    private var pool: SoundPool? = null
    private var soundId: Int = 0
    @Volatile private var loaded = false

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
            Log.w(TAG, "Tıklama sesi kullanılamıyor: $reason")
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
                if (released || sampleId != soundId) return@setOnLoadCompleteListener
                if (status != 0) {
                    markUnavailable("${ClickSoundMath.CLICK_SOUND_FILE} yüklenemedi (status=$status)")
                } else {
                    loaded = true
                    // İlk tıklamada SoundPool/AudioFlinger uyanma gecikmesini azaltmak için sessiz ısınma çağrısı.
                    poolRef.play(sampleId, 0f, 0f, 0, 0, 1.0f)
                }
            }
            logSampleInfo(resId)
            val sid = sp.load(appCtx, resId, 1)
            if (sid == 0) {
                markUnavailable("${ClickSoundMath.CLICK_SOUND_FILE} kaynağı yüklenemedi")
                return
            }
            soundId = sid
        } catch (t: Throwable) {
            markUnavailable("Ses havuzu başlatılamadı: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    private fun logSampleInfo(targetResId: Int) {
        val mmr = MediaMetadataRetriever()
        try {
            val uri = Uri.parse("android.resource://${appCtx.packageName}/$targetResId")
            mmr.setDataSource(appCtx, uri)
            val durStr = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
            val durMs = durStr?.toDoubleOrNull() ?: ClickSoundMath.UNSET
            val overlap = ClickSoundMath.overlapCps(durMs)
            if (durMs.isFinite() && durMs > 0.0) {
                Log.i(
                    TAG,
                    String.format(
                        Locale.ROOT,
                        "%s yüklendi: süre=%.2fms, örtüşme eşiği=%.2f CPS, ölçülmüş başlangıç sessizliği(-40dBFS)=%.2fms",
                        ClickSoundMath.CLICK_SOUND_FILE,
                        durMs,
                        overlap,
                        ClickSoundMath.MEASURED_LEADING_SILENCE_MS
                    )
                )
            } else {
                Log.i(TAG, "${ClickSoundMath.CLICK_SOUND_FILE} yüklendi: süre=bilinmiyor")
            }
        } catch (e: Exception) {
            Log.i(TAG, "${ClickSoundMath.CLICK_SOUND_FILE} süresi okunamadı: ${e.javaClass.simpleName}")
        } finally {
            try { mmr.release() } catch (e: Exception) { }
        }
    }

    /**
     * Tıklama başarıyla gönderildikten sonra çağrılır.
     * - Kapalı veya yetkisizse tek bir ucuz bayrak kontrolü yapıp çıkar.
     * - O(1), bloklamayan çağrı.
     * - t0Ns: tıklamanın gönderildiği monotonik zaman (System.nanoTime()).
     */
    fun playForCps(
        targetCps: Double,
        enabled: Boolean,
        authorized: Boolean,
        t0Ns: Long = System.nanoTime()
    ) {
        if (!enabled || !authorized || unavailable || released) return
        if (!ClickSoundMath.shouldPlaySound(targetCps)) return
        if (!loaded) return
        val sp = pool ?: return
        val sid = soundId
        if (sid == 0) return

        val gain = ClickSoundMath.SHARED_GAIN
        val streamId = sp.play(sid, gain, gain, 1, 0, 1.0f)
        val t1Ns = System.nanoTime()
        if (ClickSoundMath.DEBUG_TIMING_LOG) {
            // Android SoundPool donanım çıkış zaman damgası (t2) sunmaz; dürüstçe N/A raporlanır.
            val dtUs = (t1Ns - t0Ns) / 1000.0
            Log.d(
                TAG,
                String.format(
                    Locale.ROOT,
                    "TIMING cps=%.1f t0=%d t1=%d t1-t0=%.1fµs t2=N/A(SoundPool)",
                    targetCps, t0Ns, t1Ns, dtUs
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

    /** Başarısız başlatma ve normal kapanışta ortak temizlik yolu. */
    fun release() {
        if (released) return
        released = true
        loaded = false
        soundId = 0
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
    }
}
