package com.tinyworkshop.app

import android.annotation.SuppressLint
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

object Col {
    const val bg = 0xFF16120E.toInt()
    const val panel = 0xFF211B15.toInt()
    const val panel2 = 0xFF2E261E.toInt()
    const val panel3 = 0xFF3A3026.toInt()
    const val well = 0xFF0E0B08.toInt()
    const val text = 0xFFEDE4D8.toInt()
    const val sub = 0xFFA89A88.toInt()
    const val dim = 0xFF5E5145.toInt()
    const val amber = 0xFFE8A24A.toInt()
    const val moss = 0xFF8FC27A.toInt()
    const val sky = 0xFF6FA8C9.toInt()
    const val clay = 0xFFE0704E.toInt()
    const val violet = 0xFFB08FD8.toInt()
    const val rose = 0xFFE07AA0.toInt()
    const val teal = 0xFF5FC2B0.toInt()
    const val gold = 0xFFD9C25A.toInt()
    const val slate = 0xFF8C9AAE.toInt()
    const val root = 0xFF3A2E20.toInt()
    fun alpha(c: Int, a: Int) = (c and 0x00FFFFFF) or (a shl 24)
    /** mix two opaque colours, t = 0..1 towards b */
    fun mix(a: Int, b: Int, t: Float): Int {
        fun ch(c: Int, s: Int) = (c shr s) and 0xFF
        fun m(s: Int) = (ch(a, s) + (ch(b, s) - ch(a, s)) * t).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (m(16) shl 16) or (m(8) shl 8) or m(0)
    }
}

/** A hit region registered while drawing (immediate-mode UI: controls are rebuilt every frame). */
class Ctl(val r: RectF) {
    var tap: (() -> Unit)? = null
    var long: (() -> Unit)? = null
    var dbl: (() -> Unit)? = null
    var get: (() -> Float)? = null
    var set: ((Float) -> Unit)? = null
    var end: (() -> Unit)? = null       // called when a drag finishes
    var sens = 1f
    var horizontal = false
    var lo = 0f
    var hi = 1f
    var wrap = false
}

private class Drag(val ctl: Ctl, val x0: Float, val y0: Float, val v0: Float) {
    var moved = false
    var longDone = false
    var longTask: Runnable? = null
}

/** A page draws itself and may claim touches the controls don't take. */
abstract class Page(val w: WorkshopView) {
    val app get() = w.app
    abstract fun draw()
    /** true if this point should go to the page before any control (e.g. the note grid) */
    open fun first(x: Float, y: Float) = false
    open fun down(pid: Int, x: Float, y: Float, z: Float): Boolean = false
    open fun move(pid: Int, x: Float, y: Float, z: Float) {}
    open fun up(pid: Int, x: Float, y: Float) {}
    open fun cancel() {}
    open fun leave() {}
}

@SuppressLint("ViewConstructor")
class WorkshopView(val app: MainActivity) : View(app) {

    var u = 1f                                   // design unit -> pixels (layout is designed for 1280 x 800)
    lateinit var canvas: Canvas
    private val ctls = ArrayList<Ctl>()
    private val drags = HashMap<Int, Drag>()
    private val owned = HashSet<Int>()
    val uiHandler = Handler(Looper.getMainLooper())
    private var lastTapCtl: RectF? = null
    private var lastTapTime = 0L
    private var zMin = -1f

    val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    val txt = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tmp = RectF()

    val play = PlayPage(this)
    val patchPage = PatchPage(this)
    val tapePage = TapePage(this)
    private val pages = listOf(play, patchPage, tapePage)
    var page = 0
        set(v) { if (v != field) { pages[field].leave(); releaseTouches(); field = v } }

    // ================================================================== drawing helpers
    fun rect(l: Float, t: Float, w: Float, h: Float) = RectF(l * u, t * u, (l + w) * u, (t + h) * u)

    fun box(r: RectF, color: Int, rad: Float = 8f) {
        fill.color = color
        canvas.drawRoundRect(r, rad * u, rad * u, fill)
    }

