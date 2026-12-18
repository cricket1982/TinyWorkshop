package com.tinyworkshop.app

import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * The patch editor: modules on a canvas you can pan (one finger on empty space) and zoom (two fingers).
 * Drag from an output to an input to patch; drag a plugged input away to unplug or move the cable.
 * Drag a module by its title bar; hold the title bar for its menu; tap V/G to move it between the voice and global zones.
 */
class PatchPage(w: WorkshopView) : Page(w) {
    // world -> screen
    private var camX = 0f
    private var camY = 0f
    private var zoom = 0.8f
    private val area = RectF()
    private var fitted = false

    private val u get() = w.u
    private val patch get() = app.patch

    // module layout in world units
    private val PORT_W = 82f
    private val ROW = 28f
    private val HEAD = 32f
    private val KN_W = 64f
    private val KN_H = 76f

    private class Layout(val n: PNode, val x: Float, val y: Float, val w: Float, val h: Float, val params: List<Int>, val cols: Int, val leftW: Float, val top: Float,
                         val pats: List<Int>)

    /** step pattern rows (Drum Seq) */
    private val PAT_H = 30f
    private val CELL = 21f
    private val PAT_LABEL = 26f

    /** extra space under the title bar (the Sampler's waveform) */
    private val WAVE_H = 78f

    private fun visibleParams(n: PNode): List<Int> {
        val d = n.def
        val out = ArrayList<Int>()
        for (p in 0 until d.nUser) if (!d.params[p].isPattern) out.add(p)
        for (k in d.ins.indices) {
            val a = d.attOfInput[k]
            if (a >= 0 && patch.cableInto(n.id, k) != null) out.add(a)
        }
        return out
    }

    private fun layout(n: PNode): Layout {
        val d = n.def
        val ps = visibleParams(n)
        val cols = when { ps.isEmpty() -> 0; ps.size == 1 -> 1; ps.size == 2 || ps.size == 4 -> 2; ps.size > 12 -> 4; else -> 3 }
        val rows = if (cols == 0) 0 else ceil(ps.size / cols.toFloat()).toInt()
        val leftW = if (d.ins.isEmpty()) 12f else PORT_W
        val rightW = if (d.outs.isEmpty()) 12f else PORT_W
        val pats = d.params.filter { it.isPattern }.map { it.index }
        val patW = if (pats.isEmpty()) 0f else PAT_LABEL + 16 * CELL + 8f
        val wd = max(190f, leftW + max(max(cols, 1) * KN_W, patW) + rightW)
        val top = if (d.key == "sampler") WAVE_H else 0f
        val h = HEAD + top + max(max(d.ins.size, d.outs.size) * ROW, pats.size * PAT_H + rows * KN_H) + 12f
        return Layout(n, n.x, n.y, wd, h, ps, cols, leftW, top, pats)
    }

    private fun sx(wx: Float) = area.left + (wx - camX) * zoom * u
    private fun sy(wy: Float) = area.top + (wy - camY) * zoom * u
    private fun wx(sx: Float) = (sx - area.left) / (zoom * u) + camX
    private fun wy(sy: Float) = (sy - area.top) / (zoom * u) + camY

    private fun inPos(l: Layout, k: Int) = Pair(l.x + 12f, l.y + HEAD + l.top + ROW * k + ROW / 2)
    private fun outPos(l: Layout, k: Int) = Pair(l.x + l.w - 12f, l.y + HEAD + l.top + ROW * k + ROW / 2)

    // ------------------------------------------------------------------ interaction state
    private class CableDrag(val fromOut: Boolean, val node: Int, val port: Int, var x: Float, var y: Float, val picked: Cable? = null)
    private var cableDrag: CableDrag? = null
    private var cablePid = -1
    private var moveNode: PNode? = null
    private var movePid = -1
    private var moveOff = Pair(0f, 0f)
    private var moveMoved = false
    private val pans = HashMap<Int, Pair<Float, Float>>()
    private var pinchD0 = 0f
    private var pinchZ0 = 1f
    private var longTask: Runnable? = null
    private var downAt = Pair(0f, 0f)

