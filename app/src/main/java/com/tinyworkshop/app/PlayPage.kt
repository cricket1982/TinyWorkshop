package com.tinyworkshop.app

import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import kotlin.math.floor
import kotlin.math.roundToInt

private class GridTouch(var id: Int, var row: Int, var col: Int, val t0: Long, val x0: Float) {
    var pitch = 60f
    var vel = 0.8f
    var peakZ = 0f
    var x = 0.5f
    var y = 0.5f
    var z = 0f
    var px = 0f
    var py = 0f
    var slide = 0f
    // snap mode: continuous column position, finger speed and how far the pitch has settled onto the nearest note
    var colF = -1f
    var lastMove = 0L
    var speed = 0f
    var settle = 1f
    var rowOff = 0f     // pitch offset left over from crossing into another row, eased away over ~0.1 s
}

/** The touch grid (from TinyTerra), the Play page knobs and a strip of tape pads. */
class PlayPage(w: WorkshopView) : Page(w) {
    private val grid = HashMap<Int, GridTouch>()
    private val held = ArrayList<GridTouch>()
    var hold = false
        private set

    // ---- REPEAT: retrigger a note on a timer (the last note played, or the grid's root)
    var repeat = false
        private set
    private var repeatRate = 1                 // index into repeatBeats
    private var repeatGate = 0.5f
    private val repeatBeats = listOf(0.5f, 1f, 2f, 4f, 8f)
    private val repeatNames = listOf("1/8", "1/4", "1/2", "1 bar", "2 bars")
    private var lastPitch = -1f
    private var repId = 1_000_000
    private var repOn = -1
    private val repOff = Runnable { if (repOn >= 0) { Native.noteOff(repOn); repOn = -1 } }
    private val repTick = object : Runnable {
        override fun run() {
            if (!repeat) return
            repOff.run()
            val id = repId++
            repOn = id
            val p = if (lastPitch >= 0f) lastPitch else 12f * (play.octave + 1) + play.root
            Native.noteOn(id, p, 0.85f, 0.5f, 0.5f, 0.5f)
            val bpm = app.status[St.BPM].takeIf { it > 1f } ?: 120f
            val ms = (repeatBeats[repeatRate] * 60000f / bpm).toLong().coerceAtLeast(40L)
            w.uiHandler.postDelayed(repOff, (ms * repeatGate).toLong().coerceAtLeast(10L))
            w.uiHandler.postDelayed(this, ms)
        }
    }

    fun setRepeat(on: Boolean) {
        repeat = on
        w.uiHandler.removeCallbacks(repTick)
        w.uiHandler.removeCallbacks(repOff)
        repOff.run()
        if (on) w.uiHandler.post(repTick)
    }

    fun repeatMenu() {
        val gates = listOf(0.15f, 0.5f, 0.9f)
        val gateNames = listOf("short", "half", "long")
        val items = repeatNames.mapIndexed { i, n -> (if (i == repeatRate) "● " else "   ") + "Every $n" } +
            listOf("Note length: ${gateNames[gates.indexOf(repeatGate).coerceAtLeast(0)]}", "Plays: " + if (lastPitch >= 0) "last note you played" else "the grid's root",
                if (hold) "Latch held notes: on" else "Latch held notes: off (the old HOLD)")
        app.pick("Repeat", items) { i ->
            when {
                i < repeatNames.size -> { repeatRate = i; if (!repeat) setRepeat(true) }
                i == repeatNames.size -> repeatGate = gates[(gates.indexOf(repeatGate) + 1) % gates.size]
                i == repeatNames.size + 1 -> lastPitch = -1f
                else -> { setRepeat(false); setHold(!hold) }
            }
        }
    }
    private var nextId = 1
    private val gridR = RectF()
    private val names = arrayOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")
    private val play get() = app.playSet
    private val u get() = w.u

