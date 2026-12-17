package com.clicklab.app

import android.util.Base64
import kotlin.math.min
import org.json.JSONArray
import org.json.JSONObject

/** Tetik ve Macro davranışı: halka basılıyken ne yapılır. */
object TMode {
    const val SERI = 0
    const val BASILI = 1
    const val TEK = 2
    const val CIFT = 3
    const val BIRAKINCA = 4

    fun title(m: Int): String = when (m) {
        SERI -> "Seri"
        BASILI -> "Basılı"
        TEK -> "Tek"
        CIFT -> "Çift"
        else -> "Bırakınca"
    }

    fun desc(m: Int): String = when (m) {
        SERI -> "Halkayı tuttuğun sürece seri dokunur."
        BASILI -> "Halkayı tuttuğun sürece hedefe basılı tutar."
        TEK -> "Halkaya bastığında bir kez dokunur."
        CIFT -> "Halkaya bastığında iki kez dokunur."
        else -> "Halkayı bıraktığında bir kez dokunur."
    }

    fun label(m: Int): String = when (m) {
        SERI -> "Dokunma"
        BASILI -> "Basılı tut"
        TEK -> "Tek dokunuş"
        CIFT -> "Çift dokunuş"
        else -> "Bırakınca"
    }

    fun icon(m: Int): Int = when (m) {
        SERI -> MI.SERI
        BASILI -> MI.BASILI
        TEK -> MI.TEK
        CIFT -> MI.CIFT
        else -> MI.BIRAKINCA
    }
}

class Tetik(
    var id: Int,
    var name: String,
    var mode: Int,
    var cps: Int,
    var x: Float,
    var y: Float,
    var r: Float,
    var macro: Int,
    // Kendi halkası (macro == -1 iken): oyunda basılacak bölge. Her tetik = halka + dokunma noktası.
    var rx: Float = -1f,
    var ry: Float = -1f,
    var rr: Float = 0.1f
)

/**
 * Macro artık tamamen Tetik mantığıyla çalışır:
 * - TMode (Seri, Basılı, Tek, Çift, Bırakınca)
 * - Maksimum 10 CPS
 * - Kendi halkası (x, y, r) ve dokunma noktası (tx, ty, tr)
 * - Ekranda yalnızca "Macro" yazar.
 */
class Macro(
    var id: Int,
    var name: String,
    var mode: Int,
    var hasRing: Boolean,
    var x: Float,
    var y: Float,
    var r: Float,
    var cps: Int = ClickSoundMath.MACRO_DEFAULT_CPS,
    var tx: Float = -1f,
    var ty: Float = -1f,
    var tr: Float = 0.09f
)

class Keymap {
    companion object {
        const val MAX_TETIK = 8
        const val MAX_MACRO = 4
        const val MIN_CPS = 1
        const val NORMAL_MAX_CPS = 35
        const val GIFT_MAX_CPS = 50
        const val MAX_CPS = 99
        const val MACRO_MAX_CPS = 10

        fun allowedMaxCps(): Int = when {
            Auth.unlocked -> MAX_CPS
            GiftCode.isActive() -> GIFT_MAX_CPS
            else -> NORMAL_MAX_CPS
        }

        fun fromJson(raw: String?): Keymap {
            val km = Keymap()
            if (raw.isNullOrBlank()) return km
            try {
                val o = JSONObject(raw)
                val v2 = o.optBoolean("v2", false)
                val ms = o.optJSONArray("m") ?: JSONArray()
                for (i in 0 until ms.length()) {
                    val j = ms.getJSONObject(i)
                    val rawMode = j.optInt("md", TMode.SERI)
                    val mode = if (v2) rawMode.coerceIn(TMode.SERI, TMode.BIRAKINCA) else TMode.SERI
                    km.macros.add(
                        Macro(
                            j.getInt("i"),
                            "Macro",
                            mode,
                            j.optBoolean("ring", true),
                            j.optDouble("x", 0.2).toFloat(),
                            j.optDouble("y", 0.5).toFloat(),
                            j.optDouble("r", 0.1).toFloat(),
                            ClickSoundMath.resolveDefaultCps(if (j.has("cps")) j.optInt("cps") else null, ClickSoundMath.MACRO_DEFAULT_CPS, MIN_CPS, MACRO_MAX_CPS),
                            j.optDouble("tx", -1.0).toFloat(),
                            j.optDouble("ty", -1.0).toFloat(),
                            j.optDouble("tr", 0.09).toFloat()
                        )
                    )
                }
                val ts = o.optJSONArray("t") ?: JSONArray()
                for (i in 0 until ts.length()) {
                    val j = ts.getJSONObject(i)
                    km.tetiks.add(
                        Tetik(
                            j.getInt("i"), j.optString("n", "Tetik"), j.optInt("md", TMode.SERI),
                            ClickSoundMath.resolveDefaultCps(if (j.has("c")) j.optInt("c") else null, ClickSoundMath.TRIGGER_DEFAULT_CPS, MIN_CPS, MAX_CPS), j.optDouble("x", 0.8).toFloat(),
                            j.optDouble("y", 0.3).toFloat(), j.optDouble("r", 0.09).toFloat(), j.optInt("m", -1),
                            j.optDouble("rx", -1.0).toFloat(), j.optDouble("ry", -1.0).toFloat(),
                            j.optDouble("rr", 0.1).toFloat()
                        )
                    )
                }
            } catch (e: Exception) {
                return Keymap()
            }
            km.sanitize()
            return km
        }

        /** Paylaşım kodu: CL1:<base64>. */
        fun decode(code: String): Keymap? {
            val s = code.trim()
            if (!s.startsWith("CL1:")) return null
            return try {
                val bytes = Base64.decode(s.substring(4), Base64.URL_SAFE or Base64.NO_WRAP)
                fromJson(String(bytes, Charsets.UTF_8))
            } catch (e: Exception) {
                null
            }
        }
    }