    // ------------------------------------------------------------------ draw
    override fun draw() {
        area.set(0f, 108 * u, w.width.toFloat(), w.height.toFloat())
        if (!fitted) { fit(); fitted = true }
        val c = w.canvas
        c.save()
        c.clipRect(area)
        // grid dots
        w.fill.color = 0xFF221C16.toInt()
        val step = 40f
        val gx0 = floor40(wx(area.left)); val gy0 = floor40(wy(area.top))
        var gx = gx0
        while (sx(gx) < area.right) {
            var gy = gy0
            while (sy(gy) < area.bottom) { c.drawCircle(sx(gx), sy(gy), 1.5f * u, w.fill); gy += step }
            gx += step
        }
        val layouts = patch.nodes.map { layout(it) }
        for (l in layouts) drawModule(l)
        drawCables(layouts)
        c.restore()
        if (picker) drawPicker()
        drawToolbar()
    }

    private fun floor40(v: Float) = kotlin.math.floor(v / 40f) * 40f

    private fun drawToolbar() {
        w.box(RectF(0f, 56 * u, w.width.toFloat(), 108 * u), Col.bg, 0f)
        val y = 62f
        w.button(w.rect(10f, y, 140f, 40f), "+ Module", picker, Col.amber, 15f) { picker = !picker }
        val v = patch.voices
        w.button(w.rect(156f, y, 120f, 40f), if (v == 1) "Mono" else "Voices $v", v == 1, Col.violet, 14f) { app.voicesMenu() }
        w.button(w.rect(282f, y, 140f, 40f), if (patch.glide <= 0f) "Glide off" else "Glide %.0f ms".format(patch.glide * 1000), patch.glide > 0f, Col.violet, 14f) { app.glideMenu() }
        w.button(w.rect(428f, y, 70f, 40f), "Fit", size = 14f) { fit() }
        w.button(w.rect(504f, y, 44f, 40f), "−") { zoomAt(area.centerX(), area.centerY(), zoom / 1.25f) }
        w.button(w.rect(554f, y, 44f, 40f), "+") { zoomAt(area.centerX(), area.centerY(), zoom * 1.25f) }
        w.button(w.rect(610f, y, 56f, 40f), "↶", false, size = 18f) { app.undo() }.also { if (!app.canUndo) it.tap = null }
        w.button(w.rect(672f, y, 56f, 40f), "↷", false, size = 18f) { app.redo() }.also { if (!app.canRedo) it.tap = null }
        w.textPx(w.fit("Drag out → in to patch · drag a plugged input away to unplug · hold a title or port for its menu · V = per voice, G = global",
            12f * u, 530f * u), 740 * u, (y + 25) * u, 12f * u, Col.dim)
    }