    override fun draw() {
        val y = 62f
        val sc = play.currentScale
        w.button(w.rect(10f, y, 190f, 40f), "Scale: ${sc.name}", size = 14f) {
            val items = Scale.all.map { it.name } + listOf("Load Scala file…") + (play.custom?.let { listOf("Custom: ${it.name}") } ?: emptyList())
            app.pick("Scale", items) { i ->
                when {
                    i < Scale.all.size -> play.scale = i
                    i == Scale.all.size -> app.openScala()
                    else -> play.scale = -1
                }
            }
        }
        w.button(w.rect(206f, y, 90f, 40f), "Root ${names[play.root]}", size = 14f) { app.pick("Root", names.toList()) { play.root = it } }
        w.button(w.rect(302f, y, 40f, 40f), "−") { play.octave = (play.octave - 1).coerceAtLeast(0) }
        w.text("Oct ${play.octave}", 366 * u, (y + 26) * u, 14f, Col.text, Paint.Align.CENTER)
        w.button(w.rect(390f, y, 40f, 40f), "+") { play.octave = (play.octave + 1).coerceAtMost(7) }
        w.button(w.rect(436f, y, 110f, 40f), "Grid ${play.cols}×${play.rows}", size = 14f) {
            val opts = listOf(4 to 3, 5 to 3, 6 to 4, 8 to 4, 8 to 5, 10 to 6, 12 to 6)
            app.pick("Grid (columns × rows)", opts.map { "${it.first} × ${it.second}" }) { i -> releaseGrid(); play.cols = opts[i].first; play.rows = opts[i].second }
        }
        w.button(w.rect(552f, y, 40f, 40f), "−") { play.rowStep = (play.rowStep - 1).coerceAtLeast(0) }
        w.text("Row +${play.rowStep}", 626 * u, (y + 26) * u, 14f, Col.text, Paint.Align.CENTER)
        w.button(w.rect(660f, y, 40f, 40f), "+") { play.rowStep = (play.rowStep + 1).coerceAtMost(24) }
        // lock -> glide -> snap -> retrig
        val slideNames = mapOf(0 to "Slide: lock", 1 to "Slide: glide", 3 to "Slide: snap", 2 to "Slide: retrig")
        val slideNext = mapOf(0 to 1, 1 to 3, 3 to 2, 2 to 0)
        w.button(w.rect(706f, y, 130f, 40f), slideNames[play.slide] ?: "Slide: lock", size = 14f) {
            releaseGrid(); play.slide = slideNext[play.slide] ?: 0
        }.long = {
            app.pick("Sliding along a row", listOf("Lock: the note stays put", "Glide: pitch follows your finger exactly",
                "Snap: pitch follows (rows too), then settles on the note you stop on", "Retrig: a new note for each cell")) { i ->
                releaseGrid(); play.slide = listOf(0, 1, 3, 2)[i]
            }
        }
        w.button(w.rect(842f, y, 100f, 40f), if (play.tilt) "Tilt on" else "Tilt off", play.tilt, Col.sky, 14f) { app.setTilt(!play.tilt) }
        val v = app.patch.voices
        w.button(w.rect(948f, y, 110f, 40f), if (v == 1) "Mono" else "Voices $v", v == 1, Col.violet, 14f) { app.voicesMenu() }
        w.button(w.rect(1064f, y, 100f, 40f), if (play.touchVel) "Vel: touch" else "Vel: fixed", play.touchVel, Col.amber, 13f) { play.touchVel = !play.touchVel }
        if (play.tilt) {
            val t = app.tiltNow
            w.box(w.rect(1170f, y, 40f, 40f), Col.well, 6f)
            w.fill.color = Col.sky
            w.canvas.drawCircle((1190 + t[0] * 16) * u, (y + 20 - t[1] * 16) * u, 5 * u, w.fill)
        }

        settleTick()
        drawTapeStrip(110f)
        drawQuick()
        drawGrid(162f)
    }

