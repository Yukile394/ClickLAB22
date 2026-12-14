package com.clicklab.app

import android.content.Context
import android.content.SharedPreferences
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale

/**
 * 7 kelimelik çevrimdışı doğrulanabilen Hediye Kodu sistemi.
 * - Kod oluşturma yetkisi yalnızca Yetkili Giriş (Auth.unlocked) hesabındadır.
 * - Herkes 7 kelimelik kodu girip süreli Kayıt Modu ve Yayıncı Modunu açabilir.
 */
object GiftCode {

    data class DurationOption(val id: Int, val label: String, val ms: Long)

    val DURATIONS = listOf(
        DurationOption(0, "1 Saat", 1L * 3600_000L),
        DurationOption(1, "2 Saat", 2L * 3600_000L),
        DurationOption(2, "7 Saat", 7L * 3600_000L),
        DurationOption(3, "12 Saat", 12L * 3600_000L),
        DurationOption(4, "1 Gün", 24L * 3600_000L),
        DurationOption(5, "3 Gün", 3L * 24L * 3600_000L),
        DurationOption(6, "7 Gün", 7L * 24L * 3600_000L),
        DurationOption(7, "30 Gün", 30L * 24L * 3600_000L)
    )

    data class RedeemResult(val ok: Boolean, val message: String, val durationLabel: String = "")

    private const val SECRET = "ClickLab_G1ft_2026_v1_#99"
    private const val PREF_NAME = "clicklab_gift"
    private const val KEY_EXPIRES = "expires_at"
    private const val KEY_USED = "used_codes"
    private const val KEY_LAST_GEN = "last_generated"

    @Volatile private var prefs: SharedPreferences? = null
    private val rng = SecureRandom()

    // 256 adet kısa, yazımı kolay, benzersiz kelime (8 bit / kelime -> 7 kelime = 56 bit)
    private val WORDS = arrayOf(
        "ada", "ahsap", "akil", "akrep", "alev", "altin", "amber", "anem", "anka", "arazi",
        "arda", "ari", "arma", "aslan", "atlas", "atlet", "avci", "ayaz", "ayna", "azim",
        "badem", "bahar", "bakir", "balon", "baris", "baski", "basak", "bati", "bayir", "bekci",
        "belge", "berk", "besin", "beyaz", "biber", "bilge", "bilet", "bina", "birim", "bitki",
        "blok", "boga", "bora", "borc", "boya", "bozkir", "bronz", "bucak", "bugu", "bulut",
        "burc", "buzul", "cadi", "cam", "canli", "cephe", "cesur", "cevik", "ceviz", "cicek",
        "cift", "cizgi", "dag", "dalga", "damla", "defne", "deger", "delil", "demir", "denge",
        "deniz", "dere", "deri", "deste", "devir", "diken", "direk", "dizi", "doga", "dogu",
        "dolu", "donuk", "doruk", "dost", "duman", "durak", "duvar", "duygu", "duzen", "ebru",
        "efekt", "egim", "ekip", "eklem", "ekran", "elmas", "elma", "emek", "emir", "ender",
        "enerji", "engel", "enlem", "erdi", "erik", "erken", "esans", "eser", "esik", "eski",
        "etki", "evren", "eylem", "fener", "ferah", "fidan", "fikir", "filiz", "firtina", "flora",
        "fokus", "forma", "fosil", "fuar", "futbol", "galip", "garaj", "gazel", "gece", "gecit",
        "gemi", "genc", "genis", "gercek", "geyik", "girdi", "gizem", "gok", "golge", "gonul",
        "gorun", "gozde", "grafik", "granit", "gurur", "guzel", "haber", "hacim", "hafif", "hakim",
        "halka", "hamle", "han", "harita", "hasat", "hava", "hayal", "hazar", "hedef", "hekim",
        "helva", "heves", "hizli", "hobi", "horoz", "hudut", "hukuk", "hurma", "ilac", "ilham",
        "ilke", "imza", "ince", "inci", "inme", "ipek", "irade", "isik", "isim", "islem",
        "izci", "joker", "kablo", "kader", "kafes", "kahve", "kalem", "kalip", "kalkan", "kalp",
        "kanal", "kanat", "kapak", "kapi", "kaptan", "karar", "kargo", "karin", "kartal", "kasir",
        "kask", "katki", "kavak", "kaya", "kayik", "kayit", "kazan", "kekik", "kemer", "kenar",
        "kendi", "kent", "kerem", "kesif", "keskin", "keten", "kibrit", "kilavuz", "kilic", "kilif",
        "kilit", "kimya", "kip", "kiraz", "kirec", "kisi", "kitap", "kivam", "kiyi", "kizil",
        "klip", "kobra", "koc", "kod", "koku", "kolay", "kolon", "komut", "konak", "konu",
        "kopya", "koru", "kral", "krem", "kriter", "kroki", "kubbe", "kucuk", "kugu", "kule",
        "kulup", "kum", "kumas", "kupa", "kurak", "kural"
    )