    private fun drawModule(l: Layout) {
        val n = l.n
        val d = n.def
        val z = zoom * u
        val r = RectF(sx(l.x), sy(l.y), sx(l.x + l.w), sy(l.y + l.h))
        if (r.right < area.left || r.left > area.right || r.bottom < area.top || r.top > area.bottom) return
        val acc = n.colour
        w.fill.color = Col.mix(Col.panel, acc, 0.07f)
        w.canvas.drawRoundRect(r, 9 * z, 9 * z, w.fill)
        w.stroke.color = Col.alpha(acc, 0x60); w.stroke.strokeWidth = 1.5f * z
        w.canvas.drawRoundRect(r, 9 * z, 9 * z, w.stroke)
        // title bar, tinted with the module's colour
        val hb = RectF(r.left, r.top, r.right, r.top + HEAD * z)
        w.fill.color = Col.mix(Col.panel2, acc, if (n === moveNode) 0.55f else 0.33f)
        w.canvas.drawRoundRect(hb, 9 * z, 9 * z, w.fill)
        w.fill.color = acc
        w.canvas.drawRect(r.left, r.top + 6 * z, r.left + 5 * z, r.top + HEAD * z - 6 * z, w.fill)
        val ts = 14f * z
        if (ts > 5f) w.textPx(w.fit(d.name, ts, r.width() - 60 * z), r.left + 13 * z, r.top + 21 * z, ts, Col.text, bold = true)
        // zone badge
        val zb = RectF(r.right - 42 * z, r.top + 5 * z, r.right - 6 * z, r.top + HEAD * z - 5 * z)
        val zc = if (n.voice) Col.violet else Col.sky
        w.fill.color = if (d.canSwitchZone) zc else Col.alpha(zc, 0x70)
        w.canvas.drawRoundRect(zb, 5 * z, 5 * z, w.fill)
        if (ts > 5f) w.textPx(if (n.voice) "V" else "G", zb.centerX(), zb.centerY() + 4.5f * z, 13f * z, Col.bg, Paint.Align.CENTER, true)
        if (d.canSwitchZone && visible(zb)) w.ctl(zb).tap = { setZone(n, !n.voice) }

        val ps = 10.5f * z
        if (l.top > 0f) drawSampleView(n, RectF(sx(l.x + 8f), sy(l.y + HEAD + 4f), sx(l.x + l.w - 8f), sy(l.y + HEAD + l.top - 6f)), ps)
        // inputs
        for ((k, ip) in d.ins.withIndex()) {
            val (px, py) = inPos(l, k)
            val plugged = patch.cableInto(n.id, k) != null
            port(sx(px), sy(py), plugged, ip.mod >= 0)
            if (ps > 4.5f) w.textPx(w.fit(ip.name, ps, (PORT_W - 26) * z), sx(px + 14f), sy(py) + ps * 0.36f, ps, if (plugged) Col.text else Col.sub)
        }
        // outputs
        for ((k, on) in d.outs.withIndex()) {
            val (px, py) = outPos(l, k)
            val plugged = patch.cables.any { it.src == n.id && it.so == k }
            port(sx(px), sy(py), plugged, false, out = true)
            if (ps > 4.5f) w.textPx(w.fit(on, ps, (PORT_W - 26) * z), sx(px - 14f), sy(py) + ps * 0.36f, ps, if (plugged) Col.text else Col.sub, Paint.Align.RIGHT)
        }
        // step patterns
        if (l.pats.isNotEmpty()) drawPatterns(l, acc, ps)
        // knobs and choices
        for ((i, p) in l.params.withIndex()) {
            val col = i % max(1, l.cols)
            val row = i / max(1, l.cols)
            val cx = l.x + l.leftW + KN_W * (col + 0.5f)
            val cy = l.y + HEAD + l.top + l.pats.size * PAT_H + KN_H * row + 26f
            val pd = d.params[p]
            val isAtt = p >= d.nUser
            if (pd.isChoice) {
                val cr = RectF(sx(cx - KN_W / 2 + 3), sy(cy - 20f), sx(cx + KN_W / 2 - 3), sy(cy + 30f))
                if (visible(cr)) w.paramChoice(n, p, cr, if (ps > 4.5f) ps else 0f)
                else drawOnlyChoice(cr)
            } else {
                val label = if (isAtt) pd.name.removeSuffix(" CV") + " ±" else pd.name
                val kc = w.knobPx(sx(cx), sy(cy), 15f * z, label, Native.paramText(n.type, p, n.v[p]), n.v[p], pd.bipolar,
                    if (isAtt) Col.violet else acc, if (ps > 4.5f) ps else 0f)
                if (visible(kc.r)) w.wireParam(kc, n, p) else kc.r.setEmpty()
            }
        }
    }

    private fun drawPatterns(l: Layout, acc: Int, ps: Float) {
        val n = l.n
        val d = n.def
        val z = zoom * u
        val stepsP = d.params.indexOfFirst { it.name == "Steps" }
        val steps = if (stepsP >= 0) Native.paramText(n.type, stepsP, n.v[stepsP]).toIntOrNull() ?: 16 else 16
        val stepOut = d.outs.indexOf("Step")
        val cur = if (stepOut >= 0) (Native.nodeOut(n.id, stepOut) * steps + 0.5f).toInt() % steps else -1
        val x0 = l.x + l.leftW
        for ((row, p) in l.pats.withIndex()) {
            val y0 = l.y + HEAD + l.top + row * PAT_H + 3f
            val isAcc = d.params[p].name == "Acc"
            if (ps > 4.5f) w.textPx(d.params[p].name, sx(x0 + 2f), sy(y0 + PAT_H / 2 + 1f) + ps * 0.36f, ps, if (isAcc) Col.clay else Col.sub, bold = true)
            val bits = n.v[p].toInt()
            for (s in 0 until 16) {
                val cr = RectF(sx(x0 + PAT_LABEL + s * CELL + 1.5f), sy(y0 + 2f), sx(x0 + PAT_LABEL + (s + 1) * CELL - 1.5f), sy(y0 + PAT_H - 4f))
                val on = (bits shr s) and 1 == 1
                val active = s < steps
                w.fill.color = when {
                    on && active -> if (isAcc) Col.clay else acc
                    on -> Col.alpha(acc, 0x50)
                    s % 4 == 0 -> Col.panel3
                    else -> Col.panel2
                }
                if (!active && !on) w.fill.color = Col.well
                w.canvas.drawRoundRect(cr, 3 * z, 3 * z, w.fill)
                if (s == cur && row == 0) {
                    w.fill.color = Col.text
                    w.canvas.drawRect(cr.left, sy(l.y + HEAD + l.top + 1f), cr.right, sy(l.y + HEAD + l.top + 2.5f), w.fill)
                }
                if (visible(cr)) w.ctl(cr).tap = { app.setParam(n, p, (bits xor (1 shl s)).toFloat()); app.commit() }
            }
        }
    }