    // ------------------------------------------------------------------ tape pads
    private fun drawTapeStrip(y: Float) {
        val s = app.status
        val playing = s[St.PLAYING] > 0.5f
        w.button(w.rect(10f, y, 54f, 44f), if (playing) "■" else "▶", playing, Col.moss, 18f) { Native.tapeCmd(if (playing) T.C_STOP else T.C_PLAY, 0) }
        for (k in 0 until T.SLOTS) {
            val r = w.rect(72f + k * 96f, y, 90f, 44f)
            tapePad(r, k, 14f)
        }
        w.button(w.rect(846f, y, 92f, 44f), if (play.dubMode) "Tap: DUB" else "Tap: MUTE", play.dubMode, Col.amber, 13f) { play.dubMode = !play.dubMode }
        val r = w.rect(946f, y + 6f, 218f, 32f)
        w.box(r, Col.well, 6f)
        if (s[St.HAVE_LOOP] > 0.5f) {
            w.fill.color = Col.alpha(Col.amber, 0x90)
            w.canvas.drawRect(r.left + 3 * u, r.top + 3 * u, r.left + 3 * u + (r.width() - 6 * u) * s[St.LOOP_PHASE], r.bottom - 3 * u, w.fill)
            w.text("%.2fs · %d bpm".format(s[St.LOOP_SEC], s[St.BPM].roundToInt()), r.centerX(), r.centerY() + 5 * u, 13f, Col.text, Paint.Align.CENTER)
        } else w.text(if (s[St.COUNT_BEATS] > 0f) "count-in…" else if (s[St.DEFINING] > 0.5f) "recording first loop…" else "tap a pad to record",
            r.centerX(), r.centerY() + 5 * u, 12.5f, Col.sub, Paint.Align.CENTER)
        w.ctl(r).tap = { w.page = 2 }
    }

    /** one slot pad: tap records / stops / mutes or dubs, hold for more (shared with the Tape page) */
    fun tapePad(r: RectF, k: Int, size: Float) {
        val s = app.status
        val b = St.SLOT0 + k * St.SLOT_N
        val state = s[b + St.S_STATE].toInt()
        val muted = app.tapeSet.slot[k][T.MUTE] > 0.5f
        val pulse = (SystemClock.uptimeMillis() / 250) % 2 == 0L
        val count = s[St.COUNT_BEATS].toInt()
        val col = when (state) {
            T.REC -> if (pulse) Col.clay else Col.alpha(Col.clay, 0x90)
            T.ARMED -> if (pulse) Col.amber else Col.alpha(Col.clay, 0x90)
            T.DUB -> Col.amber
            T.PLAY -> if (muted) Col.panel3 else Col.moss
            else -> Col.panel2
        }
        w.box(r, col, 8f)
        val tc = if (state == T.EMPTY || (state == T.PLAY && muted)) Col.sub else Col.bg
        val size = if (state == T.ARMED && count > 0) size * 1.5f else size
        val label = when (state) {
            T.REC -> "REC"; T.DUB -> "DUB"
            T.ARMED -> if (count > 0) "$count" else "wait"
            T.PLAY -> if (muted) "muted" else "${k + 1}"
            else -> "${k + 1}"
        }
        w.textPx(label, r.centerX(), r.centerY() + size * 0.36f * u, size * u, tc, Paint.Align.CENTER, true)
        val ph = s[b + St.S_PHASE]
        if (state != T.EMPTY) {
            w.fill.color = Col.alpha(Col.bg, 0x90)
            w.canvas.drawRect(r.left + 4 * u, r.bottom - 6 * u, r.left + 4 * u + (r.width() - 8 * u) * ph.coerceIn(0f, 1f), r.bottom - 3 * u, w.fill)
        }
        val c = w.ctl(r)
        c.tap = {
            when (state) {
                T.EMPTY, T.REC, T.ARMED -> app.tapeCmd(T.C_REC, k)
                T.DUB -> app.tapeCmd(T.C_DUB, k)
                else -> if (play.dubMode) app.tapeCmd(T.C_DUB, k) else app.tapeSet.setS(k, T.MUTE, if (muted) 0f else 1f)
            }
        }
        c.long = { app.slotMenu(k) }
    }