    /** text with size in design units */
    fun text(s: String, x: Float, y: Float, size: Float, color: Int, align: Paint.Align = Paint.Align.LEFT, bold: Boolean = false) =
        textPx(s, x, y, size * u, color, align, bold)

    fun textPx(s: String, x: Float, y: Float, px: Float, color: Int, align: Paint.Align = Paint.Align.LEFT, bold: Boolean = false) {
        txt.textSize = px
        txt.color = color
        txt.textAlign = align
        txt.isFakeBoldText = bold
        canvas.drawText(s, x, y, txt)
    }

    /** shortens s with an ellipsis to fit maxPx */
    fun fit(s: String, px: Float, maxPx: Float): String {
        txt.textSize = px
        if (txt.measureText(s) <= maxPx) return s
        var n = s.length
        while (n > 1 && txt.measureText(s.take(n) + "…") > maxPx) n--
        return s.take(n) + "…"
    }

    /** word-wraps s into at most maxLines lines of maxPx width (last line gets an ellipsis) */
    fun wrap(s: String, px: Float, maxPx: Float, maxLines: Int): List<String> {
        txt.textSize = px
        val out = ArrayList<String>()
        var line = ""
        for (word in s.split(' ')) {
            val t = if (line.isEmpty()) word else "$line $word"
            if (txt.measureText(t) <= maxPx) line = t
            else {
                out.add(line)
                line = word
                if (out.size == maxLines) break
            }
        }
        if (out.size < maxLines && line.isNotEmpty()) out.add(line)
        if (out.size == maxLines && (out.joinToString(" ").length < s.length)) out[maxLines - 1] = fit(out[maxLines - 1] + "…", px, maxPx)
        return out
    }

    fun ctl(r: RectF): Ctl = Ctl(r).also { ctls.add(it) }

    fun button(r: RectF, label: String, on: Boolean = false, accent: Int = Col.amber, size: Float = 15f, tap: (() -> Unit)? = null): Ctl {
        box(r, if (on) accent else Col.panel2, 7f)
        textPx(fit(label, size * u, r.width() - 8 * u), r.centerX(), r.centerY() + size * 0.35f * u, size * u, if (on) Col.bg else Col.text, Paint.Align.CENTER, on)
        return ctl(r).also { it.tap = tap }
    }

    fun panel(l: Float, t: Float, w: Float, h: Float, title: String, accent: Int = Col.amber): RectF {
        val r = rect(l, t, w, h)
        box(r, Col.panel, 10f)
        fill.color = accent
        canvas.drawRoundRect(RectF(r.left, r.top, r.left + 5 * u, r.top + 26 * u), 2 * u, 2 * u, fill)
        text(title, r.left + 14 * u, r.top + 19 * u, 15f, Col.text, bold = true)
        return r
    }

    /** a knob in pixels; label/value drawn below at labelPx size (0 = no text) */
    fun knobPx(x: Float, y: Float, r: Float, label: String, value: String, v: Float, bipolar: Boolean, accent: Int, labelPx: Float): Ctl {
        tmp.set(x - r, y - r, x + r, y + r)
        stroke.strokeWidth = r * 0.22f
        stroke.color = Col.well
        canvas.drawArc(tmp, 135f, 270f, false, stroke)
        stroke.color = accent
        val vv = v.coerceIn(0f, 1f)
        if (bipolar) {
            val a = (vv - 0.5f) * 270f
            canvas.drawArc(tmp, 270f + min(a, 0f), abs(a) + 0.5f, false, stroke)
        } else canvas.drawArc(tmp, 135f, 270f * vv + 0.5f, false, stroke)
        val ang = Math.toRadians(135.0 + 270.0 * vv)
        stroke.strokeWidth = r * 0.13f
        stroke.color = Col.text
        canvas.drawLine(x + cos(ang).toFloat() * r * 0.35f, y + sin(ang).toFloat() * r * 0.35f, x + cos(ang).toFloat() * r * 0.9f, y + sin(ang).toFloat() * r * 0.9f, stroke)
        if (labelPx > 0f) {
            val maxW = r * 3.4f
            textPx(fit(label, labelPx, maxW), x, y + r + labelPx * 1.25f, labelPx, Col.sub, Paint.Align.CENTER)
            textPx(fit(value, labelPx, maxW), x, y + r + labelPx * 2.45f, labelPx, Col.text, Paint.Align.CENTER)
        }
        val pad = r * 0.6f
        return ctl(RectF(x - r - pad, y - r - pad * 0.5f, x + r + pad, y + r + labelPx * 2.6f)).also { it.sens = 230 * u }
    }