    /** the Sampler's waveform with its Start-End region; tap it to load */
    private fun drawSampleView(n: PNode, r: RectF, ps: Float) {
        val z = zoom * u
        w.fill.color = Col.well
        w.canvas.drawRoundRect(r, 6 * z, 6 * z, w.fill)
        val pk = app.samplePeaks(n)
        if (pk == null) {
            if (ps > 4.5f) w.textPx(if (n.sampleFile != null) "loading…" else "tap to load a WAV or a tape loop", r.centerX(), r.centerY() + ps * 0.4f, ps * 1.1f, Col.sub, Paint.Align.CENTER)
        } else {
            val bins = pk.size / 2
            val bw = r.width() / bins
            var mx = 0.05f
            for (v in pk) if (v > mx) mx = v
            val sc = (r.height() / 2 - 3 * z) / mx
            w.fill.color = Defs.colour("Source")
            for (i in 0 until bins) w.canvas.drawRect(r.left + i * bw, r.centerY() - pk[i * 2] * sc, r.left + i * bw + bw * 0.85f + 0.5f, r.centerY() + pk[i * 2 + 1] * sc + 1f, w.fill)
            val si = n.def.params.indexOfFirst { it.name == "Start" }
            val ei = n.def.params.indexOfFirst { it.name == "End" }
            val a = min(n.v[si], n.v[ei]).coerceIn(0f, 1f); val b = max(n.v[si], n.v[ei]).coerceIn(0f, 1f)
            w.fill.color = Col.alpha(Col.bg, 0xB0)
            w.canvas.drawRect(r.left, r.top, r.left + r.width() * a, r.bottom, w.fill)
            w.canvas.drawRect(r.left + r.width() * b, r.top, r.right, r.bottom, w.fill)
            if (ps > 4.5f) w.textPx(w.fit(n.sampleName ?: "", ps, r.width() - 10 * z), r.left + 5 * z, r.top + ps * 1.2f, ps, Col.text)
        }
        if (visible(r)) w.ctl(r).also { it.tap = { app.sampleMenu(n) } }
    }

    private fun drawOnlyChoice(r: RectF) { w.fill.color = Col.panel2; w.canvas.drawRoundRect(r, 6 * u, 6 * u, w.fill) }

    private fun visible(r: RectF) = r.centerY() > area.top && r.centerY() < area.bottom && r.centerX() > area.left && r.centerX() < area.right

    private fun port(x: Float, y: Float, plugged: Boolean, mod: Boolean, out: Boolean = false) {
        val z = zoom * u
        w.fill.color = Col.well
        w.canvas.drawCircle(x, y, 9 * z, w.fill)
        w.stroke.strokeWidth = 2 * z
        w.stroke.color = if (out) Col.text else if (mod) Col.violet else Col.sub
        w.canvas.drawCircle(x, y, 8 * z, w.stroke)
        if (plugged) { w.fill.color = if (out) Col.text else Col.amber; w.canvas.drawCircle(x, y, 4 * z, w.fill) }
    }

    private val path = Path()
    private val dash = DashPathEffect(floatArrayOf(14f, 8f), 0f)

    private fun drawCables(ls: List<Layout>) {
        val byId = ls.associateBy { it.n.id }
        val z = zoom * u
        for (c in patch.cables) {
            val s = byId[c.src] ?: continue
            val d = byId[c.dst] ?: continue
            val (ax, ay) = outPos(s, c.so)
            val (bx, by) = inPos(d, c.di)
            val sum = s.n.voice && !d.n.voice
            curve(sx(ax), sy(ay), sx(bx), sy(by), s.n.colour, sum)
        }
        cableDrag?.let { cd ->
            val l = byId[cd.node] ?: return
            val (px, py) = if (cd.fromOut) outPos(l, cd.port) else inPos(l, cd.port)
            if (cd.fromOut) curve(sx(px), sy(py), cd.x, cd.y, Col.text, false) else curve(cd.x, cd.y, sx(px), sy(py), Col.text, false)
        }
        w.stroke.pathEffect = null
    }

