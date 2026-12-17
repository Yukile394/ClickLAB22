package com.clicklab.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.PixelFormat
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.Display
import android.view.Surface
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.WindowManager.LayoutParams as WLP
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Oyunun üstündeki ClickLab katmanı: yüzen düğme, ClickGUI, tuş haritası düzenleyici (halkalar + tetikler + macrolar)
 * ve çalışma modu. Tüm pencereler FLAG_NOT_FOCUSABLE; halkalar ve paneller dışındaki her dokunuş
 * doğrudan oyuna gider. Dokunuşlar InputServer üzerinden gerçek giriş kanalına enjekte edilir.
 */
class GameSession(
    private val svc: Context,
    private val pkg: String,
    private val store: Store,
    private val cmd: ServerClient,
    private val onExit: () -> Unit
) {
    private val wm = svc.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val dm = svc.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    private val sm = svc.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val imm = svc.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
    private val handler = Handler(Looper.getMainLooper())
    private fun dp(v: Int): Int = svc.dp(v)

    private var screenW = 0
    private var screenH = 0
    private val portrait: Boolean get() = screenH >= screenW
    private val base: Float get() = min(screenW, screenH).toFloat()

    private var km = Keymap()
    private var backup = ""
    private var editing = false
    private var shown = false
    private var elementsHidden = false
    private var focusHeld = false
    @Volatile private var masterEnabled = true
    @Volatile private var clickSoundsEnabled = false
    @Volatile private var clickSoundVolume = ClickSoundMath.DEFAULT_VOLUME_PERCENT
    private val soundEngine = ClickSoundEngine.get(svc)
    private val toggled = HashSet<Int>()

    private val baseFlags = WLP.FLAG_NOT_FOCUSABLE or WLP.FLAG_NOT_TOUCH_MODAL or
        WLP.FLAG_LAYOUT_IN_SCREEN or WLP.FLAG_LAYOUT_NO_LIMITS or WLP.FLAG_SPLIT_TOUCH

    private fun effectiveStreamerZeroOpacity(): Boolean =
        store.streamerMode() && GiftCode.isActive()

    private fun winFlags(extra: Int = 0): Int = baseFlags or extra

    private val attached = HashSet<View>()

    private var fab: LogoView? = null
    private var fabP: WLP? = null
    private var bar: View? = null
    private var sheet: FrameLayout? = null
    private var sheetP: WLP? = null
    private var sheetLeft = false
    private var counter: TextView? = null
    private val els = ArrayList<El>()
    private var link: View? = null
    private var evt: EventClient? = null
    @Volatile private var observe = false
    @Volatile private var evtReady = false
    private var emptyCard: View? = null
    private var selectedKey = ""
    private var giftTicker: Runnable? = null
    private var lastRot = -1
    private var screenChangeRun: Runnable? = null
    private var rotCheckTries = 0
    @Volatile private var motionGuardUntil = 0L
    private var sensorRegistered = false
    private var lastAccelMag = 9.81f
    private var accelInit = false

    private val motionListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (event.sensor.type != Sensor.TYPE_ACCELEROMETER) return
            val ax = event.values[0]
            val ay = event.values[1]
            val az = event.values[2]
            val mag = kotlin.math.sqrt((ax * ax + ay * ay + az * az).toDouble()).toFloat()
            if (!accelInit) {
                accelInit = true
                lastAccelMag = mag
                return
            }
            val delta = abs(mag - lastAccelMag)
            lastAccelMag = mag
            // Yalnızca sert darbe, düşürme veya ani sarsıntıda yanlış tetiklemeyi engelle (normal jiroskop nişanını etkilemez)
            if (delta > 16f || mag > 26f) {
                motionGuardUntil = SystemClock.uptimeMillis() + 280L
            }
        }
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    private fun registerMotionSensor() {
        if (sensorRegistered) return
        val s = sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return
        accelInit = false
        sensorRegistered = try {
            sm.registerListener(motionListener, s, SensorManager.SENSOR_DELAY_UI)
        } catch (e: Exception) {
            false
        }
    }

    private fun unregisterMotionSensor() {
        if (!sensorRegistered) return
        sensorRegistered = false
        try { sm?.unregisterListener(motionListener) } catch (e: Exception) { }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY) applyStreamerOpacityToAll()
        }
        override fun onDisplayRemoved(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY) applyStreamerOpacityToAll()
        }
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) onScreenChanged()
        }
    }

    private fun currentRotation(): Int =
        try { dm.getDisplay(Display.DEFAULT_DISPLAY).rotation } catch (e: Exception) { Surface.ROTATION_0 }

    private fun sendScreen() {
        val rot = currentRotation()
        cmd.send("SCR $rot $screenW $screenH")
        cmd.send("MODE ${store.injMode()}")
        cmd.send("DEVMODE ${store.devMode()}")
        cmd.send("MAXCPS ${Keymap.allowedMaxCps()}")
    }

    init {
        measureScreen()
        lastRot = currentRotation()
        sendScreen()
        clickSoundsEnabled = store.clickSounds()
        clickSoundVolume = store.clickSoundVolume()
        km = store.keymap(pkg, portrait)
        dm.registerDisplayListener(displayListener, handler)
    }

    fun isRenaming(): Boolean = focusHeld

    // ---------- yaşam döngüsü ----------

    fun setShown(v: Boolean) {
        if (v == shown) return
        shown = v
        if (v) {
            showAll()
        } else {
            cancelGrabRunnables()
            hideAll()
            cmd.send("STOPALL")
            toggled.clear()
        }
    }

    fun destroy() {
        shown = false
        screenChangeRun?.let { handler.removeCallbacks(it) }
        screenChangeRun = null
        unregisterMotionSensor()
        cancelGrabRunnables()
        stopGiftTicker()
        cmd.send("GRAB 0")
        evt?.stop()
        evt = null
        hideAll()
        try { dm.unregisterDisplayListener(displayListener) } catch (e: Exception) { }
        handler.removeCallbacksAndMessages(null)
    }

    private fun measureScreen() {
        val b = wm.maximumWindowMetrics.bounds
        screenW = b.width()
        screenH = b.height()
    }

    private fun onScreenChanged() {
        cmd.send("STOPALL")
        toggled.clear()
        for (e in els) {
            if (e.firing) {
                e.firing = false
                e.invalidate()
            }
        }
        motionGuardUntil = SystemClock.uptimeMillis() + 350L
        screenChangeRun?.let { handler.removeCallbacks(it) }
        rotCheckTries = 0
        val r = Runnable { applyScreenChange() }
        screenChangeRun = r
        handler.postDelayed(r, 120L)
    }

    private fun applyScreenChange() {
        screenChangeRun = null
        val b = wm.maximumWindowMetrics.bounds
        val rot = currentRotation()
        val rotLandscape = rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270
        val boundsLandscape = b.width() > b.height()
        if (rotLandscape != boundsLandscape && rotCheckTries < 4) {
            rotCheckTries++
            val r = Runnable { applyScreenChange() }
            screenChangeRun = r
            handler.postDelayed(r, 80L)
            return
        }
        val dimsChanged = b.width() != screenW || b.height() != screenH
        val rotChanged = rot != lastRot
        if (!dimsChanged && !rotChanged) {
            sendScreen()
            sendRings()
            return
        }
        lastRot = rot
        val was = shown
        if (was) hideAll()
        editing = false
        selectedKey = ""
        screenW = b.width()
        screenH = b.height()
        sendScreen()
        km = store.keymap(pkg, portrait)
        if (was) showAll()
    }

    private fun sendRings() {
        cmd.send("RINGCLR")
        if (!masterEnabled) return
        for (m in km.macros) {
            if (!m.hasRing) continue
            val e = findEl("m${m.id}") ?: continue
            cmd.send("RING ${m.id} ${e.centerX().toInt()} ${e.centerY().toInt()} ${e.rPx.toInt()}")
        }
        for (t in km.tetiks) {
            if (t.macro != -1) continue
            val e = findEl("r${t.id}") ?: continue
            cmd.send("RING ${1000 + t.id} ${e.centerX().toInt()} ${e.centerY().toInt()} ${e.rPx.toInt()}")
        }
    }

    private var hbOn = false
    private var grabDelayRun: Runnable? = null
    private val hbRun = object : Runnable {
        override fun run() {
            if (shown && !editing && observe && masterEnabled) {
                cmd.send("GRAB 1")
                handler.postDelayed(this, 1000)
            } else {
                hbOn = false
            }
        }
    }

    private fun cancelGrabRunnables() {
        hbOn = false
        handler.removeCallbacks(hbRun)
        grabDelayRun?.let { handler.removeCallbacks(it) }
        grabDelayRun = null
    }

    private fun syncGrab() {
        if (shown && !editing && observe && masterEnabled) {
            if (hbOn) {
                cmd.send("GRAB 1")
            } else {
                hbOn = true
                val r = Runnable {
                    grabDelayRun = null
                    if (shown && !editing && observe && masterEnabled) {
                        sendScreen()
                        sendRings()
                        cmd.send("GRAB 2")
                    }
                }
                grabDelayRun = r
                handler.postDelayed(r, 250)
                handler.postDelayed(hbRun, 1000)
            }
        } else {
            cancelGrabRunnables()
            cmd.send("GRAB 0")
        }
    }

    private fun startEvents() {
        if (evt != null) return
        val c = EventClient(store.token(), { ok ->
            handler.post {
                evtReady = ok
                val obs = ok && store.grab()
                if (!ok) {
                    cmd.send("STOPALL")
                    toggled.clear()
                    for (e in els) { if (e.firing) { e.firing = false; e.invalidate() } }
                }
                if (observe != obs) {
                    observe = obs
                    if (shown) rebuildElements()
                } else if (ok && shown) {
                    sendRings()
                }
                syncGrab()
            }
        }, { line ->
            if (line.startsWith("CLK ")) {
                if (clickSoundsEnabled && masterEnabled && Auth.unlocked) {
                    val parts = line.split(" ")
                    val key = parts.getOrNull(1) ?: ""
                    val cps = parts.getOrNull(2)?.toDoubleOrNull() ?: Double.NaN
                    onClickDispatched(cps, key.startsWith("t"))
                }
            } else {
                handler.post { onRingEvent(line) }
            }
        })
        evt = c
        c.start()
    }

    private fun onRingEvent(line: String) {
        if (!shown || editing || !masterEnabled) return
        val parts = line.split(" ")
        if (parts.size < 2) return
        val id = parts[1].toIntOrNull() ?: return
        val guarded = parts[0] == "RD" && SystemClock.uptimeMillis() < motionGuardUntil
        if (guarded) return
        if (id >= 1000) {
            val t = km.tetikById(id - 1000) ?: return
            val el = findEl("r${t.id}")
            when (parts[0]) {
                "RD" -> { el?.firing = true; el?.invalidate(); tDown(t, false) }
                "RU" -> { el?.firing = false; el?.invalidate(); tUp(t, false) }
            }
            return
        }
        val m = km.macroById(id) ?: return
        val el = findEl("m$id")
        when (parts[0]) {
            "RD" -> { el?.firing = true; el?.invalidate(); macroPress(m) }
            "RU" -> { el?.firing = false; el?.invalidate(); macroRelease(m) }
        }
    }

    private fun syncCpsLimits() {
        val maxAllowed = Keymap.allowedMaxCps()
        cmd.send("MAXCPS $maxAllowed")
        var changed = false
        for (t in km.tetiks) {
            val cap = if (t.macro != -1) Keymap.MACRO_MAX_CPS else maxAllowed
            if (t.cps > cap) {
                t.cps = cap
                changed = true
            }
        }
        if (changed) {
            store.setKeymap(pkg, portrait, km)
            refreshEls()
        }
    }

    private fun showAll() {
        registerMotionSensor()
        startEvents()
        sendScreen()
        syncCpsLimits()
        if (editing) {
            showBar()
        } else {
            addFab()
        }
        rebuildElements()
        handler.post { syncGrab() }
    }

    private fun hideAll() {
        unregisterMotionSensor()
        cancelGrabRunnables()
        cmd.send("GRAB 0")
        cmd.send("RINGCLR")
        for (e in els) removeWin(e)
        els.clear()
        link?.let { removeWin(it) }
        link = null
        emptyCard?.let { removeWin(it) }
        emptyCard = null
        fab?.let { removeWin(it) }
        fab = null
        bar?.let { removeWin(it) }
        bar = null
        closeSheet()
    }

    // ---------- pencere yardımcıları ----------

    private fun params(w: Int, h: Int, x: Int, y: Int, fl: Int = winFlags()): WLP =
        WLP(w, h, WLP.TYPE_APPLICATION_OVERLAY, fl, PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.START
            this.x = x
            this.y = y
            layoutInDisplayCutoutMode = WLP.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }

    private fun applyStreamerOpacityToAll() {
        val hidden = effectiveStreamerZeroOpacity() && !editing
        fab?.alpha = if (hidden) 0f else 1f
        refreshEls()
    }

    private fun addWin(v: View, p: WLP): Boolean {
        if (attached.contains(v)) return true
        v.tag = p
        return try {
            wm.addView(v, p)
            attached.add(v)
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun removeWin(v: View) {
        if (!attached.remove(v)) return
        try { wm.removeViewImmediate(v) } catch (e: Exception) { }
    }

    private fun updWin(v: View, p: WLP) {
        if (!attached.contains(v)) return
        try { wm.updateViewLayout(v, p) } catch (e: Exception) { }
    }

    private fun toast(s: String) {
        Toast.makeText(svc, s, Toast.LENGTH_SHORT).show()
    }

    private var warnRow: View? = null
    private var warnAt = 0L

    private fun redWarn(parent: LinearLayout, text: String) {
        val nowMs = System.currentTimeMillis()
        if (warnRow?.parent != null && nowMs - warnAt < 1800L) return
        warnAt = nowMs
        val row = tvw(text, 13f, Color.WHITE, 0f)
        warnRow = row
        row.setPadding(dp(12), dp(8), dp(12), dp(8))
        row.background = svc.chamfer(Pal.RED_BG, Pal.RED, 8)
        row.alpha = 0f
        row.scaleY = 0.7f
        parent.addView(row, 1, lp(match(), wrap(), 0f, 0, 8, 0, 4))
        row.animate().alpha(1f).scaleY(1f).setDuration(120).start()
        handler.postDelayed({
            row.animate().alpha(0f).setDuration(200).withEndAction { parent.removeView(row) }.start()
        }, 2000)
    }

    // ---------- yüzen düğme ----------

    private fun addFab() {
        val size = dp(46)
        val v = LogoView(svc)
        val saved = store.fab(pkg, portrait)
        val x = if (saved != null) (saved.first * screenW).toInt() else dp(10)
        val y = if (saved != null) (saved.second * screenH).toInt() else (screenH * 0.38f).toInt()
        val p = params(size, size, x.coerceIn(0, max(0, screenW - size)), y.coerceIn(0, max(0, screenH - size)))
        v.alpha = if (effectiveStreamerZeroOpacity() && !editing) 0f else 1f
        fab = v
        fabP = p
        if (!addWin(v, p)) { toast("Katman açılamadı: izni kontrol et."); return }
        dragTouch(v, p, { onFabTap() }) {
            store.setFab(pkg, portrait, p.x / screenW.toFloat(), p.y / screenH.toFloat())
        }
    }

    private fun onFabTap() {
        if (sheet != null) closeSheet() else showMenu()
    }

    private fun dragTouch(v: View, p: WLP, onTap: () -> Unit, onMoved: () -> Unit) {
        val slop = ViewConfiguration.get(svc).scaledTouchSlop
        var dx0 = 0f
        var dy0 = 0f
        var sx = 0
        var sy = 0
        var moved = false
        v.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { dx0 = e.rawX; dy0 = e.rawY; sx = p.x; sy = p.y; moved = false }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - dx0
                    val dy = e.rawY - dy0
                    if (!moved && hypot(dx, dy) > slop) moved = true
                    if (moved) {
                        p.x = (sx + dx).toInt().coerceIn(0, max(0, screenW - p.width))
                        p.y = (sy + dy).toInt().coerceIn(0, max(0, screenH - p.height))
                        updWin(v, p)
                    }
                }
                MotionEvent.ACTION_UP -> if (moved) onMoved() else onTap()
            }
            true
        }
    }

    // ---------- halka / tetik / macro görünümü ----------

    private inner class El(
        val isRing: Boolean,
        val elId: Int,
        val own: Boolean = false,
        val isMacroTouch: Boolean = false
    ) : View(svc) {
        var rPx = 0f
        var title = ""
        var sub = ""
        var below = ""
        var badge = 0
        var isSel = false
        var firing = false
        var faint = false
        var edit = false
        var ref = false
        var lastAlpha = -1
        lateinit var p: WLP
        val pad = dp(18)
        val extra = dp(26)

        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = condensedBold()
            textAlign = Paint.Align.CENTER
        }
        private val white = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }

        fun winW(): Int = (2 * rPx).toInt() + 2 * pad
        fun winH(): Int = (2 * rPx).toInt() + 2 * pad + extra
        fun centerX(): Float = p.x + pad + rPx
        fun centerY(): Float = p.y + pad + rPx

        private fun handleAngle(): Double = if (isRing) Math.toRadians(40.0) else Math.toRadians(140.0)

        override fun onDraw(c: Canvas) {
            val effOp = if (edit) 100 else if (effectiveStreamerZeroOpacity()) 0 else store.opacity()
            if (faint || effOp <= 0) return
            val cx = pad + rPx
            val cy = pad + rPx
            val a = (effOp * 255 / 100).coerceIn(0, 255)
            val isMacroEl = (!own && isRing) || isMacroTouch
            val refPoint = ref && !isRing
            if (!refPoint && !isMacroTouch) {
                fill.color = if (isMacroEl) {
                    Color.argb(if (firing) 140 else if (edit) 70 else (a * 0.14f).toInt(), 100, 232, 255)
                } else {
                    Color.argb(if (firing) 140 else if (edit) 70 else (a * 0.14f).toInt(), 255, 92, 158)
                }
                c.drawCircle(cx, cy, rPx, fill)
                line.color = when {
                    isSel -> Pal.ACCENT_HI
                    isMacroEl -> Color.argb(a, 100, 232, 255)
                    else -> Color.argb(a, 255, 142, 192)
                }
                line.strokeWidth = dp(if (isSel) 4 else 3).toFloat()
                line.pathEffect = null
                c.drawCircle(cx, cy, rPx, line)
            }

            if (own) {
                txt.color = Color.argb(a, 255, 255, 255)
                txt.letterSpacing = 0f
                txt.textSize = rPx * 0.62f
                val fm0 = txt.fontMetrics
                c.drawText(title, cx, cy - (fm0.ascent + fm0.descent) / 2f, txt)
            } else if (isMacroTouch || refPoint) {
                val ir = rPx * 0.42f
                line.color = if (isSel) Pal.ACCENT_HI else if (isMacroTouch) Color.argb(a, 100, 232, 255) else Color.argb(a, 255, 255, 255)
                line.strokeWidth = dp(2).toFloat()
                line.pathEffect = null
                c.drawCircle(cx, cy, ir, line)
                c.drawLine(cx - rPx * 0.8f, cy, cx - ir * 0.6f, cy, line)
                c.drawLine(cx + ir * 0.6f, cy, cx + rPx * 0.8f, cy, line)
                c.drawLine(cx, cy - rPx * 0.8f, cx, cy - ir * 0.6f, line)
                c.drawLine(cx, cy + ir * 0.6f, cx, cy + rPx * 0.8f, line)
                fill.color = if (isMacroTouch) Pal.CYAN else Pal.ACCENT
                c.drawCircle(cx, cy, dp(3).toFloat(), fill)
                txt.textSize = dp(10).toFloat()
                txt.letterSpacing = 0f
                txt.color = Color.argb(a, 255, 255, 255)
                c.drawText(if (isMacroTouch) "Macro" else "Dokunma", cx, cy + rPx * 0.8f + dp(12), txt)
                if (edit && badge > 0 && !isMacroTouch) {
                    val bx = cx + rPx * 0.7f
                    val by = cy - rPx * 0.7f
                    fill.color = Pal.ACCENT
                    c.drawCircle(bx, by, dp(10).toFloat(), fill)
                    txt.textSize = dp(11).toFloat()
                    txt.color = Color.WHITE
                    val f3 = txt.fontMetrics
                    c.drawText(badge.toString(), bx, by - (f3.ascent + f3.descent) / 2f, txt)
                }
            } else if (isRing) {
                // Macro halkası: yalnızca "Macro" yazar
                txt.color = Color.argb(a, 255, 255, 255)
                txt.textSize = (rPx * 0.44f).coerceIn(dp(11).toFloat(), dp(18).toFloat())
                txt.letterSpacing = 0f
                val fm = txt.fontMetrics
                c.drawText("Macro", cx, cy - (fm.ascent + fm.descent) / 2f, txt)
            } else {
                val ir = rPx * 0.45f
                line.color = Color.argb(a, 255, 255, 255)
                line.strokeWidth = dp(2).toFloat()
                c.drawCircle(cx, cy, ir, line)
                c.drawLine(cx - rPx * 0.7f, cy, cx - ir * 0.7f, cy, line)
                c.drawLine(cx + ir * 0.7f, cy, cx + rPx * 0.7f, cy, line)
                c.drawLine(cx, cy - rPx * 0.7f, cx, cy - ir * 0.7f, line)
                c.drawLine(cx, cy + ir * 0.7f, cx, cy + rPx * 0.7f, line)
                txt.color = Color.argb(a, 255, 255, 255)
                txt.letterSpacing = 0f
                txt.textSize = rPx * 0.5f
                val fm = txt.fontMetrics
                c.drawText(title, cx, cy - (fm.ascent + fm.descent) / 2f, txt)
                txt.textSize = dp(9).toFloat()
                txt.color = Color.argb(a, 255, 225, 240)
                c.drawText("Tetik", cx, cy + rPx * 0.5f + dp(9), txt)
                txt.textSize = dp(11).toFloat()
                txt.color = Color.argb(a, 255, 255, 255)
                c.drawText(sub, cx, cy + rPx * 0.5f + dp(22), txt)
                if (badge > 0) {
                    val bx = cx + rPx * 0.72f
                    val by = cy - rPx * 0.72f
                    fill.color = Pal.ACCENT
                    c.drawCircle(bx, by, dp(11).toFloat(), fill)
                    txt.textSize = dp(12).toFloat()
                    txt.color = Color.WHITE
                    val f2 = txt.fontMetrics
                    c.drawText(badge.toString(), bx, by - (f2.ascent + f2.descent) / 2f, txt)
                }
            }
            if (below.isNotEmpty() && !refPoint && !isMacroTouch) {
                txt.textSize = dp(12).toFloat()
                txt.letterSpacing = 0f
                txt.color = Color.argb(if (edit) 230 else (a * 0.85f).toInt(), 255, 244, 250)
                c.drawText(below, cx, cy + rPx + dp(20), txt)
            }
            if (edit && !refPoint && !isMacroTouch) {
                val hx = cx + (rPx * cos(handleAngle())).toFloat()
                val hy = cy + (rPx * sin(handleAngle())).toFloat()
                c.drawCircle(hx, hy, dp(9).toFloat(), white)
            }
        }

        private var mode = 0
        private var rx = 0f
        private var ry = 0f
        private var sx = 0
        private var sy = 0
        private var cx0 = 0f
        private var cy0 = 0f
        private var r0 = 0f
        private var moved = false
        private var downAt = 0L
        private var touchActive = false

        override fun onTouchEvent(e: MotionEvent): Boolean {
            if (!edit) return playTouch(e)
            val slop = ViewConfiguration.get(svc).scaledTouchSlop
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    rx = e.rawX; ry = e.rawY; sx = p.x; sy = p.y
                    cx0 = centerX(); cy0 = centerY(); r0 = rPx
                    moved = false
                    downAt = System.currentTimeMillis()
                    val hx = pad + rPx + (rPx * cos(handleAngle())).toFloat()
                    val hy = pad + rPx + (rPx * sin(handleAngle())).toFloat()
                    mode = if (!(ref && !isRing) && !isMacroTouch && hypot(e.x - hx, e.y - hy) <= dp(26)) 2 else 1
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - rx
                    val dy = e.rawY - ry
                    val quickTiny = System.currentTimeMillis() - downAt < 180L && hypot(dx, dy) <= slop * 2.2f
                    if (!moved && !quickTiny && hypot(dx, dy) > slop) moved = true
                    if (moved) {
                        if (mode == 2) {
                            val nr = hypot(e.rawX - cx0, e.rawY - cy0).coerceIn(dp(26).toFloat(), min(dp(130).toFloat(), base * 0.3f))
                            rPx = nr
                            p.width = winW()
                            p.height = winH()
                            p.x = (cx0 - pad - nr).toInt()
                            p.y = (cy0 - pad - nr).toInt()
                        } else {
                            p.x = (sx + dx).toInt()
                            p.y = (sy + dy).toInt()
                            val maxX = max(0, screenW - winW())
                            val maxY = max(0, screenH - winH())
                            p.x = p.x.coerceIn(0, maxX)
                            p.y = p.y.coerceIn(0, maxY)
                        }
                        updWin(this, p)
                        invalidate()
                        link?.invalidate()
                    }
                }
                MotionEvent.ACTION_UP -> {
                    val dx = e.rawX - rx
                    val dy = e.rawY - ry
                    val quick = System.currentTimeMillis() - downAt < 220L && hypot(dx, dy) <= slop * 2.2f
                    if (moved && !quick) commitEl(this) else onElTap(this)
                }
            }
            return true
        }

        private fun playTouch(e: MotionEvent): Boolean {
            if (!isRing || !masterEnabled) return false
            val cx = pad + rPx
            val cy = pad + rPx
            if (own) {
                val t = km.tetikById(elId) ?: return false
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        if (SystemClock.uptimeMillis() < motionGuardUntil) return false
                        if (hypot(e.x - cx, e.y - cy) > rPx) return false
                        touchActive = true
                        firing = true; invalidate(); tDown(t, false)
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (!touchActive) return false
                        touchActive = false
                        firing = false; invalidate(); tUp(t, false)
                    }
                }
                return true
            }
            val m = km.macroById(elId) ?: return false
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (SystemClock.uptimeMillis() < motionGuardUntil) return false
                    if (hypot(e.x - cx, e.y - cy) > rPx) return false
                    touchActive = true
                    firing = true; invalidate(); macroPress(m)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!touchActive) return false
                    touchActive = false
                    firing = false; invalidate(); macroRelease(m)
                }
            }
            return true
        }
    }

    private fun elKey(e: El): String = when {
        e.own -> "r${e.elId}"
        e.isMacroTouch -> "mt${e.elId}"
        e.isRing -> "m${e.elId}"
        else -> "t${e.elId}"
    }

    private fun refreshEl(e: El) {
        val newEdit = editing
        val newFaint = elementsHidden && !editing
        val newSel = editing && elKey(e) == selectedKey
        val curAlpha = if (editing) 100 else if (effectiveStreamerZeroOpacity()) 0 else store.opacity()
        var dirty = e.edit != newEdit || e.faint != newFaint || e.isSel != newSel || e.lastAlpha != curAlpha
        e.edit = newEdit
        e.faint = newFaint
        e.isSel = newSel
        e.lastAlpha = curAlpha

        if (e.own) {
            val t = km.tetikById(e.elId) ?: return
            val nt = t.id.toString()
            val nb = "${t.cps} CPS"
            if (e.title != nt || e.below != nb) dirty = true
            e.title = nt
            e.below = nb
        } else if (e.isMacroTouch) {
            val m = km.macroById(e.elId) ?: return
            val nt = "Macro"
            val nb = "${m.cps} CPS"
            if (e.title != nt || e.below != nb) dirty = true
            e.title = nt
            e.below = nb
        } else if (e.isRing) {
            val m = km.macroById(e.elId) ?: return
            val nt = "Macro"
            val nb = "${m.cps} CPS"
            if (e.title != nt || e.below != nb) dirty = true
            e.title = nt
            e.below = nb
        } else {
            val t = km.tetikById(e.elId) ?: return
            val nt = t.id.toString()
            val mc0 = km.macroById(t.macro)
            val nsub = if (mc0 != null) "Macro" else TMode.label(t.mode)
            val nb = "${t.cps} CPS"
            val nbadge = if (mc0 != null) mc0.id else t.id
            val nref = t.macro == -1
            if (e.title != nt || e.sub != nsub || e.below != nb || e.badge != nbadge || e.ref != nref) dirty = true
            e.title = nt
            e.sub = nsub
            e.below = nb
            e.badge = nbadge
            e.ref = nref
        }
        val touchable = editing || (masterEnabled && e.isRing && !observe)
        val fl = winFlags(if (touchable) 0 else WLP.FLAG_NOT_TOUCHABLE)
        if (e.p.flags != fl) {
            e.p.flags = fl
            updWin(e, e.p)
        }
        if (dirty) e.invalidate()
    }

    private fun refreshEls() {
        for (e in els) refreshEl(e)
        link?.invalidate()
        counter?.text = "${km.tetiks.size + km.macros.size}/${Keymap.MAX_TETIK + Keymap.MAX_MACRO}"
    }

    private fun rebuildElements() {
        km.sanitize()
        for (e in els) removeWin(e)
        els.clear()
        link?.let { removeWin(it) }
        link = null
        if (!shown) { syncEmpty(); return }
        if (editing) {
            val lv = LinkView()
            if (addWin(lv, params(screenW, screenH, 0, 0, winFlags(WLP.FLAG_NOT_TOUCHABLE)))) link = lv
        }
        for (m in km.macros) if (m.hasRing) addEl(true, m.id, m.x, m.y, m.r)
        for (t in km.tetiks) if (t.macro == -1) addEl(true, t.id, t.rx, t.ry, t.rr, own = true)

        val boxes = ArrayList<FloatArray>()
        if (!editing && observe) {
            for (m in km.macros) if (m.hasRing) boxes.add(ringBox(m.x, m.y, m.r))
            for (t in km.tetiks) if (t.macro == -1) boxes.add(ringBox(t.rx, t.ry, t.rr))
        }
        for (m in km.macros) {
            if (boxes.isNotEmpty()) {
                val px = m.tx * screenW
                val py = m.ty * screenH
                if (boxes.any { abs(px - it[0]) <= it[2] && py >= it[1] - it[2] && py <= it[1] + it[2] + dp(34) }) continue
            }
            addEl(false, m.id, m.tx, m.ty, m.tr, isMacroTouch = true)
        }
        for (t in km.tetiks) {
            if (boxes.isNotEmpty()) {
                val px = t.x * screenW
                val py = t.y * screenH
                if (boxes.any { abs(px - it[0]) <= it[2] && py >= it[1] - it[2] && py <= it[1] + it[2] + dp(34) }) continue
            }
            addEl(false, t.id, t.x, t.y, t.r)
        }
        refreshEls()
        syncEmpty()
        sendRings()
    }

    private fun ringBox(fx: Float, fy: Float, fr: Float): FloatArray {
        val rp = (fr * base).coerceIn(dp(26).toFloat(), dp(130).toFloat())
        return floatArrayOf(fx * screenW, fy * screenH, rp + dp(18))
    }

    private inner class LinkView : View(svc) {
        private val ln = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.argb(210, 255, 255, 255)
            strokeWidth = dp(2).toFloat()
            pathEffect = DashPathEffect(floatArrayOf(dp(7).toFloat(), dp(6).toFloat()), 0f)
        }

        override fun onDraw(c: Canvas) {
            for (m in km.macros) {
                val a = findEl("m${m.id}") ?: continue
                val b = findEl("mt${m.id}") ?: continue
                c.drawLine(a.centerX(), a.centerY(), b.centerX(), b.centerY(), ln)
            }
            for (t in km.tetiks) {
                val a = (if (t.macro == -1) findEl("r${t.id}") else findEl("m${t.macro}")) ?: continue
                val b = findEl("t${t.id}") ?: continue
                c.drawLine(a.centerX(), a.centerY(), b.centerX(), b.centerY(), ln)
            }
        }
    }

    private fun syncEmpty() {
        emptyCard?.let { removeWin(it) }
        emptyCard = null
        if (!shown || !editing || km.tetiks.isNotEmpty() || km.macros.isNotEmpty()) return
        val col = vbox()
        col.gravity = Gravity.CENTER_HORIZONTAL
        col.background = svc.chamferGrad(Pal.PANEL, Pal.BG, 14, Pal.LINE, 1.25f)
        col.setPadding(dp(24), dp(18), dp(24), dp(18))
        col.addView(tvw("İlk tetiği veya macroyu ekle", 21f).apply { gravity = Gravity.CENTER })
        col.addView(
            tvw("Halkayı oyundaki düğmenin üstüne, dokunma noktasını basılacak yere koy.", 13.5f, Pal.GRAY)
                .apply { gravity = Gravity.CENTER },
            lp(wrap(), wrap(), 0f, 0, 6, 0, 0)
        )
        val row = hbox()
        val addT = CButton(svc, "+ Tetik", true, 14f)
        addT.setOnClickListener { addTetik() }
        val addM = CButton(svc, "+ Macro", false, 14f)
        addM.setOnClickListener { addMacro() }
        val kod = CButton(svc, "Kod", false, 14f)
        kod.setOnClickListener { showCode() }
        row.addView(addT, lp(wrap(), dp(44), 0f, 0, 0, 8, 0))
        row.addView(addM, lp(wrap(), dp(44), 0f, 0, 0, 8, 0))
        row.addView(kod, lp(wrap(), dp(44)))
        col.addView(row, lp(wrap(), wrap(), 0f, 0, 14, 0, 0))
        val spec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        col.measure(spec, spec)
        val w = min(col.measuredWidth, screenW - dp(24))
        val h = col.measuredHeight
        if (addWin(col, params(w, h, (screenW - w) / 2, (screenH - h) / 2 - dp(20)))) emptyCard = col
    }

    private fun addEl(
        isRing: Boolean,
        id: Int,
        fx: Float,
        fy: Float,
        fr: Float,
        own: Boolean = false,
        isMacroTouch: Boolean = false
    ) {
        val e = El(isRing, id, own, isMacroTouch)
        e.rPx = (fr * base).coerceIn(dp(26).toFloat(), dp(130).toFloat())
        if (!isRing && (isMacroTouch || km.tetikById(id)?.macro == -1)) e.rPx = dp(34).toFloat()
        val cx = fx * screenW
        val cy = fy * screenH
        e.p = params(e.winW(), e.winH(), (cx - e.pad - e.rPx).toInt(), (cy - e.pad - e.rPx).toInt())
        e.p.x = e.p.x.coerceIn(0, max(0, screenW - e.winW()))
        e.p.y = e.p.y.coerceIn(0, max(0, screenH - e.winH()))
        if (addWin(e, e.p)) els.add(e)
    }

    private fun commitEl(e: El) {
        val fx = (e.centerX() / screenW).coerceIn(0f, 1f)
        val fy = (e.centerY() / screenH).coerceIn(0f, 1f)
        val fr = e.rPx / base
        when {
            e.own -> {
                km.tetikById(e.elId)?.let { it.rx = fx; it.ry = fy; it.rr = fr }
                sendRings()
            }
            e.isMacroTouch -> {
                km.macroById(e.elId)?.let { it.tx = fx; it.ty = fy; it.tr = fr }
            }
            e.isRing -> {
                km.macroById(e.elId)?.let { it.x = fx; it.y = fy; it.r = fr }
                sendRings()
            }
            else -> {
                km.tetikById(e.elId)?.let { it.x = fx; it.y = fy; it.r = fr }
            }
        }
    }

    private fun findEl(key: String): El? = els.firstOrNull { elKey(it) == key }

    private fun onElTap(e: El) {
        selectedKey = elKey(e)
        refreshEls()
        val left = e.centerX() > screenW / 2f
        when {
            e.own -> km.tetikById(e.elId)?.let { showTetik(it, left) }
            e.isMacroTouch || e.isRing -> km.macroById(e.elId)?.let { showMacroSettings(it, left) }
            else -> km.tetikById(e.elId)?.let { showTetik(it, left) }
        }
    }

    // ---------- tetik & macro motoru ----------

    private fun macroTetiks(mid: Int): List<Tetik> = km.tetiks.filter { it.macro == mid }

    private fun tx(t: Tetik): Int = (t.x * screenW).toInt()
    private fun ty(t: Tetik): Int = (t.y * screenH).toInt()

    /** Macro ve tetikten gerçekten gönderilen her tıklama için ortak ses tetikleyicisi. */
    private fun onClickDispatched(targetCps: Double, isTrigger: Boolean, t0Ns: Long = System.nanoTime()) {
        if (!clickSoundsEnabled || !masterEnabled || clickSoundVolume <= 0) return
        soundEngine.playForClick(targetCps, isTrigger, clickSoundsEnabled, Auth.unlocked, clickSoundVolume, t0Ns)
    }

    private fun tap(t: Tetik, holdMs: Int) {
        val t0 = System.nanoTime()
        cmd.send("TAP ${tx(t)} ${ty(t)} $holdMs")
        if (clickSoundsEnabled && masterEnabled && Auth.unlocked) {
            val cap = if (t.macro != -1) Keymap.MACRO_MAX_CPS else Keymap.allowedMaxCps()
            onClickDispatched(t.cps.coerceIn(Keymap.MIN_CPS, cap).toDouble(), isTrigger = (t.macro == -1), t0Ns = t0)
        }
    }

    private fun tapXY(x: Int, y: Int, holdMs: Int, targetCps: Double = Double.NaN) {
        val t0 = System.nanoTime()
        cmd.send("TAP $x $y $holdMs")
        if (clickSoundsEnabled && masterEnabled && Auth.unlocked && targetCps.isFinite() && targetCps > 0.0) {
            onClickDispatched(targetCps, isTrigger = false, t0Ns = t0)
        }
    }

    private fun tDown(t: Tetik, once: Boolean) {
        if (!masterEnabled) return
        if (once) {
            when (t.mode) {
                TMode.BASILI -> tap(t, 120)
                TMode.CIFT -> { tap(t, 28); handler.postDelayed({ if (masterEnabled) tap(t, 28) }, 110) }
                TMode.BIRAKINCA -> {}
                else -> tap(t, 28)
            }
            return
        }
        when (t.mode) {
            TMode.SERI -> {
                val cap = if (t.macro != -1) Keymap.MACRO_MAX_CPS else Keymap.allowedMaxCps()
                val cps = t.cps.coerceIn(Keymap.MIN_CPS, cap)
                if (t.cps != cps) {
                    t.cps = cps
                    cmd.send("MAXCPS ${Keymap.allowedMaxCps()}")
                    refreshEls()
                }
                cmd.send("BURST t${t.id} ${tx(t)} ${ty(t)} $cps")
            }
            TMode.BASILI -> cmd.send("DOWN t${t.id} ${tx(t)} ${ty(t)}")
            TMode.TEK -> tap(t, 28)
            TMode.CIFT -> { tap(t, 28); handler.postDelayed({ if (masterEnabled) tap(t, 28) }, 110) }
            else -> {}
        }
    }

    private fun tUp(t: Tetik, once: Boolean) {
        if (once) {
            if (t.mode == TMode.BIRAKINCA && masterEnabled) tap(t, 28)
            return
        }
        when (t.mode) {
            TMode.SERI -> cmd.send("STOP t${t.id}")
            TMode.BASILI -> cmd.send("UP t${t.id}")
            TMode.BIRAKINCA -> if (masterEnabled) tap(t, 28)
            else -> {}
        }
    }

    /** Macro artık tamamen Tetik mantığıyla (TMode + max 10 CPS) çalışır. */
    private fun macroPress(m: Macro) {
        if (!masterEnabled) return
        val mx = (m.tx * screenW).toInt()
        val my = (m.ty * screenH).toInt()
        val cps = m.cps.coerceIn(Keymap.MIN_CPS, Keymap.MACRO_MAX_CPS)
        when (m.mode) {
            TMode.SERI -> cmd.send("BURST m${m.id} $mx $my $cps")
            TMode.BASILI -> cmd.send("DOWN m${m.id} $mx $my")
            TMode.TEK -> tapXY(mx, my, 28, cps.toDouble())
            TMode.CIFT -> { tapXY(mx, my, 28, cps.toDouble()); handler.postDelayed({ if (masterEnabled) tapXY(mx, my, 28, cps.toDouble()) }, 110) }
            else -> {}
        }
        for (t in macroTetiks(m.id)) tDown(t, false)
    }

    private fun macroRelease(m: Macro) {
        val mx = (m.tx * screenW).toInt()
        val my = (m.ty * screenH).toInt()
        when (m.mode) {
            TMode.SERI -> cmd.send("STOP m${m.id}")
            TMode.BASILI -> cmd.send("UP m${m.id}")
            TMode.BIRAKINCA -> if (masterEnabled) tapXY(mx, my, 28, m.cps.coerceIn(Keymap.MIN_CPS, Keymap.MACRO_MAX_CPS).toDouble())
            else -> {}
        }
        for (t in macroTetiks(m.id)) tUp(t, false)
    }

    // ---------- düzenleme modu ----------

    private fun enterEdit() {
        cancelGrabRunnables()
        cmd.send("STOPALL")
        toggled.clear()
        for (e in els) { e.firing = false }
        editing = true
        cmd.send("GRAB 0")
        backup = km.toJson()
        selectedKey = ""
        fab?.let { removeWin(it) }
        fab = null
        closeSheet()
        showBar()
        rebuildElements()
        toast("Sürükle · boyut için beyaz topuzu çek · ayar için dokun")
    }

    private fun exitEdit(save: Boolean) {
        if (save) {
            km.sanitize()
            store.setKeymap(pkg, portrait, km)
        } else {
            km = Keymap.fromJson(backup)
        }
        editing = false
        selectedKey = ""
        closeSheet()
        bar?.let { removeWin(it) }
        bar = null
        counter = null
        addFab()
        rebuildElements()
        syncGrab()
    }

    private fun showBar() {
        val row = LinearLayout(svc).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = svc.chamferGrad(Pal.PANEL, Pal.BG, 14, Pal.LINE, 1.25f)
            setPadding(dp(14), dp(8), dp(12), dp(8))
        }
        val label = LinearLayout(svc).apply { orientation = LinearLayout.VERTICAL }
        label.addView(tvw("Tuş haritası", 13f, Pal.ACCENT_HI, 0.1f))
        label.addView(tvw(appLabel(), 13f, Pal.GRAY, 0f))
        row.addView(label, lp(wrap(), wrap(), 0f, 0, 0, 10, 0))

        val cnt = tvw("${km.tetiks.size + km.macros.size}/${Keymap.MAX_TETIK + Keymap.MAX_MACRO}", 12f, Pal.GRAY, 0.05f)
        cnt.gravity = Gravity.CENTER
        cnt.background = svc.chamfer(Pal.CARD, Pal.LINE_SOFT, 8)
        cnt.setPadding(dp(8), dp(5), dp(8), dp(5))
        counter = cnt
        row.addView(cnt, lp(wrap(), wrap(), 0f, 0, 0, 8, 0))

        val addT = CButton(svc, "+ Tetik", false, 13f)
        addT.setOnClickListener { addTetik() }
        row.addView(addT, lp(wrap(), dp(42), 0f, 0, 0, 6, 0))

        val addM = CButton(svc, "+ Macro", false, 13f)
        addM.setOnClickListener { addMacro() }
        row.addView(addM, lp(wrap(), dp(42), 0f, 0, 0, 6, 0))

        val kod = CButton(svc, "Kod", false, 13f)
        kod.setOnClickListener { showCode() }
        row.addView(kod, lp(wrap(), dp(42), 0f, 0, 0, 6, 0))

        val cancel = CButton(svc, "İptal", false, 13f)
        cancel.setOnClickListener { exitEdit(false) }
        row.addView(cancel, lp(wrap(), dp(42), 0f, 0, 0, 6, 0))

        val save = CButton(svc, "Kaydet", true, 13f)
        save.setOnClickListener { exitEdit(true) }
        row.addView(save, lp(wrap(), dp(42), 0f, 0, 0, 0, 0))

        val spec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        row.measure(spec, spec)
        val w = min(row.measuredWidth, screenW - dp(20))
        val p = params(w, row.measuredHeight, (screenW - w) / 2, screenH - row.measuredHeight - dp(10))
        bar = row
        addWin(row, p)
    }

    private fun appLabel(): String = try {
        svc.packageManager.getApplicationLabel(svc.packageManager.getApplicationInfo(pkg, 0)).toString()
    } catch (e: Exception) {
        pkg
    }

    private fun addTetik() {
        if (km.tetiks.size >= Keymap.MAX_TETIK) { toast("En fazla ${Keymap.MAX_TETIK} tetik."); return }
        val id = km.nextTetikId()
        val n = km.tetiks.size
        val t = Tetik(
            id, "Tetik $id", TMode.SERI,
            ClickSoundMath.resolveDefaultCps(null, ClickSoundMath.TRIGGER_DEFAULT_CPS, Keymap.MIN_CPS, Keymap.allowedMaxCps()),
            (0.5f + (n % 4) * 0.06f).coerceAtMost(0.9f), (0.42f + (n / 4) * 0.1f).coerceAtMost(0.9f), 0.09f, -1,
            (0.86f - (n % 3) * 0.13f).coerceIn(0.05f, 0.95f), (0.62f - (n / 3) * 0.2f).coerceIn(0.1f, 0.9f), 0.1f
        )
        km.tetiks.add(t)
        selectedKey = "r$id"
        rebuildElements()
        showTetik(t, true)
    }

    private fun addMacro() {
        if (km.macros.size >= Keymap.MAX_MACRO) { toast("En fazla ${Keymap.MAX_MACRO} macro."); return }
        val id = km.nextMacroId()
        val n = km.macros.size
        val m = Macro(
            id, "Macro", TMode.SERI, true,
            (0.18f + n * 0.06f).coerceIn(0.1f, 0.85f), (0.56f - n * 0.06f).coerceIn(0.15f, 0.85f), 0.09f,
            ClickSoundMath.resolveDefaultCps(null, ClickSoundMath.MACRO_DEFAULT_CPS, Keymap.MIN_CPS, Keymap.MACRO_MAX_CPS),
            (0.48f + (n % 3) * 0.07f).coerceIn(0.1f, 0.9f), (0.44f + (n / 3) * 0.1f).coerceIn(0.1f, 0.9f), 0.09f
        )
        km.macros.add(m)
        selectedKey = "m$id"
        rebuildElements()
        showMacroSettings(m, false)
    }

    // ---------- panel (ClickGUI sheet) ----------

    private fun stopGiftTicker() {
        giftTicker?.let { handler.removeCallbacks(it) }
        giftTicker = null
    }

    private fun closeSheet() {
        stopGiftTicker()
        if (focusHeld) {
            sheet?.let { try { imm.hideSoftInputFromWindow(it.windowToken, 0) } catch (e: Exception) { } }
            focusHeld = false
        }
        sheet?.let { removeWin(it) }
        sheet = null
        sheetP = null
    }

    private fun setSheetFocusable(v: Boolean) {
        val p = sheetP ?: return
        val s = sheet ?: return
        p.flags = if (v) p.flags and WLP.FLAG_NOT_FOCUSABLE.inv() else p.flags or WLP.FLAG_NOT_FOCUSABLE
        updWin(s, p)
        focusHeld = v
    }

    private fun openSheet(left: Boolean): FrameLayout {
        val cur = sheet
        if (cur != null && sheetLeft == left) return cur
        closeSheet()
        sheetLeft = left
        val w = if (portrait) min(screenW, (screenW * 0.86f).toInt()) else min(dp(340), (screenW * 0.44f).toInt())
        val root = FrameLayout(svc)
        root.background = svc.chamferGrad(Pal.PANEL_GLASS, Color.argb(242, 13, 8, 24), 0, Pal.LINE_SOFT, 1f)
        val edge = View(svc)
        edge.setBackgroundColor(Pal.ACCENT)
        root.addView(edge, FrameLayout.LayoutParams(dp(2), FrameLayout.LayoutParams.MATCH_PARENT,
            if (left) Gravity.END else Gravity.START))
        val p = params(w, screenH, if (left) 0 else screenW - w, 0)
        sheet = root
        sheetP = p
        if (store.fpsBoost()) {
            addWin(root, p)
        } else {
            root.translationX = if (left) -w.toFloat() else w.toFloat()
            root.alpha = 0f
            addWin(root, p)
            root.animate().translationX(0f).alpha(1f).setDuration(140).start()
        }
        return root
    }

    private fun setSheet(left: Boolean, content: View) {
        stopGiftTicker()
        val root = openSheet(left)
        while (root.childCount > 1) root.removeViewAt(1)
        root.addView(content, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
    }

    private fun wrap() = LinearLayout.LayoutParams.WRAP_CONTENT
    private fun match() = LinearLayout.LayoutParams.MATCH_PARENT

    private fun lp(w: Int, h: Int, weight: Float = 0f, l: Int = 0, t: Int = 0, r: Int = 0, b: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(w, h, weight).apply { setMargins(dp(l), dp(t), dp(r), dp(b)) }

    private fun tvw(text: String, sp: Float, color: Int = Color.WHITE, spacing: Float = 0f): TextView =
        TextView(svc).apply {
            this.text = text
            setTextColor(color)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
            typeface = condensedBold()
            letterSpacing = spacing
        }

    private fun glyph(kind: Int, sizeDp: Int, color: Int = Color.WHITE): GlyphView =
        GlyphView(svc, kind, color).apply { layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp)) }

    private fun page(left: Boolean, body: LinearLayout, bottom: View?): View {
        val col = LinearLayout(svc)
        col.orientation = LinearLayout.VERTICAL
        val outer = dp(32)
        val inner = dp(18)
        col.setPadding(if (left) outer else inner, dp(12), if (left) inner else outer, dp(12))
        val sv = ScrollView(svc)
        sv.isVerticalScrollBarEnabled = false
        sv.addView(body, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        col.addView(sv, LinearLayout.LayoutParams(match(), 0, 1f))
        if (bottom != null) col.addView(bottom, LinearLayout.LayoutParams(match(), wrap()).apply { topMargin = dp(8) })
        return col
    }

    private fun vbox(): LinearLayout = LinearLayout(svc).apply { orientation = LinearLayout.VERTICAL }
    private fun hbox(): LinearLayout = LinearLayout(svc).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    private fun titleRow(initial: String, onRename: ((String) -> Unit)?, trailing: View?): LinearLayout {
        val row = hbox()
        val title = tvw(initial, 22f, Pal.CREAM)
        row.addView(title)
        if (onRename != null) {
            val pen = glyph(G.PENCIL, 26, Pal.GRAY)
            pen.setPadding(dp(4), dp(4), dp(4), dp(4))
            row.addView(pen, lp(dp(30), dp(30), 0f, 8, 0, 0, 0))
            pen.setOnClickListener {
                val et = EditText(svc)
                et.setText(title.text)
                et.setTextColor(Color.WHITE)
                et.typeface = condensedBold()
                et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                et.setSingleLine(true)
                et.imeOptions = EditorInfo.IME_ACTION_DONE
                et.setBackgroundColor(Color.TRANSPARENT)
                et.setSelectAllOnFocus(true)
                val idx = row.indexOfChild(title)
                row.removeView(title)
                row.addView(et, idx, LinearLayout.LayoutParams(dp(180), wrap()))
                pen.visibility = View.GONE
                setSheetFocusable(true)
                et.requestFocus()
                et.setOnEditorActionListener { _, _, _ ->
                    val s = et.text.toString().trim().ifEmpty { initial }
                    try { imm.hideSoftInputFromWindow(et.windowToken, 0) } catch (e: Exception) { }
                    setSheetFocusable(false)
                    onRename(s)
                    row.removeView(et)
                    title.text = s
                    row.addView(title, idx)
                    pen.visibility = View.VISIBLE
                    true
                }
                handler.postDelayed({ try { imm.showSoftInput(et, 0) } catch (e: Exception) { } }, 200)
            }
        }
        row.addView(View(svc), LinearLayout.LayoutParams(0, 1, 1f))
        if (trailing != null) row.addView(trailing)
        return row
    }

    private fun appVer(): String = try {
        svc.packageManager.getPackageInfo(svc.packageName, 0).versionName ?: "?"
    } catch (e: Throwable) { "?" }

    private fun showDiag() {
        sendScreen()
        cmd.request("DIAG") { resp ->
            handler.post { renderDiag(resp ?: "Sunucuya ulaşılamadı") }
        }
    }

    private fun renderDiag(text: String) {
        val left = (fabP?.x ?: 0) >= screenW / 2
        val full = text + "\nuygulama=v" + appVer() + " ekran=${screenW}x${screenH} yakalama=" +
            (if (observe) "acik" else "kapali") + " saydamlik=" + store.opacity() + " fps=" + store.fpsBoost()
        val body = vbox()
        val head = hbox()
        head.addView(tvw("Tanılama", 20f, Pal.CREAM))
        head.addView(View(svc), LinearLayout.LayoutParams(0, 1, 1f))
        head.addView(closeGlyph())
        body.addView(head)
        body.addView(tvw(full, 12f, Pal.GRAY), lp(match(), wrap(), 0f, 0, 10, 0, 0))
        val copy = CButton(svc, "Kopyala", true, 14f)
        copy.setOnClickListener {
            val cm = svc.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("ClickLab", full))
            toast("Kopyalandı.")
        }
        body.addView(copy, lp(match(), dp(46), 0f, 0, 14, 0, 0))
        val test = CButton(svc, "Dokunma testi", false, 14f)
        test.setOnClickListener { runTouchTest() }
        body.addView(test, lp(match(), dp(44), 0f, 0, 8, 0, 0))
        val back = CButton(svc, "Geri", false, 14f)
        back.setOnClickListener { showMenu() }
        setSheet(left, page(left, body, back))
    }

    private inner class TestView : View(svc) {
        var hits = 0
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun onDraw(c: Canvas) {
            p.style = Paint.Style.FILL
            p.color = if (hits > 0) Color.argb(235, 40, 170, 80) else Color.argb(235, 232, 51, 74)
            c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), p)
            p.color = Color.WHITE
            p.textSize = dp(20).toFloat()
            p.textAlign = Paint.Align.CENTER
            c.drawText(if (hits > 0) "Ulaştı ($hits)" else "Test", width / 2f, height / 2f, p)
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            if (e.actionMasked == MotionEvent.ACTION_DOWN) {
                hits++
                invalidate()
            }
            return true
        }
    }

    private fun runTouchTest() {
        closeSheet()
        val w = dp(240)
        val h = dp(150)
        val x = (screenW - w) / 2
        val y = (screenH - h) / 2
        val tv = TestView()
        if (!addWin(tv, params(w, h, x, y))) { toast("Test penceresi açılamadı"); return }
        handler.postDelayed({ cmd.send("TESTTAP ${x + w / 2} ${y + h / 2}") }, 400)
        handler.postDelayed({
            toast(if (tv.hits > 0) "Test: dokunuş ulaştı" else "Test: dokunuş ulaşmadı")
        }, 1500)
        handler.postDelayed({ removeWin(tv) }, 4500)
    }

    private fun closeGlyph(): GlyphView {
        val g = glyph(G.CLOSE, 32, Color.WHITE)
        g.setOnClickListener { closeSheet(); selectedKey = ""; refreshEls() }
        return g
    }

    private fun twoButtons(leftBtn: CButton, rightBtn: CButton): LinearLayout {
        val r = LinearLayout(svc)
        r.orientation = LinearLayout.HORIZONTAL
        r.addView(leftBtn, lp(0, dp(48), 1f, 0, 0, 8, 0))
        r.addView(rightBtn, lp(0, dp(48), 1.3f, 0, 0, 0, 0))
        return r
    }

    // ---- Modern ClickGUI Menü ----

    private fun tileCard(title: String, value: String, active: Boolean, onClick: () -> Unit): LinearLayout {
        val card = vbox()
        card.background = svc.chamfer(
            if (active) Pal.ACCENT_DIM else Pal.CARD,
            if (active) Pal.ACCENT else Pal.LINE_SOFT,
            10, 1.25f
        )
        card.setPadding(dp(11), dp(9), dp(11), dp(9))
        card.addView(tvw(title, 11f, Pal.GRAY))
        card.addView(tvw(value, 13.5f, if (active) Pal.TEXT else Pal.CREAM), lp(match(), wrap(), 0f, 0, 2, 0, 0))
        card.setOnClickListener { onClick() }
        return card
    }

    private fun showMenu() {
        val left = (fabP?.x ?: 0) >= screenW / 2
        val body = vbox()

        // Şık GIF Banner + Başlık
        val headerBox = FrameLayout(svc)
        headerBox.background = svc.chamfer(Pal.CARD, Pal.LINE, 12, 1.25f)
        headerBox.clipToOutline = true
        headerBox.outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(view: View, outline: android.graphics.Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, dp(12).toFloat())
            }
        }
        val gifBg = SkyView(
            svc,
            Color.argb(150, 18, 10, 34),
            Color.argb(235, 18, 10, 34),
            pauseAnim = store.fpsBoost()
        )
        headerBox.addView(gifBg, FrameLayout.LayoutParams(match(), dp(62)))

        val head = hbox()
        head.setPadding(dp(12), dp(10), dp(10), dp(10))
        head.addView(LogoView(svc), lp(dp(32), dp(32), 0f, 0, 0, 10, 0))
        val titleCol = vbox()
        titleCol.addView(tvw("ClickLab", 19f, Pal.CREAM))
        titleCol.addView(
            tvw(if (masterEnabled) "Aktif • ${km.tetiks.size} Tetik · ${km.macros.size} Macro" else "Beklemede (OFF)", 11f,
                if (masterEnabled) Pal.GREEN else Pal.RED)
        )
        head.addView(titleCol, LinearLayout.LayoutParams(0, wrap(), 1f))
        head.addView(closeGlyph())
        headerBox.addView(head, FrameLayout.LayoutParams(match(), dp(62)))
        body.addView(headerBox, lp(match(), wrap(), 0f, 0, 0, 0, 12))

        // Ana aksiyon: Tuş haritası düzenle
        val edit = CButton(svc, "Tuş Haritasını Düzenle", true, 14.5f)
        edit.setOnClickListener { enterEdit() }
        body.addView(edit, lp(match(), dp(48), 0f, 0, 0, 0, 10))

        // 2 sütunlu hızlı ayar ızgarası
        val grid1 = hbox()
        lateinit var opCard: LinearLayout
        opCard = tileCard("Saydamlık", "%${store.opacity()}", false) {
            val steps = intArrayOf(0, 20, 40, 60, 80, 100)
            val cur = store.opacity()
            store.setOpacity(steps.firstOrNull { it > cur } ?: steps[0])
            refreshEls()
            showMenu()
        }
        val grabCard = tileCard("Yakalama", if (store.grab()) "Açık" else "Kapalı", store.grab()) {
            store.setGrab(!store.grab())
            observe = evtReady && store.grab()
            refreshEls()
            syncGrab()
            showMenu()
        }
        grid1.addView(opCard, lp(0, wrap(), 1f, 0, 0, 6, 0))
        grid1.addView(grabCard, lp(0, wrap(), 1f, 0, 0, 0, 0))
        body.addView(grid1, lp(match(), wrap(), 0f, 0, 0, 0, 8))

        val grid2 = hbox()
        val injName = when (store.injMode()) { 1 -> "Sistem"; 2 -> "Dokunmatik"; else -> "Otomatik" }
        val injCard = tileCard("Yöntem", injName, false) {
            store.setInjMode((store.injMode() + 1) % 3)
            cmd.send("MODE ${store.injMode()}")
            showMenu()
        }
        val devCard = tileCard("Cihaz Kimliği", if (store.devMode() == 1) "Gerçek" else "Sanal", store.devMode() == 1) {
            store.setDevMode(if (store.devMode() == 1) 0 else 1)
            cmd.send("DEVMODE ${store.devMode()}")
            showMenu()
        }
        grid2.addView(injCard, lp(0, wrap(), 1f, 0, 0, 6, 0))
        grid2.addView(devCard, lp(0, wrap(), 1f, 0, 0, 0, 0))
        body.addView(grid2, lp(match(), wrap(), 0f, 0, 0, 0, 8))

        // FPS Boost & Tanılama satırı
        val grid3 = hbox()
        val fpsOn = store.fpsBoost()
        val fpsCard = tileCard("FPS Boost", if (fpsOn) "Açık" else "Kapalı", fpsOn) {
            store.setFpsBoost(!fpsOn)
            toast(if (!fpsOn) "FPS Boost açıldı" else "FPS Boost kapatıldı")
            showMenu()
        }
        val diagCard = tileCard("Tanılama", "Test & Bilgi", false) { showDiag() }
        grid3.addView(fpsCard, lp(0, wrap(), 1f, 0, 0, 6, 0))
        grid3.addView(diagCard, lp(0, wrap(), 1f, 0, 0, 0, 0))
        body.addView(grid3, lp(match(), wrap(), 0f, 0, 0, 0, 8))

        // Oturumu kapat
        val exitBtn = CButton(svc, "Oturumu Kapat", false, 13.5f)
        exitBtn.setOnClickListener { closeSheet(); onExit() }
        body.addView(exitBtn, lp(match(), dp(42), 0f, 0, 2, 0, 0))

        // Alt Sabit Panel: Enable/OFF + Göz (Yayıncı Modu) + Hediye Kodu Geri Sayımı
        val bottomDock = vbox()

        val ctrlRow = hbox()
        // Enable / OFF düğmesi
        val enBox = hbox()
        enBox.gravity = Gravity.CENTER
        enBox.background = svc.chamfer(
            if (masterEnabled) Pal.GREEN_BG else Pal.RED_BG,
            if (masterEnabled) Pal.GREEN else Pal.RED,
            10, 1.35f
        )
        enBox.setPadding(dp(12), dp(9), dp(12), dp(9))
        val enIcon = GlyphView(svc, G.POWER, if (masterEnabled) Pal.GREEN else Pal.RED).apply { isClickable = false }
        enBox.addView(enIcon, lp(dp(18), dp(18), 0f, 0, 0, 8, 0))
        enBox.addView(tvw(if (masterEnabled) "Enable" else "OFF", 14f, if (masterEnabled) Pal.GREEN else Pal.RED))
        enBox.setOnClickListener {
            masterEnabled = !masterEnabled
            if (!masterEnabled) {
                cmd.send("STOPALL")
                toggled.clear()
                for (e in els) { if (e.firing) { e.firing = false; e.invalidate() } }
            }
            refreshEls()
            sendRings()
            syncGrab()
            showMenu()
        }
        ctrlRow.addView(enBox, lp(0, dp(42), 1f, 0, 0, 8, 0))

        // Göz (Yayıncı / Kayıt Modu) simgesi
        val giftOk = GiftCode.isActive()
        val eyeOn = store.streamerMode() && giftOk
        val eyeBox = hbox()
        eyeBox.gravity = Gravity.CENTER
        eyeBox.background = svc.chamfer(
            if (eyeOn) Pal.ACCENT_DIM else Pal.CARD,
            if (eyeOn) Pal.ACCENT else Pal.LINE,
            10, 1.35f
        )
        eyeBox.setPadding(dp(12), dp(9), dp(12), dp(9))
        val eyeIcon = GlyphView(svc, if (eyeOn) G.EYE_OFF else G.EYE, if (eyeOn) Pal.ACCENT_HI else if (giftOk) Pal.TEXT else Pal.DIM).apply { isClickable = false }
        eyeBox.addView(eyeIcon, lp(dp(20), dp(20), 0f, 0, 0, 6, 0))
        eyeBox.addView(
            tvw(if (!giftOk) "Kilitli" else if (eyeOn) "Gizli" else "Görünür", 12.5f,
                if (eyeOn) Pal.ACCENT_HI else if (giftOk) Pal.TEXT else Pal.DIM)
        )
        eyeBox.setOnClickListener {
            if (!GiftCode.isActive()) {
                toast("Kayıt ve Yayıncı Modu için Hediye Kodu kullanmalısın.")
                return@setOnClickListener
            }
            val next = !store.streamerMode()
            store.setStreamerMode(next)
            applyStreamerOpacityToAll()
            toast(if (next) "Kayıt/Yayıncı Modu açık: saydamlık 0 uygulandı." else "Kayıt/Yayıncı Modu kapalı: normal görünüm.")
            showMenu()
        }
        ctrlRow.addView(eyeBox, lp(wrap(), dp(42)))
        bottomDock.addView(ctrlRow, lp(match(), wrap(), 0f, 0, 0, 0, 6))

        // ClickGUI'nin en altında Hediye Kodu Geri Sayımı
        val giftBar = hbox()
        giftBar.gravity = Gravity.CENTER
        giftBar.setPadding(dp(10), dp(6), dp(10), dp(6))
        val giftText = tvw("", 11.5f, Pal.GOLD)
        giftBar.addView(GlyphView(svc, G.GIFT, Pal.GOLD), lp(dp(14), dp(14), 0f, 0, 0, 6, 0))
        giftBar.addView(giftText)

        fun updateGiftBar() {
            val activeNow = GiftCode.isActive()
            if (activeNow) {
                giftBar.background = svc.chamfer(Color.argb(180, 33, 24, 16), Pal.GOLD, 8, 1f)
                giftText.setTextColor(Pal.CREAM)
                giftText.text = "Hediye Kodu: ${GiftCode.formatRemaining()}"
            } else {
                giftBar.background = svc.chamfer(Pal.CARD, Pal.LINE_SOFT, 8, 1f)
                giftText.setTextColor(Pal.DIM)
                giftText.text = "Hediye Kodu yok • Kayıt/Yayıncı Modu kilitli"
                if (store.streamerMode()) {
                    store.setStreamerMode(false)
                    applyStreamerOpacityToAll()
                }
                syncCpsLimits()
            }
        }
        updateGiftBar()
        val tRun = object : Runnable {
            override fun run() {
                if (sheet == null) return
                updateGiftBar()
                handler.postDelayed(this, 1000L)
            }
        }
        giftTicker = tRun
        handler.postDelayed(tRun, 1000L)

        bottomDock.addView(giftBar, lp(match(), wrap()))

        // Click Sounds anahtarı: yalnızca yetkili kullanıcıya (Auth.unlocked) görünür ve ClickGUI'nin en altındadır.
        if (Auth.unlocked) {
            val unavail = soundEngine.unavailable
            val csOn = !unavail && clickSoundsEnabled
            val csRow = hbox()
            csRow.gravity = Gravity.CENTER_VERTICAL
            csRow.setPadding(dp(12), dp(8), dp(12), dp(8))
            csRow.background = svc.chamfer(
                when {
                    unavail -> Pal.CARD
                    csOn -> Pal.ACCENT_DIM
                    else -> Pal.CARD
                },
                when {
                    unavail -> Pal.LINE_SOFT
                    csOn -> Pal.ACCENT
                    else -> Pal.LINE_SOFT
                },
                9, 1.2f
            )
            csRow.alpha = if (unavail) 0.5f else 1f
            val csLabel = tvw(
                if (unavail) "Click Sounds (Kullanılamıyor)" else "Click Sounds",
                12.5f,
                if (csOn) Pal.TEXT else Pal.GRAY
            )
            csRow.addView(csLabel, LinearLayout.LayoutParams(0, wrap(), 1f))
            val csState = tvw(
                if (unavail) "Yok" else if (csOn) "Açık" else "Kapalı",
                12f,
                when {
                    unavail -> Pal.DIM
                    csOn -> Pal.GREEN
                    else -> Pal.DIM
                }
            )
            csRow.addView(csState)
            csRow.isEnabled = !unavail
            if (!unavail) {
                csRow.setOnClickListener {
                    if (!Auth.unlocked) {
                        clickSoundsEnabled = false
                        showMenu()
                        return@setOnClickListener
                    }
                    val next = !clickSoundsEnabled
                    clickSoundsEnabled = next
                    store.setClickSounds(next)
                    showMenu()
                }
            }
            bottomDock.addView(csRow, lp(match(), wrap(), 0f, 0, 6, 0, 0))

            if (!unavail && csOn) {
                val volRow = hbox()
                volRow.gravity = Gravity.CENTER_VERTICAL
                volRow.setPadding(dp(10), dp(4), dp(10), dp(4))
                volRow.background = svc.chamfer(Pal.CARD, Pal.LINE_SOFT, 8, 1f)
                val volLabel = tvw("Ses", 11.5f, Pal.GRAY)
                val volVal = tvw("%$clickSoundVolume", 11.5f, Pal.CREAM)
                val volBar = SlashBar(svc, 0, 100, clickSoundVolume) { v ->
                    clickSoundVolume = v.coerceIn(0, 100)
                    store.setClickSoundVolume(clickSoundVolume)
                    volVal.text = "%$clickSoundVolume"
                }
                volRow.addView(volLabel, lp(wrap(), wrap(), 0f, 0, 0, 8, 0))
                volRow.addView(volBar, LinearLayout.LayoutParams(0, dp(24), 1f))
                volRow.addView(volVal, lp(dp(38), wrap(), 0f, 8, 0, 0, 0))
                bottomDock.addView(volRow, lp(match(), wrap(), 0f, 0, 4, 0, 0))
            }
        }

        setSheet(left, page(left, body, bottomDock))
    }

    // ---- tetik paneli ----

    private fun showTetik(t: Tetik, left: Boolean) {
        val body = vbox()
        val gear = glyph(G.GEAR, 32, Pal.GRAY)
        gear.setOnClickListener { showMacroList(t, left, t.macro) }
        body.addView(titleRow(t.name, { s -> t.name = s }, gear))

        val chips = LinearLayout(svc)
        chips.orientation = LinearLayout.HORIZONTAL
        val modes = intArrayOf(TMode.SERI, TMode.BASILI, TMode.TEK, TMode.CIFT, TMode.BIRAKINCA)
        val desc = tvw(TMode.desc(t.mode), 14f, Pal.GRAY)
        for (m in modes) {
            val card = vbox()
            card.gravity = Gravity.CENTER_HORIZONTAL
            val sel = t.mode == m
            card.background = svc.chamfer(if (sel) Pal.ACCENT_DIM else Pal.CARD, if (sel) Pal.ACCENT else Pal.LINE_SOFT, 8)
            card.setPadding(dp(4), dp(8), dp(4), dp(8))
            card.addView(ModeIcon(svc, TMode.icon(m), sel), LinearLayout.LayoutParams(dp(46), dp(28)))
            card.addView(tvw(TMode.title(m).tr(), 11.5f, if (sel) Color.WHITE else Pal.GRAY).apply { gravity = Gravity.CENTER })
            card.setOnClickListener {
                t.mode = m
                refreshEls()
                showTetik(t, left)
            }
            chips.addView(card, lp(0, wrap(), 1f, 0, 0, 5, 0))
        }
        body.addView(chips, lp(match(), wrap(), 0f, 0, 12, 0, 0))
        body.addView(desc, lp(match(), wrap(), 0f, 0, 8, 0, 0))

        val isMacroTouch = t.macro != -1
        val cpsMax = if (isMacroTouch) Keymap.MACRO_MAX_CPS else Keymap.MAX_CPS
        val allowedCap = if (isMacroTouch) Keymap.MACRO_MAX_CPS else Keymap.allowedMaxCps()
        if (t.cps > allowedCap) t.cps = allowedCap
        val hz = hbox()
        hz.addView(tvw("Hız", 14f, Pal.GRAY, 0.15f), LinearLayout.LayoutParams(0, wrap(), 1f))
        val cpsText = tvw("${t.cps}", 32f)
        hz.addView(cpsText)
        hz.addView(tvw(" CPS", 14f, Pal.GRAY, 0.15f))
        body.addView(hz, lp(match(), wrap(), 0f, 0, 12, 0, 0))

        lateinit var cpsBar: SlashBar
        fun applyCps(v: Int) {
            val curCap = if (isMacroTouch) Keymap.MACRO_MAX_CPS else Keymap.allowedMaxCps()
            t.cps = v.coerceIn(Keymap.MIN_CPS, curCap)
            cpsBar.set(t.cps); cpsText.text = t.cps.toString(); refreshEls()
        }
        fun requestCps(v: Int) {
            val curCap = if (isMacroTouch) Keymap.MACRO_MAX_CPS else Keymap.allowedMaxCps()
            val target = v.coerceIn(Keymap.MIN_CPS, cpsMax)
            if (isMacroTouch && v > Keymap.MACRO_MAX_CPS) {
                applyCps(Keymap.MACRO_MAX_CPS)
                redWarn(body, "Macro en fazla ${Keymap.MACRO_MAX_CPS} CPS olabilir.")
                return
            }
            if (target <= curCap) { applyCps(target); return }
            applyCps(curCap)
            val msg = if (GiftCode.isActive()) {
                "Hediye kodu ile en fazla 50 CPS. 50 üzeri yetkili girişe özel."
            } else {
                "Normal sınır 35 CPS. Hediye koduyla 50, yetkili girişle 99 CPS."
            }
            redWarn(body, msg)
        }
        cpsBar = SlashBar(svc, Keymap.MIN_CPS, cpsMax, t.cps) { v -> requestCps(v) }
        val minus = glyph(G.MINUS, 38, Color.WHITE)
        minus.background = svc.chamfer(Pal.CARD, Pal.LINE_SOFT, 8)
        val plus = glyph(G.PLUS, 38, Color.WHITE)
        plus.background = svc.chamfer(Pal.CARD, Pal.LINE_SOFT, 8)
        minus.setOnClickListener { requestCps(t.cps - 1) }
        plus.setOnClickListener { requestCps(t.cps + 1) }
        val sl = hbox()
        sl.addView(minus, lp(dp(38), dp(38), 0f, 0, 0, 10, 0))
        sl.addView(cpsBar, LinearLayout.LayoutParams(0, dp(32), 1f))
        sl.addView(plus, lp(dp(38), dp(38), 0f, 10, 0, 0, 0))
        body.addView(sl, lp(match(), wrap(), 0f, 0, 6, 0, 0))
        val hint = when {
            isMacroTouch -> "Macro dokunuşu en fazla ${Keymap.MACRO_MAX_CPS} CPS."
            Auth.unlocked -> "Yetkili giriş açık: 99 CPS'e kadar."
            GiftCode.isActive() -> "Hediye kodu aktif: 50 CPS'e kadar."
            else -> "Normal sınır: 35 CPS (Hediye kodu: 50, Yetkili: 99)."
        }
        body.addView(tvw(hint, 12.5f, Pal.GRAY).apply { maxLines = 1 }, lp(wrap(), wrap(), 0f, 0, 6, 0, 0))

        val del = CButton(svc, "Sil", false, 14f)
        del.setOnClickListener {
            km.tetiks.remove(t)
            selectedKey = ""
            closeSheet()
            rebuildElements()
        }
        val ok = CButton(svc, "Tamam", true, 14f)
        ok.setOnClickListener { closeSheet(); selectedKey = ""; refreshEls() }
        setSheet(left, page(left, body, twoButtons(del, ok)))
    }

    // ---- macro listesi ----

    private fun showMacroList(ctx: Tetik?, left: Boolean, viewId: Int) {
        val body = vbox()
        val head = hbox()
        val back = glyph(G.BACK, 32, Color.WHITE)
        back.setOnClickListener {
            if (ctx != null) showTetik(ctx, left) else showMenu()
        }
        head.addView(back)
        head.addView(tvw("Macro", 22f, Pal.CREAM), lp(wrap(), wrap(), 0f, 10, 0, 0, 0))
        head.addView(View(svc), LinearLayout.LayoutParams(0, 1, 1f))
        head.addView(closeGlyph())
        body.addView(head)

        if (ctx != null) {
            val chips = hbox()
            val own = CButton(svc, "Kendi halkası", ctx.macro == -1, 12f)
            own.setOnClickListener { ctx.macro = -1; rebuildElements(); showMacroList(ctx, left, -1) }
            chips.addView(own, lp(wrap(), dp(38), 0f, 0, 0, 6, 0))
            for (m in km.macros) {
                val b = CButton(svc, "Macro", ctx.macro == m.id, 12f)
                b.setOnClickListener {
                    ctx.macro = m.id
                    if (ctx.cps > Keymap.MACRO_MAX_CPS) ctx.cps = Keymap.MACRO_MAX_CPS
                    rebuildElements(); showMacroList(ctx, left, m.id)
                }
                chips.addView(b, lp(wrap(), dp(38), 0f, 0, 0, 6, 0))
            }
            body.addView(tvw("Bu tetik nasıl tetiklensin", 12f, Pal.GRAY), lp(wrap(), wrap(), 0f, 0, 12, 0, 6))
            body.addView(chips)
        }

        val create = CButton(svc, "Macro oluştur", true, 15f)
        create.setOnClickListener {
            if (km.macros.size >= Keymap.MAX_MACRO) { toast("En fazla ${Keymap.MAX_MACRO} macro."); return@setOnClickListener }
            addMacro()
        }
        setSheet(left, page(left, body, create))
        if (km.macros.size >= Keymap.MAX_MACRO) create.alpha = 0.5f
    }

    // ---- Macro ayarı (Tetik mantığı + Max 10 CPS + Yalnızca "Macro" yazar) ----

    private fun showMacroSettings(m: Macro, left: Boolean) {
        val body = vbox()
        body.addView(titleRow("Macro", null, closeGlyph()))

        val chips = LinearLayout(svc)
        chips.orientation = LinearLayout.HORIZONTAL
        val modes = intArrayOf(TMode.SERI, TMode.BASILI, TMode.TEK, TMode.CIFT, TMode.BIRAKINCA)
        val desc = tvw(TMode.desc(m.mode), 14f, Pal.GRAY)
        for (mode in modes) {
            val card = vbox()
            card.gravity = Gravity.CENTER_HORIZONTAL
            val sel = m.mode == mode
            card.background = svc.chamfer(if (sel) Pal.ACCENT_DIM else Pal.CARD, if (sel) Pal.ACCENT else Pal.LINE_SOFT, 8)
            card.setPadding(dp(4), dp(8), dp(4), dp(8))
            card.addView(ModeIcon(svc, TMode.icon(mode), sel), LinearLayout.LayoutParams(dp(46), dp(28)))
            card.addView(tvw(TMode.title(mode).tr(), 11.5f, if (sel) Color.WHITE else Pal.GRAY).apply { gravity = Gravity.CENTER })
            card.setOnClickListener {
                m.mode = mode
                refreshEls()
                showMacroSettings(m, left)
            }
            chips.addView(card, lp(0, wrap(), 1f, 0, 0, 5, 0))
        }
        body.addView(chips, lp(match(), wrap(), 0f, 0, 12, 0, 0))
        body.addView(desc, lp(match(), wrap(), 0f, 0, 8, 0, 0))

        m.cps = m.cps.coerceIn(Keymap.MIN_CPS, Keymap.MACRO_MAX_CPS)
        val hz = hbox()
        hz.addView(tvw("Hız", 14f, Pal.GRAY, 0.15f), LinearLayout.LayoutParams(0, wrap(), 1f))
        val cpsText = tvw("${m.cps}", 32f, Pal.CYAN)
        hz.addView(cpsText)
        hz.addView(tvw(" CPS", 14f, Pal.GRAY, 0.15f))
        body.addView(hz, lp(match(), wrap(), 0f, 0, 12, 0, 0))

        lateinit var cpsBar: SlashBar
        fun applyCps(v: Int) {
            m.cps = v.coerceIn(Keymap.MIN_CPS, Keymap.MACRO_MAX_CPS)
            cpsBar.set(m.cps); cpsText.text = m.cps.toString(); refreshEls()
        }
        cpsBar = SlashBar(svc, Keymap.MIN_CPS, Keymap.MACRO_MAX_CPS, m.cps) { v -> applyCps(v) }
        val minus = glyph(G.MINUS, 38, Color.WHITE)
        minus.background = svc.chamfer(Pal.CARD, Pal.LINE_SOFT, 8)
        val plus = glyph(G.PLUS, 38, Color.WHITE)
        plus.background = svc.chamfer(Pal.CARD, Pal.LINE_SOFT, 8)
        minus.setOnClickListener { applyCps(m.cps - 1) }
        plus.setOnClickListener { applyCps(m.cps + 1) }
        val sl = hbox()
        sl.addView(minus, lp(dp(38), dp(38), 0f, 0, 0, 10, 0))
        sl.addView(cpsBar, LinearLayout.LayoutParams(0, dp(32), 1f))
        sl.addView(plus, lp(dp(38), dp(38), 0f, 10, 0, 0, 0))
        body.addView(sl, lp(match(), wrap(), 0f, 0, 6, 0, 0))
        body.addView(tvw("Macro en fazla ${Keymap.MACRO_MAX_CPS} CPS olabilir.", 12.5f, Pal.GRAY), lp(wrap(), wrap(), 0f, 0, 6, 0, 0))

        val del = CButton(svc, "Sil", false, 14f)
        del.setOnClickListener {
            km.macros.remove(m)
            for (t in km.tetiks) if (t.macro == m.id) t.macro = -1
            selectedKey = ""
            closeSheet()
            rebuildElements()
        }
        val ok = CButton(svc, "Tamam", true, 14f)
        ok.setOnClickListener { closeSheet(); selectedKey = ""; refreshEls() }
        setSheet(left, page(left, body, twoButtons(del, ok)))
    }

    // ---- kod (paylaş / içe aktar) ----

    private fun showCode() {
        val left = false
        val body = vbox()
        val head = hbox()
        head.addView(tvw("Kod", 22f, Pal.CREAM))
        head.addView(View(svc), LinearLayout.LayoutParams(0, 1, 1f))
        head.addView(closeGlyph())
        body.addView(head)
        body.addView(
            tvw("Tuş haritasını kopyala ya da başka bir kodu yapıştır.", 13.5f, Pal.GRAY),
            lp(match(), wrap(), 0f, 0, 10, 0, 0)
        )
        val copy = CButton(svc, "Kodu kopyala", true, 14f)
        copy.setOnClickListener {
            val cm = svc.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("ClickLab", km.encode()))
            toast("Kod kopyalandı.")
        }
        body.addView(copy, lp(match(), dp(48), 0f, 0, 14, 0, 0))
        val paste = CButton(svc, "Yapıştır ve içe aktar", false, 14f)
        paste.setOnClickListener {
            setSheetFocusable(true)
            handler.postDelayed({
                val cm = svc.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val s = try { cm.primaryClip?.getItemAt(0)?.text?.toString() } catch (e: Exception) { null }
                setSheetFocusable(false)
                val nk = if (s != null) Keymap.decode(s) else null
                if (nk == null) {
                    toast("Geçerli bir ClickLab kodu bulunamadı.")
                } else {
                    km = nk
                    selectedKey = ""
                    rebuildElements()
                    toast("İçe aktarıldı.")
                }
            }, 300)
        }
        body.addView(paste, lp(match(), dp(48), 0f, 0, 10, 0, 0))
        setSheet(left, page(left, body, null))
    }
}