    private val WORD_TO_INDEX: Map<String, Int> by lazy {
        HashMap<String, Int>(WORDS.size).apply {
            for (i in WORDS.indices) put(WORDS[i], i)
        }
    }

    fun attach(ctx: Context) {
        if (prefs != null) return
        prefs = ctx.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
    }

    private fun normalizeWord(w: String): String {
        return w.trim().lowercase(Locale.ROOT)
            .replace('ı', 'i')
            .replace('ğ', 'g')
            .replace('ü', 'u')
            .replace('ş', 's')
            .replace('ö', 'o')
            .replace('ç', 'c')
    }

    private fun signBytes(b0: Int, b1: Int, b2: Int, b3: Int): IntArray {
        val input = "$SECRET|$b0|$b1|$b2|$b3"
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return intArrayOf(
            digest[0].toInt() and 0xFF,
            digest[1].toInt() and 0xFF,
            digest[2].toInt() and 0xFF
        )
    }

    /** Yalnızca Yetkili Giriş açıkken 7 kelimelik hediye kodu üretir. */
    fun generate(durationId: Int): String? {
        if (!Auth.unlocked) return null
        val opt = DURATIONS.firstOrNull { it.id == durationId } ?: DURATIONS[0]
        val b0 = opt.id and 0xFF
        val b1 = rng.nextInt(256)
        val b2 = rng.nextInt(256)
        val b3 = rng.nextInt(256)
        val sig = signBytes(b0, b1, b2, b3)
        val code = listOf(
            WORDS[b0], WORDS[b1], WORDS[b2], WORDS[b3],
            WORDS[sig[0]], WORDS[sig[1]], WORDS[sig[2]]
        ).joinToString(" ")
        prefs?.edit()?.putString(KEY_LAST_GEN, code)?.apply()
        return code
    }

    fun lastGenerated(): String = prefs?.getString(KEY_LAST_GEN, "") ?: ""

    fun redeem(rawCode: String): RedeemResult {
        val parts = rawCode.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.map { normalizeWord(it) }
        if (parts.size != 7) {
            return RedeemResult(false, "Hediye kodu tam 7 kelimeden oluşmalıdır (${parts.size}/7).")
        }
        val idx = IntArray(7)
        for (i in 0 until 7) {
            val v = WORD_TO_INDEX[parts[i]]
                ?: return RedeemResult(false, "Geçersiz kelime: \"${parts[i]}\".")
            idx[i] = v
        }
        val sig = signBytes(idx[0], idx[1], idx[2], idx[3])
        if (idx[4] != sig[0] || idx[5] != sig[1] || idx[6] != sig[2]) {
            return RedeemResult(false, "Hediye kodu doğrulanamadı.")
        }
        val opt = DURATIONS.firstOrNull { it.id == idx[0] }
            ?: return RedeemResult(false, "Bilinmeyen kod süresi.")

        val canonical = parts.joinToString(" ")
        val codeHash = sha256(canonical)
        val p = prefs ?: return RedeemResult(false, "Depolama hazır değil.")
        val used = p.getStringSet(KEY_USED, emptySet()) ?: emptySet()
        if (codeHash in used) {
            return RedeemResult(false, "Bu hediye kodu daha önce kullanıldı.")
        }

        val now = System.currentTimeMillis()
        val curExp = p.getLong(KEY_EXPIRES, 0L)
        val baseTime = if (curExp > now) curExp else now
        val newExp = baseTime + opt.ms

        val newUsed = HashSet(used)
        newUsed.add(codeHash)
        p.edit()
            .putLong(KEY_EXPIRES, newExp)
            .putStringSet(KEY_USED, newUsed)
            .apply()

        return RedeemResult(true, "${opt.label} süreli Hediye Kodu aktif edildi!", opt.label)
    }

    fun remainingMs(): Long {
        val exp = prefs?.getLong(KEY_EXPIRES, 0L) ?: 0L
        val rem = exp - System.currentTimeMillis()
        return if (rem > 0L) rem else 0L
    }

    fun isActive(): Boolean = remainingMs() > 0L

    fun formatRemaining(ms: Long = remainingMs()): String {
        if (ms <= 0L) return "Süresi doldu"
        val totalSec = ms / 1000L
        val days = totalSec / 86400L
        val hours = (totalSec % 86400L) / 3600L
        val mins = (totalSec % 3600L) / 60L
        val secs = totalSec % 60L
        return if (days > 0L) {
            String.format(Locale.ROOT, "%dg %02ds %02dd %02dsn", days, hours, mins, secs)
        } else {
            String.format(Locale.ROOT, "%02d:%02d:%02d", hours, mins, secs)
        }
    }

    private fun sha256(s: String): String {
        val d = MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(d.size * 2)
        for (b in d) sb.append(String.format(Locale.ROOT, "%02x", b))
        return sb.toString()
    }
}