    private fun curve(x1: Float, y1: Float, x2: Float, y2: Float, col: Int, sum: Boolean) {
        val z = zoom * u
        val dx = max(40f * z, abs(x2 - x1) * 0.45f)
        val sag = min(120f * z, hypot(x2 - x1, y2 - y1) * 0.25f)
        path.reset()
        path.moveTo(x1, y1)
        path.cubicTo(x1 + dx, y1 + sag, x2 - dx, y2 + sag, x2, y2)
        w.stroke.pathEffect = if (sum) dash else null
        w.stroke.strokeWidth = 5f * z
        w.stroke.color = Col.alpha(Col.bg, 0x90)
        w.canvas.drawPath(path, w.stroke)
        w.stroke.strokeWidth = 3.2f * z
        w.stroke.color = Col.alpha(col, 0xD0)
        w.canvas.drawPath(path, w.stroke)
        w.stroke.pathEffect = null
        if (sum) {
            // voices are summed where a voice module feeds a global one
            val mx = (x1 + x2) / 2; val my = (y1 + y2) / 2 + sag * 0.75f
            w.fill.color = Col.bg
            w.canvas.drawCircle(mx, my, 9 * z, w.fill)
            w.textPx("Σ", mx, my + 4.5f * z, 13 * z, col, Paint.Align.CENTER, true)
        }
    }

    // ------------------------------------------------------------------ hit tests
    private fun portAt(x: Float, y: Float): Triple<PNode, Boolean, Int>? {
        val wxp = wx(x); val wyp = wy(y)
        val rad = max(16f, 22f / zoom)
        var best: Triple<PNode, Boolean, Int>? = null
        var bd = rad
        for (n in patch.nodes.asReversed()) {
            val l = layout(n)
            if (wxp < l.x - rad || wxp > l.x + l.w + rad || wyp < l.y - rad || wyp > l.y + l.h + rad) continue
            for (k in n.def.ins.indices) { val (px, py) = inPos(l, k); val dd = hypot(px - wxp, py - wyp); if (dd < bd) { bd = dd; best = Triple(n, false, k) } }
            for (k in n.def.outs.indices) { val (px, py) = outPos(l, k); val dd = hypot(px - wxp, py - wyp); if (dd < bd) { bd = dd; best = Triple(n, true, k) } }
        }
        return best
    }

    private fun headerAt(x: Float, y: Float): PNode? {
        val wxp = wx(x); val wyp = wy(y)
        for (n in patch.nodes.asReversed()) {
            val l = layout(n)
            if (wxp >= l.x && wxp <= l.x + l.w && wyp >= l.y && wyp <= l.y + HEAD) return n
        }
        return null
    }

    // ------------------------------------------------------------------ touch
    override fun down(pid: Int, x: Float, y: Float, z: Float): Boolean {
        if (!area.contains(x, y)) return false
        downAt = Pair(x, y)
        if (cableDrag == null && moveNode == null && pans.isEmpty()) {
            val pt = portAt(x, y)
            if (pt != null) {
                val (n, isOut, k) = pt
                if (isOut) cableDrag = CableDrag(true, n.id, k, x, y)
                else {
                    val existing = patch.cableInto(n.id, k)
                    if (existing != null) {
                        // pick the cable up by its plug
                        patch.cables.remove(existing)
                        cableDrag = CableDrag(true, existing.src, existing.so, x, y, existing)
                    } else cableDrag = CableDrag(false, n.id, k, x, y)
                }
                cablePid = pid
                val task = Runnable {
                    val cd = cableDrag ?: return@Runnable
                    if (hypot(cd.x - downAt.first, cd.y - downAt.second) < 12 * u) {
                        cd.picked?.let { patch.cables.add(it) }
                        cableDrag = null; cablePid = -1; portMenu(pt); w.invalidate()
                    }
                }
                longTask = task
                w.uiHandler.postDelayed(task, 550)
                return true
            }
            val h = headerAt(x, y)
            if (h != null) {
                moveNode = h; movePid = pid; moveMoved = false
                moveOff = Pair(wx(x) - h.x, wy(y) - h.y)
                patch.nodes.remove(h); patch.nodes.add(h)   // bring to front
                val task = Runnable { if (!moveMoved && moveNode === h) { moveNode = null; movePid = -1; moduleMenu(h); w.invalidate() } }
                longTask = task
                w.uiHandler.postDelayed(task, 500)
                return true
            }
        }
        if (cableDrag != null || moveNode != null) return false
        pans[pid] = Pair(x, y)
        if (pans.size == 2) {
            val (a, b) = pans.values.toList()
            pinchD0 = hypot(a.first - b.first, a.second - b.second)
            pinchZ0 = zoom
        }
        return true
    }