    /** a horizontal value bar (for compact rows) */
    fun bar(r: RectF, label: String, v: Float, bipolar: Boolean, accent: Int, size: Float = 12.5f): Ctl {
        box(r, Col.well, 6f)
        fill.color = Col.alpha(accent, 0xB0)
        if (bipolar) {
            val mid = r.centerX(); val e = r.left + r.width() * v
            canvas.drawRect(min(mid, e), r.top + 4 * u, maxOf(mid, e), r.bottom - 4 * u, fill)
        } else canvas.drawRect(r.left + 3 * u, r.top + 4 * u, r.left + 3 * u + (r.width() - 6 * u) * v.coerceIn(0f, 1f), r.bottom - 4 * u, fill)
        textPx(fit(label, size * u, r.width() - 6 * u), r.centerX(), r.centerY() + size * 0.36f * u, size * u, Col.text, Paint.Align.CENTER)
        return ctl(r).also { it.horizontal = true; it.sens = 220 * u }
    }

    /** a knob for a module parameter, at pixel position and size */
    fun paramKnob(n: PNode, p: Int, x: Float, y: Float, r: Float, labelPx: Float, label: String? = null): Ctl {
        val d = n.def
        val pd = d.params[p]
        val c = knobPx(x, y, r, label ?: pd.name, Native.paramText(n.type, p, n.v[p]), n.v[p], pd.bipolar, n.colour, labelPx)
        wireParam(c, n, p)
        return c
    }

    /** a pill showing a choice parameter */
    fun paramChoice(n: PNode, p: Int, r: RectF, labelPx: Float, label: String? = null): Ctl {
        val pd = n.def.params[p]
        box(r, Col.panel2, 6f)
        val idx = n.v[p].toInt().coerceIn(0, pd.choices.size - 1)
        val acc = n.colour
        if (labelPx > 0f) {
            textPx(fit(label ?: pd.name, labelPx, r.width() - 6 * u), r.centerX(), r.top + labelPx * 1.15f, labelPx, Col.sub, Paint.Align.CENTER)
            textPx(fit(pd.choices[idx], labelPx * 1.1f, r.width() - 6 * u), r.centerX(), r.bottom - labelPx * 0.55f, labelPx * 1.1f, acc, Paint.Align.CENTER, true)
        }
        val c = ctl(r)
        c.tap = {
            if (pd.choices.size <= 2) app.setParam(n, p, ((idx + 1) % pd.choices.size).toFloat())
            else app.pick(pd.name, pd.choices) { i -> app.setParam(n, p, i.toFloat()) }
        }
        c.long = { paramMenu(n, p) }
        return c
    }

    fun wireParam(c: Ctl, n: PNode, p: Int) {
        val pd = n.def.params[p]
        c.get = { n.v[p] }
        c.set = { nv -> app.setParam(n, p, if (pd.type == 3) snapSemi(n, p, nv) else nv) }
        c.dbl = { app.setParam(n, p, pd.def) }
        c.long = { paramMenu(n, p) }
    }

    /** semitone knobs snap to whole semitones */
    private fun snapSemi(n: PNode, p: Int, v: Float): Float {
        val txt = Native.paramText(n.type, p, 1f)
        val range = txt.filter { it.isDigit() || it == '.' }.toFloatOrNull() ?: return v
        val steps = 2f * range
        return (v * steps).roundToInt() / steps
    }