    // ------------------------------------------------------------------ Play page knobs
    private fun drawQuick() {
        val p = app.patch
        p.quick.removeAll { p.node(it.node) == null }
        var y = 200f
        for (q in p.quick.toList()) {
            val n = p.node(q.node) ?: continue
            val c = w.paramKnob(n, q.param, 1222 * u, y * u, 22 * u, 11.5f * u, shortLabel(n, q.param))
            c.long = { w.paramMenu(n, q.param) }
            y += 98f
        }
        if (p.quick.size < 6) w.button(w.rect(1180f, y - 20f, 84f, 36f), "+ knob", size = 13f) { addQuick() }
    }

    private fun shortLabel(n: PNode, p: Int): String {
        val sameType = app.patch.nodes.count { it.type == n.type } > 1
        return (if (sameType) "${n.def.name} ${n.id} " else "${n.def.name} ") + n.def.params[p].name
    }

    private fun addQuick() {
        val nodes = app.patch.nodes.filter { it.def.params.any { p -> p.isKnob } }
        app.pick("Which module?", nodes.map { "${it.def.name} ${it.id}" }) { i ->
            val n = nodes[i]
            val ps = n.def.params.filter { it.isKnob }
            app.pick("Which knob?", ps.map { it.name }) { j -> app.patch.quick.add(Quick(n.id, ps[j].index)) }
        }
    }

    // ------------------------------------------------------------------ grid
    private fun pitchAt(row: Int, col: Float): Float {
        val sc = play.currentScale
        val base = 12f * (play.octave + 1) + play.root
        val c0 = floor(col).toInt()
        val fr = col - c0
        val p0 = sc.semis(c0 + row * play.rowStep)
        if (fr < 1e-4f) return base + p0
        val p1 = sc.semis(c0 + 1 + row * play.rowStep)
        return base + p0 + (p1 - p0) * fr
    }

    private fun noteLabel(row: Int, col: Int): String {
        val sc = play.currentScale
        val deg = col + row * play.rowStep
        val semis = sc.semis(deg)
        return if (sc.is12) {
            val m = (12 * (play.octave + 1) + play.root + semis).roundToInt()
            names[Math.floorMod(m, 12)] + (Math.floorDiv(m, 12) - 1)
        } else {
            val d = Math.floorMod(deg, sc.size)
            "${d + 1}·${(semis * 100f).roundToInt() % sc.period.roundToInt()}¢"
        }
    }

    private fun drawGrid(top: Float) {
        val sc = play.currentScale
        gridR.set(10 * u, top * u, 1164 * u, 792 * u)
        val cols = play.cols; val rows = play.rows
        val gap = 6 * u
        val cw = (gridR.width() - gap * (cols - 1)) / cols
        val ch = (gridR.height() - gap * (rows - 1)) / rows
        val lit = HashSet<Int>()
        for (t in grid.values) lit.add(t.row * 100 + t.col)
        for (t in held) lit.add(t.row * 100 + t.col)
        for (r in 0 until rows) for (c in 0 until cols) {
            val left = gridR.left + c * (cw + gap)
            val tp = gridR.bottom - (r + 1) * ch - r * gap
            val cell = RectF(left, tp, left + cw, tp + ch)
            val deg = c + r * play.rowStep
            val isRoot = Math.floorMod(deg, sc.size) == 0
            w.box(cell, if (r * 100 + c in lit) Col.panel3 else if (isRoot) Col.root else Col.panel, 12f)
            if (r * 100 + c in lit) {
                w.stroke.color = Col.amber; w.stroke.strokeWidth = 2 * u
                w.canvas.drawRoundRect(cell, 12 * u, 12 * u, w.stroke)
            }
            w.text(noteLabel(r, c), cell.left + 10 * u, cell.top + 22 * u, 14f, if (isRoot) Col.amber else Col.sub)
        }
        for (t in grid.values + held) {
            w.fill.color = Col.alpha(if (held.contains(t)) Col.moss else Col.amber, 0x90)
            w.canvas.drawCircle(t.px, t.py, (16 + t.z * 46) * u, w.fill)
            w.stroke.color = Col.text; w.stroke.strokeWidth = 1.5f * u
            w.canvas.drawCircle(t.px, t.py, (16 + t.vel * 46) * u, w.stroke)
        }
    }