    override fun move(pid: Int, x: Float, y: Float, z: Float) {
        if (pid == cablePid) {
            cableDrag?.let { it.x = x; it.y = y }
            if (hypot(x - downAt.first, y - downAt.second) > 12 * u) cancelLong()
            return
        }
        if (pid == movePid) {
            val n = moveNode ?: return
            if (hypot(x - downAt.first, y - downAt.second) > 10 * u) { moveMoved = true; cancelLong() }
            if (moveMoved) { n.x = wx(x) - moveOff.first; n.y = wy(y) - moveOff.second }
            return
        }
        val prev = pans[pid] ?: return
        if (pans.size >= 2) {
            pans[pid] = Pair(x, y)
            val (a, b) = pans.values.toList()
            val d = hypot(a.first - b.first, a.second - b.second)
            if (pinchD0 > 20f) zoomAt((a.first + b.first) / 2, (a.second + b.second) / 2, pinchZ0 * d / pinchD0)
            // two-finger drag pans too
            camX -= (x - prev.first) / (zoom * u) / 2
            camY -= (y - prev.second) / (zoom * u) / 2
        } else {
            camX -= (x - prev.first) / (zoom * u)
            camY -= (y - prev.second) / (zoom * u)
            pans[pid] = Pair(x, y)
        }
    }

    override fun up(pid: Int, x: Float, y: Float) {
        if (pid == cablePid) {
            cancelLong()
            val cd = cableDrag
            cableDrag = null; cablePid = -1
            if (cd != null) {
                val tapped = x < 0 || hypot(x - downAt.first, y - downAt.second) < 12 * u
                if (tapped && cd.picked != null) { patch.cables.add(cd.picked); return }   // a tap leaves the cable where it was
                val pt = if (x >= 0) portAt(x, y) else null
                if (pt != null) {
                    val (n, isOut, k) = pt
                    var dst: PNode? = null
                    if (cd.fromOut && !isOut) { patch.connect(cd.node, cd.port, n.id, k); dst = n }
                    else if (!cd.fromOut && isOut) { patch.connect(n.id, k, cd.node, cd.port); dst = patch.node(cd.node) }
                    app.graphChanged()
                    if (dst != null && patch.fedOnlyByGlobal(dst))
                        app.toast("${dst.def.name} runs per voice, so it only sounds while notes are held. Tap its V to make it global.")
                    return
                }
                app.graphChanged()
            }
            return
        }
        if (pid == movePid) { cancelLong(); if (moveMoved) app.commit(); moveNode = null; movePid = -1; return }
        pans.remove(pid)
        if (pans.size < 2) pinchD0 = 0f
    }

    override fun cancel() {
        cancelLong()
        cableDrag?.picked?.let { patch.cables.add(it) }
        cableDrag = null; cablePid = -1; moveNode = null; movePid = -1; pans.clear()
    }

    private fun cancelLong() { longTask?.let { w.uiHandler.removeCallbacks(it) }; longTask = null }

    private fun zoomAt(x: Float, y: Float, nz: Float) {
        val z2 = nz.coerceIn(0.3f, 2.2f)
        val wxp = wx(x); val wyp = wy(y)
        zoom = z2
        camX = wxp - (x - area.left) / (zoom * u)
        camY = wyp - (y - area.top) / (zoom * u)
    }

    fun fit() {
        if (patch.nodes.isEmpty() || area.width() <= 0f) { camX = 0f; camY = 0f; zoom = 0.8f; return }
        val ls = patch.nodes.map { layout(it) }
        val minX = ls.minOf { it.x } - 30f; val maxX = ls.maxOf { it.x + it.w } + 30f
        val minY = ls.minOf { it.y } - 30f; val maxY = ls.maxOf { it.y + it.h } + 30f
        zoom = min(area.width() / u / (maxX - minX), area.height() / u / (maxY - minY)).coerceIn(0.3f, 1.3f)
        camX = (minX + maxX) / 2 - area.width() / (2 * zoom * u)
        camY = (minY + maxY) / 2 - area.height() / (2 * zoom * u)
    }

    fun refit() { fitted = false }

