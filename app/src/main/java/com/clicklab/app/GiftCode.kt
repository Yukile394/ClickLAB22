package com.clicklab.app

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Locale

/**
 * Yetkili tarafından belirlenen özel isimli (en fazla 7 kelimelik) Hediye Kodu sistemi.
 * - Kod oluşturma yetkisi yalnızca Yetkili Giriş (Auth.unlocked) hesabındadır.
 * - Yetkili kendi kod adını (en fazla 7 kelime) ve süresini belirleyebilir.
 * - Herkes kodu girip süreli Kayıt Modu ve Yayıncı Modunu açabilir.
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

    data class CreateResult(val ok: Boolean, val code: String, val message: String)
    data class RedeemResult(val ok: Boolean, val message: String, val durationLabel: String = "")

    private const val PREF_NAME = "clicklab_gift"
    private const val KEY_EXPIRES = "expires_at"
    private const val KEY_USED = "used_codes"
    private const val KEY_CUSTOM_CODES = "custom_codes"
    private const val KEY_LAST_GEN = "last_generated"

    @Volatile private var prefs: SharedPreferences? = null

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

    private fun normalizeCode(raw: String): List<String> =
        raw.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.map { normalizeWord(it) }

    private fun loadCodes(): JSONObject {
        val raw = prefs?.getString(KEY_CUSTOM_CODES, null) ?: return JSONObject()
        return try { JSONObject(raw) } catch (e: Exception) { JSONObject() }
    }

    /** Yalnızca Yetkili Giriş açıkken kendi belirlediği isimle (en fazla 7 kelime) hediye kodu oluşturur. */
    fun createCustom(rawName: String, durationId: Int): CreateResult {
        if (!Auth.unlocked) {
            return CreateResult(false, "", "Kod oluşturmak için Yetkili Giriş gerekli.")
        }
        val words = normalizeCode(rawName)
        if (words.isEmpty()) {
            return CreateResult(false, "", "Kod adı boş olamaz.")
        }
        if (words.size > 7) {
            return CreateResult(false, "", "Kod adı en fazla 7 kelime olabilir (${words.size}/7).")
        }
        val opt = DURATIONS.firstOrNull { it.id == durationId } ?: DURATIONS[0]
        val displayCode = rawName.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ")
        val canonical = words.joinToString(" ")
        val p = prefs ?: return CreateResult(false, "", "Depolama hazır değil.")

        val codes = loadCodes()
        val entry = JSONObject()
        entry.put("ms", opt.ms)
        entry.put("label", opt.label)
        codes.put(canonical, entry)

        // Aynı isimle yeniden oluşturulduysa önceki kullanım kilidini kaldır ki tekrar kullanılabilsin
        val codeHash = sha256(canonical)
        val used = HashSet(p.getStringSet(KEY_USED, emptySet()) ?: emptySet())
        used.remove(codeHash)

        p.edit()
            .putString(KEY_CUSTOM_CODES, codes.toString())
            .putStringSet(KEY_USED, used)
            .putString(KEY_LAST_GEN, displayCode)
            .apply()

        return CreateResult(true, displayCode, "${opt.label} süreli \"$displayCode\" kodu oluşturuldu.")
    }

    fun lastGenerated(): String = prefs?.getString(KEY_LAST_GEN, "") ?: ""

    fun redeem(rawCode: String): RedeemResult {
        val parts = normalizeCode(rawCode)
        if (parts.isEmpty() || parts.size > 7) {
            return RedeemResult(false, "Hediye kodu 1 ile 7 kelime arasında olmalıdır.")
        }
        val canonical = parts.joinToString(" ")
        val p = prefs ?: return RedeemResult(false, "Depolama hazır değil.")

        val codes = loadCodes()
        val entry = codes.optJSONObject(canonical)
            ?: return RedeemResult(false, "Geçersiz hediye kodu.")

        val codeHash = sha256(canonical)
        val used = p.getStringSet(KEY_USED, emptySet()) ?: emptySet()
        if (codeHash in used) {
            return RedeemResult(false, "Bu hediye kodu daha önce kullanıldı.")
        }

        val ms = entry.optLong("ms", 0L)
        val label = entry.optString("label", "")
        if (ms <= 0L) return RedeemResult(false, "Geçersiz kod süresi.")

        val now = System.currentTimeMillis()
        val curExp = p.getLong(KEY_EXPIRES, 0L)
        val baseTime = if (curExp > now) curExp else now
        val newExp = baseTime + ms

        val newUsed = HashSet(used)
        newUsed.add(codeHash)
        p.edit()
            .putLong(KEY_EXPIRES, newExp)
            .putStringSet(KEY_USED, newUsed)
            .apply()

        return RedeemResult(true, "$label süreli Hediye Kodu aktif edildi!", label)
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