    private fun cellAt(x: Float, y: Float): Pair<Int, Int> {
        val gap = 6 * u
        val cw = (gridR.width() - gap * (play.cols - 1)) / play.cols
        val ch = (gridR.height() - gap * (play.rows - 1)) / play.rows
        val c = ((x - gridR.left) / (cw + gap)).toInt().coerceIn(0, play.cols - 1)
        val r = ((gridR.bottom - y) / (ch + gap)).toInt().coerceIn(0, play.rows - 1)
        return Pair(r, c)
    }

    private fun cellRect(r: Int, c: Int): RectF {
        val gap = 6 * u
        val cw = (gridR.width() - gap * (play.cols - 1)) / play.cols
        val ch = (gridR.height() - gap * (play.rows - 1)) / play.rows
        val left = gridR.left + c * (cw + gap)
        val tp = gridR.bottom - (r + 1) * ch - r * gap
        return RectF(left, tp, left + cw, tp + ch)
    }

    private fun updateTouch(t: GridTouch, x: Float, y: Float, z: Float, now: Long) {
        t.px = x; t.py = y; t.z = z
        val cell = cellRect(t.row, t.col)
        if (play.slide == 1 || play.slide == 3) {
            val gap = 6 * u
            val cw = (gridR.width() - gap * (play.cols - 1)) / play.cols
            val colF = ((x - gridR.left) / (cw + gap) - 0.5f + gap / (2 * (cw + gap))).coerceIn(-0.5f, play.cols - 0.5f)
            if (play.slide == 3) {
                // crossing into another row (with a little hysteresis) moves the target note to that row
                val (r, _) = cellAt(x, y)
                if (r != t.row) {
                    val cur = cellRect(t.row, 0)
                    val margin = 0.12f * cur.height()
                    val crossed = if (r > t.row) y < cur.top - margin else y > cur.bottom + margin
                    if (crossed) {
                        val before = t.pitch
                        t.row = r
                        if (t.colF >= -0.5f) t.rowOff = before - snapPitch(t)
                    }
                }
                if (t.colF >= -0.5f) {
                    val dt = (now - t.lastMove).coerceAtLeast(1L) / 1000f
                    val v = kotlin.math.abs(colF - t.colF) / dt
                    t.speed += (v - t.speed) * 0.5f
                    if (t.speed > 1.5f) t.settle *= 0.4f   // moving: let the pitch follow the finger
                }
                t.colF = colF
                t.lastMove = now
                t.col = kotlin.math.round(colF).toInt().coerceIn(0, play.cols - 1)
                t.pitch = snapPitch(t) + t.rowOff
            } else t.pitch = pitchAt(t.row, colF)
            val (_, c) = cellAt(x, y)
            val cr = cellRect(t.row, c)
            t.x = ((x - cr.left) / cr.width()).coerceIn(0f, 1f)
        } else t.x = ((x - cell.left) / cell.width()).coerceIn(0f, 1f)
        val ycell = if (play.slide == 3) cellRect(t.row, t.col) else cell
        t.y = ((ycell.bottom - y) / ycell.height()).coerceIn(0f, 1f)
        t.slide = ((x - t.x0) / cell.width()).coerceIn(-1f, 1f)
        if (now - t.t0 < 60) {
            t.peakZ = maxOf(t.peakZ, z)
            if (play.touchVel) t.vel = 0.3f + 0.7f * t.peakZ
        }
    }