    // ------------------------------------------------------------------ menus
    // ------------------------------------------------------------------ module browser
    var picker = false
    private var pickCat = "All"
    private val cats = listOf("All", "Source", "Mod", "Process", "Drums", "I/O", "Airwindows")
    private var awCat = ""

    private fun addModule(d: MDef) {
        val cx = wx(area.centerX()) - 110f + (patch.nodes.size % 5) * 18f
        val cy = wy(area.centerY()) - 80f + (patch.nodes.size % 5) * 18f
        patch.add(d.key, cx, cy)
        picker = false
        app.graphChanged(sendParamsOf = patch.nodes.last())
    }

    private fun drawPicker() {
        val c = w.canvas
        w.fill.color = Col.alpha(Col.bg, 0xE0)
        c.drawRect(area, w.fill)
        w.ctl(RectF(area.left, area.top, area.right, area.bottom)).tap = { picker = false }
        val pr = RectF(area.left + 16 * u, area.top + 10 * u, area.right - 16 * u, area.bottom - 10 * u)
        w.box(pr, Col.panel, 12f)
        w.ctl(pr)   // taps inside the panel don't close it
        for ((i, cat) in cats.withIndex()) {
            val r = RectF(pr.left + 12 * u, pr.top + (14 + i * 52) * u, pr.left + 140 * u, pr.top + (14 + i * 52 + 44) * u)
            val col = if (cat == "All") Col.text else Defs.colour(cat)
            w.box(r, if (pickCat == cat) Col.mix(Col.panel2, col, 0.45f) else Col.panel2, 8f)
            w.fill.color = col
            c.drawRect(r.left, r.top + 8 * u, r.left + 5 * u, r.bottom - 8 * u, w.fill)
            w.textPx(if (cat == "Mod") "Modulation" else cat, r.left + 16 * u, r.centerY() + 5.5f * u, 15f * u, Col.text, bold = pickCat == cat)
            w.ctl(r).tap = { pickCat = cat }
        }
        w.textPx("Tap to add · hold for help", pr.left + 14 * u, pr.bottom - 16 * u, 11.5f * u, Col.dim)
        val order = listOf("Source", "Mod", "Process", "Drums", "I/O")
        // Airwindows: 280 effects, so they get their own category row and stay out of "All"
        var gTop = pr.top + 14 * u
        if (pickCat == "Airwindows") {
            val subs = Defs.awCategories
            if (awCat !in subs) awCat = subs.firstOrNull() ?: ""
            val left = pr.left + 156 * u
            val cw = (pr.right - 14 * u - left) / 7f
            for ((i, sc) in subs.withIndex()) {
                val r = RectF(left + (i % 7) * cw, gTop + (i / 7) * 38 * u, left + (i % 7) * cw + cw - 6 * u, gTop + (i / 7) * 38 * u + 32 * u)
                w.box(r, if (awCat == sc) Col.mix(Col.panel2, Defs.colour("Airwindows"), 0.5f) else Col.panel2, 6f)
                w.textPx(w.fit(sc, 13f * u, cw - 14 * u), r.left + 8 * u, r.centerY() + 4.5f * u, 13f * u, Col.text, bold = awCat == sc)
                w.ctl(r).tap = { awCat = sc }
            }
            gTop += ((subs.size + 6) / 7) * 38 * u + 8 * u
        }
        // one Output per patch; Touch only if the patch has none
        val defs = Defs.all.filter { d -> !((d.unique || d.key == "touch") && patch.nodes.any { it.type == d.index }) }
            .filter { if (pickCat == "All") it.cat != "Airwindows" else it.cat == pickCat }
            .filter { pickCat != "Airwindows" || Defs.awCategory(it) == awCat }
            .sortedWith(compareBy({ order.indexOf(it.cat) }, { if (it.cat == "Airwindows") "" else it.name }))
        val g = RectF(pr.left + 156 * u, gTop, pr.right - 14 * u, pr.bottom - 14 * u)
        val gap = 10 * u
        var cols = 5
        var rows = maxOf(1, (defs.size + cols - 1) / cols)
        var th = minOf(118 * u, (g.height() - gap * (rows - 1)) / rows)
        if (th < 76 * u) { cols = 6; rows = maxOf(1, (defs.size + cols - 1) / cols); th = minOf(118 * u, (g.height() - gap * (rows - 1)) / rows) }
        val tw = (g.width() - gap * (cols - 1)) / cols
        for ((i, d) in defs.withIndex()) {
            val col = i % cols; val row = i / cols
            val r = RectF(g.left + col * (tw + gap), g.top + row * (th + gap), g.left + col * (tw + gap) + tw, g.top + row * (th + gap) + th)
            val acc = Defs.colour(d.cat)
            w.box(r, Col.mix(Col.panel2, acc, 0.12f), 9f)
            w.fill.color = acc
            c.drawRoundRect(RectF(r.left, r.top, r.right, r.top + 6 * u), 3 * u, 3 * u, w.fill)
            w.textPx(w.fit(d.name, 15f * u, tw - 44 * u), r.left + 10 * u, r.top + 26 * u, 15f * u, Col.text, bold = true)
            val zr = RectF(r.right - 30 * u, r.top + 12 * u, r.right - 8 * u, r.top + 32 * u)
            w.box(zr, if (d.defaultVoice) Col.violet else Col.sky, 4f)
            w.textPx(if (d.defaultVoice) "V" else "G", zr.centerX(), zr.centerY() + 4.5f * u, 12f * u, Col.bg, Paint.Align.CENTER, true)
            val lines = if (th > 90 * u) 2 else 1
            val helpText = if (d.cat == "Airwindows") d.help.substringAfter(" · ") else d.help
            for ((k, line) in w.wrap(helpText, 11.5f * u, tw - 20 * u, lines).withIndex())
                w.textPx(line, r.left + 10 * u, r.top + (46 + k * 15) * u, 11.5f * u, Col.sub)
            w.textPx("in ${d.ins.size} · out ${d.outs.size}", r.left + 10 * u, r.bottom - 9 * u, 11f * u, Col.dim)
            val t = w.ctl(r)
            t.tap = { addModule(d) }
            t.long = { app.help(d) }
        }
    }