    val macros = ArrayList<Macro>()
    val tetiks = ArrayList<Tetik>()

    fun macroById(id: Int): Macro? = macros.firstOrNull { it.id == id }
    fun tetikById(id: Int): Tetik? = tetiks.firstOrNull { it.id == id }

    fun nextTetikId(): Int {
        var i = 1
        while (tetiks.any { it.id == i }) i++
        return i
    }

    fun nextMacroId(): Int {
        var i = 1
        while (macros.any { it.id == i }) i++
        return i
    }

    /** Geçersiz makro bağlantılarını ve sınırları düzeltir. */
    fun sanitize() {
        while (macros.size > MAX_MACRO) macros.removeAt(macros.size - 1)
        while (tetiks.size > MAX_TETIK) tetiks.removeAt(tetiks.size - 1)
        var mk = 0
        for (m in macros) {
            m.name = "Macro"
            m.mode = m.mode.coerceIn(TMode.SERI, TMode.BIRAKINCA)
            m.cps = m.cps.coerceIn(MIN_CPS, MACRO_MAX_CPS)
            m.x = m.x.coerceIn(0f, 1f); m.y = m.y.coerceIn(0f, 1f); m.r = m.r.coerceIn(0.04f, 0.3f)
            if (m.tx < 0f || m.ty < 0f) {
                m.tx = (0.45f + (mk % 4) * 0.08f).coerceIn(0.05f, 0.95f)
                m.ty = (0.45f + (mk / 4) * 0.12f).coerceIn(0.1f, 0.9f)
            }
            m.tx = m.tx.coerceIn(0f, 1f); m.ty = m.ty.coerceIn(0f, 1f); m.tr = m.tr.coerceIn(0.04f, 0.3f)
            mk++
        }
        for (t in tetiks) {
            t.x = t.x.coerceIn(0f, 1f); t.y = t.y.coerceIn(0f, 1f); t.r = t.r.coerceIn(0.04f, 0.3f)
            if (t.macro != -1 && macroById(t.macro) == null) t.macro = -1
            if (t.macro != -1) {
                t.cps = t.cps.coerceIn(MIN_CPS, MACRO_MAX_CPS)
            } else {
                // Normal: max 35, Hediye kodu: max 50, Yetkili: max 99 (paylaşım koduyla da aşılamaz).
                t.cps = t.cps.coerceIn(MIN_CPS, allowedMaxCps())
            }
        }
        // Makroya bağlı olmayan tetik kendi halkasını kullanır; eski kayıtlarda konum yoksa varsayılan ver.
        var k = 0
        for (t in tetiks) {
            if (t.macro != -1) continue
            if (t.rx < 0f || t.ry < 0f) {
                t.rx = (0.86f - (k % 3) * 0.13f).coerceIn(0.05f, 0.95f)
                t.ry = (0.62f - (k / 3) * 0.2f).coerceIn(0.1f, 0.9f)
            }
            t.rx = t.rx.coerceIn(0f, 1f); t.ry = t.ry.coerceIn(0f, 1f); t.rr = t.rr.coerceIn(0.04f, 0.3f)
            k++
        }
    }

    fun toJson(): String {
        val o = JSONObject()
        o.put("v2", true)
        val ms = JSONArray()
        for (m in macros) {
            val j = JSONObject()
            j.put("i", m.id); j.put("n", "Macro"); j.put("md", m.mode); j.put("ring", m.hasRing)
            j.put("x", m.x.toDouble()); j.put("y", m.y.toDouble()); j.put("r", m.r.toDouble())
            j.put("cps", m.cps)
            j.put("tx", m.tx.toDouble()); j.put("ty", m.ty.toDouble()); j.put("tr", m.tr.toDouble())
            ms.put(j)
        }
        val ts = JSONArray()
        for (t in tetiks) {
            val j = JSONObject()
            j.put("i", t.id); j.put("n", t.name); j.put("md", t.mode); j.put("c", t.cps)
            j.put("x", t.x.toDouble()); j.put("y", t.y.toDouble()); j.put("r", t.r.toDouble()); j.put("m", t.macro)
            j.put("rx", t.rx.toDouble()); j.put("ry", t.ry.toDouble()); j.put("rr", t.rr.toDouble())
            ts.put(j)
        }
        o.put("m", ms)
        o.put("t", ts)
        return o.toString()
    }

    fun encode(): String =
        "CL1:" + Base64.encodeToString(toJson().toByteArray(Charsets.UTF_8), Base64.URL_SAFE or Base64.NO_WRAP)

    fun copy(): Keymap = fromJson(toJson())
}