    fun paramMenu(n: PNode, p: Int) {
        val q = Quick(n.id, p)
        val on = app.patch.quick.contains(q)
        val items = listOf(if (on) "Remove from Play page" else "Put on Play page", "Reset to default")
        app.pick("${n.def.name}: ${n.def.params[p].name}", items) { i ->
            when (i) {
                0 -> if (on) app.patch.quick.remove(q) else if (app.patch.quick.size >= 6) app.toast("The Play page has room for 6 knobs") else app.patch.quick.add(q)
                1 -> app.setParam(n, p, n.def.params[p].def)
            }
        }
    }

    // ================================================================== frame
    override fun onDraw(c: Canvas) {
        canvas = c
        u = min(width / 1280f, height / 800f)
        ctls.clear()
        c.drawColor(Col.bg)
        pages[page].draw()
        drawTop()
    }

    private fun drawTop() {
        box(RectF(0f, 0f, width.toFloat(), 56 * u), Col.bg, 0f)
        val tabs = listOf("PLAY", "PATCH", "TAPE")
        for (i in tabs.indices) button(rect(10f + i * 104f, 8f, 98f, 42f), tabs[i], page == i, size = 16f) { page = i }
        // which app this is, in its own colour (TinyStudio is blue)
        val badge = rect(326f, 8f, 72f, 42f)
        box(badge, Col.amber, 7f)
        text("WORKSHOP", badge.centerX(), badge.centerY() - 1 * u, 11f, Col.bg, Paint.Align.CENTER, true)
        text("tape", badge.centerX(), badge.centerY() + 12 * u, 10f, Col.panel3, Paint.Align.CENTER)
        button(rect(404f, 8f, 196f, 42f), app.patch.name, size = 15f) { app.patchMenu() }
        val s = app.status
        val cpu = (s[St.CPU] * 100).roundToInt()
        text("CPU $cpu%", 612 * u, 26 * u, 13f, if (cpu > 70) Col.clay else Col.sub)
        text("voices ${s[St.VOICES].toInt()}/${app.patch.voices}", 612 * u, 44 * u, 13f, Col.sub)
        // tape status
        var rec = false
        for (k in 0 until T.SLOTS) { val st = s[St.SLOT0 + k * St.SLOT_N].toInt(); if (st == T.REC || st == T.DUB) rec = true }
        val playing = s[St.PLAYING] > 0.5f
        val tr = rect(720f, 12f, 150f, 34f)
        box(tr, Col.panel, 7f)
        if (rec) { fill.color = Col.clay; canvas.drawCircle(tr.left + 16 * u, tr.centerY(), 6 * u, fill) }
        else if (playing) { fill.color = Col.moss; canvas.drawCircle(tr.left + 16 * u, tr.centerY(), 5 * u, fill) }
        val loop = s[St.LOOP_SEC]
        text(if (s[St.HAVE_LOOP] > 0.5f) "%.1fs · %d bpm".format(loop, s[St.BPM].roundToInt()) else "no loop yet", tr.left + 30 * u, tr.centerY() + 5 * u, 12.5f, Col.sub)
        if (s[St.HAVE_LOOP] > 0.5f) {
            fill.color = Col.alpha(Col.amber, 0xA0)
            canvas.drawRect(tr.left + 6 * u, tr.bottom - 4 * u, tr.left + 6 * u + (tr.width() - 12 * u) * s[St.LOOP_PHASE], tr.bottom - 2 * u, fill)
        }
        ctl(tr).tap = { page = 2 }
        // output meter
        val pk = s[St.PEAK].coerceIn(0f, 1f)
        box(rect(884f, 21f, 150f, 16f), Col.well, 4f)
        box(RectF(884 * u, 21 * u, (884 + 150 * pk) * u, 37 * u), if (pk > 0.95f) Col.clay else Col.moss, 4f)
        // REPEAT retriggers a note so you can hear the attack while editing; hold it for options (incl. latch)
        val rl = when { play.hold -> "LATCH ●"; play.repeat -> "REPEAT ●"; else -> "REPEAT" }
        button(rect(1050f, 8f, 104f, 42f), rl, play.repeat || play.hold, if (play.hold) Col.amber else Col.moss, 14f) {
            if (play.hold) play.setHold(false) else play.setRepeat(!play.repeat)
        }.long = { play.repeatMenu() }
        button(rect(1166f, 8f, 104f, 42f), "PANIC", accent = Col.clay) { releaseAll(); Native.panic() }
    }