    private fun snapPitch(t: GridTouch): Float {
        val raw = pitchAt(t.row, t.colF)
        val near = pitchAt(t.row, kotlin.math.round(t.colF).coerceIn(0f, play.cols - 1f))
        return raw + (near - raw) * t.settle
    }

    /** snap mode, every frame: a finger that has slowed or stopped eases its pitch onto the nearest note */
    private fun settleTick() {
        if (play.slide != 3) return
        val now = SystemClock.uptimeMillis()
        for (t in grid.values) {
            if (t.colF < -0.5f) continue
            val still = now - t.lastMove > 45 || t.speed < 1.2f
            if (now - t.lastMove > 45) t.speed *= 0.5f
            val target = if (still) 1f else 0f
            val ns = t.settle + (target - t.settle) * (if (still) 0.35f else 0.5f)
            t.rowOff = if (kotlin.math.abs(t.rowOff) < 0.002f) 0f else t.rowOff * 0.55f
            if (kotlin.math.abs(ns - t.settle) < 1e-4f && t.rowOff == 0f) continue
            t.settle = ns
            val p = snapPitch(t) + t.rowOff
            if (kotlin.math.abs(p - t.pitch) > 1e-4f) {
                t.pitch = p
                Native.touch(t.id, t.pitch, t.vel, t.x, t.y, t.z, t.slide)
            }
        }
    }

    override fun first(x: Float, y: Float) = gridR.contains(x, y)

    override fun down(pid: Int, x: Float, y: Float, z: Float): Boolean {
        if (!gridR.contains(x, y)) return false
        val (r, c) = cellAt(x, y)
        held.firstOrNull { it.row == r && it.col == c }?.let { Native.noteOff(it.id); held.remove(it) }
        val now = SystemClock.uptimeMillis()
        val t = GridTouch(nextId++, r, c, now, x)
        t.pitch = pitchAt(r, c.toFloat())
        t.lastMove = now
        lastPitch = t.pitch
        t.vel = if (play.touchVel) 0.3f + 0.7f * z else 0.8f
        t.peakZ = z
        updateTouch(t, x, y, z, now)
        grid[pid] = t
        Native.noteOn(t.id, t.pitch, t.vel, t.x, t.y, t.z)
        return true
    }

    override fun move(pid: Int, x: Float, y: Float, z: Float) {
        val t = grid[pid] ?: return
        val now = SystemClock.uptimeMillis()
        if (play.slide == 2) {
            val (r, c) = cellAt(x, y)
            if (r != t.row || c != t.col) {
                Native.noteOff(t.id)
                val nt = GridTouch(nextId++, r, c, now, x)
                nt.pitch = pitchAt(r, c.toFloat()); nt.vel = t.vel; nt.peakZ = z
                updateTouch(nt, x, y, z, now)
                grid[pid] = nt
                Native.noteOn(nt.id, nt.pitch, nt.vel, nt.x, nt.y, nt.z)
                return
            }
        }
        updateTouch(t, x, y, z, now)
        Native.touch(t.id, t.pitch, t.vel, t.x, t.y, t.z, t.slide)
    }

    override fun up(pid: Int, x: Float, y: Float) {
        val t = grid.remove(pid) ?: return
        if (hold) held.add(t) else Native.noteOff(t.id)
    }

    override fun cancel() = releaseGrid()
    override fun leave() = releaseGrid()

    fun setHold(on: Boolean) {
        hold = on
        if (!on) { for (t in held) Native.noteOff(t.id); held.clear() }
    }

    private fun releaseGrid() {
        for (t in grid.values) if (hold) held.add(t) else Native.noteOff(t.id)
        grid.clear()
    }

    fun releaseNotes() {
        setRepeat(false)
        for (t in grid.values) Native.noteOff(t.id)
        grid.clear()
        for (t in held) Native.noteOff(t.id)
        held.clear()
    }
}