    private fun setZone(n: PNode, voice: Boolean) {
        n.voice = voice
        n.autoZone = false
        app.graphChanged(sendParamsOf = n)
        app.toast(if (voice) "${n.def.name}: one per voice" else "${n.def.name}: global (one for all voices)")
    }

    private fun moduleMenu(n: PNode) {
        val d = n.def
        val items = ArrayList<String>()
        val acts = ArrayList<() -> Unit>()
        items.add("Help"); acts.add { app.help(d) }
        if (d.canSwitchZone) { items.add(if (n.voice) "Make global (one for all voices)" else "Make per voice"); acts.add { setZone(n, !n.voice) } }
        if (!d.unique) {
            items.add("Duplicate"); acts.add {
                val m = patch.add(d.key, n.x + 30f, n.y + 30f, n.voice)
                n.v.copyInto(m.v)
                m.sampleFile = n.sampleFile; m.sampleName = n.sampleName
                app.graphChanged(sendParamsOf = m)
                app.sendSample(m)
            }
        }
        items.add("Colour…"); acts.add {
            app.pick("Colour for ${d.name} ${n.id}", Defs.palette.map { it.first }) { i -> n.color = Defs.palette[i].second; app.commit() }
        }
        items.add("Disconnect all"); acts.add { patch.cables.removeAll { it.src == n.id || it.dst == n.id }; app.graphChanged() }
        items.add("Reset knobs"); acts.add { for (p in d.params) app.setParam(n, p.index, p.def) }
        if (!d.unique) { items.add("Delete"); acts.add { patch.remove(n); app.graphChanged() } }
        app.pick("${d.name} ${n.id}", items) { acts[it]() }
    }

    private fun portMenu(pt: Triple<PNode, Boolean, Int>) {
        val (n, isOut, k) = pt
        val name = if (isOut) n.def.outs[k] else n.def.ins[k].name
        val cs = if (isOut) patch.cables.filter { it.src == n.id && it.so == k } else patch.cables.filter { it.dst == n.id && it.di == k }
        val items = ArrayList<String>()
        val acts = ArrayList<() -> Unit>()
        for (c in cs) {
            val other = patch.node(if (isOut) c.dst else c.src) ?: continue
            val on = if (isOut) other.def.ins[c.di].name else other.def.outs[c.so]
            items.add("Unplug ${if (isOut) "→" else "←"} ${other.def.name} $on")
            acts.add { patch.cables.remove(c); app.graphChanged() }
        }
        if (cs.size > 1) { items.add("Unplug all"); acts.add { patch.cables.removeAll(cs.toSet()); app.graphChanged() } }
        if (items.isEmpty()) { app.toast("$name is not patched"); return }
        app.pick("${n.def.name} $name", items) { acts[it]() }
    }
}