    // ================================================================== touch
    /** contact size -> 0..1 pressure, self-calibrating to the lightest touch seen */
    private fun pressure(e: MotionEvent, i: Int): Float {
        var raw = e.getTouchMajor(i)
        if (raw <= 0f) raw = e.getSize(i) * 1000f
        if (raw <= 0f) return 0.5f
        if (zMin < 0f || raw < zMin) zMin = raw
        val range = 3.2f - 2f * app.playSet.pressSens
        return ((raw / zMin - 1f) / (range - 1f)).coerceIn(0f, 1f)
    }
    fun resetPressure() { zMin = -1f }

    private fun releaseTouches() {
        for (pid in owned) pages[page].up(pid, -1f, -1f)
        owned.clear()
        for (d in drags.values) d.longTask?.let { uiHandler.removeCallbacks(it) }
        drags.clear()
        pages[page].cancel()
    }

    fun releaseAll() {
        releaseTouches()
        play.releaseNotes()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val pg = pages[page]
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val i = e.actionIndex
                val pid = e.getPointerId(i)
                val x = e.getX(i); val y = e.getY(i)
                if (y > 56 * u && pg.first(x, y) && pg.down(pid, x, y, pressure(e, i))) owned.add(pid)
                else {
                    val c = ctls.lastOrNull { it.r.contains(x, y) }
                    if (c != null) {
                        val d = Drag(c, x, y, c.get?.invoke() ?: 0f)
                        c.long?.let { l ->
                            val task = Runnable { if (!d.moved) { d.longDone = true; l(); invalidate() } }
                            d.longTask = task
                            uiHandler.postDelayed(task, 500)
                        }
                        drags[pid] = d
                    } else if (y > 56 * u && pg.down(pid, x, y, pressure(e, i))) owned.add(pid)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                for (i in 0 until e.pointerCount) {
                    val pid = e.getPointerId(i)
                    val x = e.getX(i); val y = e.getY(i)
                    if (pid in owned) { pg.move(pid, x, y, pressure(e, i)); continue }
                    val d = drags[pid] ?: continue
                    if (!d.moved && hypot(x - d.x0, y - d.y0) > 10 * u) {
                        d.moved = true
                        d.longTask?.let { uiHandler.removeCallbacks(it) }
                    }
                    val set = d.ctl.set
                    if (d.moved && set != null && !d.longDone) {
                        val delta = if (d.ctl.horizontal) (x - d.x0) else (d.y0 - y)
                        val span = d.ctl.hi - d.ctl.lo
                        var nv = d.v0 + delta / d.ctl.sens * span
                        nv = if (d.ctl.wrap) d.ctl.lo + ((nv - d.ctl.lo) % span + span) % span else nv.coerceIn(d.ctl.lo, d.ctl.hi)
                        set(nv)
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val i = e.actionIndex
                val pid = e.getPointerId(i)
                if (owned.remove(pid)) pg.up(pid, e.getX(i), e.getY(i))
                drags.remove(pid)?.let { d ->
                    d.longTask?.let { uiHandler.removeCallbacks(it) }
                    uiHandler.post { app.commit() }
                    if (d.moved) d.ctl.end?.invoke()
                    if (!d.moved && !d.longDone) {
                        val now = SystemClock.uptimeMillis()
                        val dbl = d.ctl.dbl
                        if (dbl != null && lastTapCtl == d.ctl.r && now - lastTapTime < 320) { dbl(); lastTapCtl = null }
                        else { d.ctl.tap?.invoke(); lastTapCtl = d.ctl.r; lastTapTime = now }
                    }
                }
            }
            MotionEvent.ACTION_CANCEL -> releaseTouches()
        }
        invalidate()
        return true
    }
}
