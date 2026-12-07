package com.tinyworkshop.app

import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import kotlin.math.abs
import kotlin.math.roundToInt

/** The tape machine: transport and tape character on top, one lane per loop slot below. */
class TapePage(w: WorkshopView) : Page(w) {
    private val u get() = w.u
    private val ts get() = app.tapeSet

    // waveform cache per slot
    private val BINS = 360
    private val peaks = Array(T.SLOTS) { FloatArray(BINS * 2) }
    private val peakKey = arrayOfNulls<String>(T.SLOTS)
    private val peakTime = LongArray(T.SLOTS)
    private val chunk = FloatArray(32768)

    override fun draw() {
        val s = app.status
        val y = 62f
        val playing = s[St.PLAYING] > 0.5f
        w.button(w.rect(10f, y, 96f, 44f), if (playing) "■ Stop" else "▶ Play", playing, Col.moss, 15f) { Native.tapeCmd(if (playing) T.C_STOP else T.C_PLAY, 0) }
        w.button(w.rect(112f, y, 54f, 44f), "⏮", size = 17f) { Native.tapeCmd(T.C_RESTART, 0) }
        val tempo = ts.g[T.MODE] > 0.5f
        w.button(w.rect(172f, y, 130f, 44f), if (tempo) "Grid: tempo" else "Grid: free loop", tempo, Col.amber, 13.5f) {
            if (s[St.HAVE_LOOP] > 0.5f && !tempo) app.toast("Loops keep their length; new ones follow the tempo grid")
            ts.setG(T.MODE, if (tempo) 0f else 1f)
        }
        // tempo: drag sideways, tap for a list
        val bpmR = w.rect(308f, y, 120f, 44f)
        val shownBpm = if (tempo || s[St.HAVE_LOOP] < 0.5f) ts.g[T.BPM] else s[St.BPM]
        w.bar(bpmR, "%.1f bpm".format(shownBpm), ((ts.g[T.BPM] - 40f) / 200f).coerceIn(0f, 1f), false, Col.amber, 14f).also {
            it.lo = 40f; it.hi = 240f; it.sens = 600 * u
            it.get = { ts.g[T.BPM] }
            it.set = { v -> ts.setG(T.BPM, (v * 2).roundToInt() / 2f) }
            it.tap = { app.ask("Tempo (bpm)", "%.1f".format(ts.g[T.BPM])) { t -> t.toFloatOrNull()?.let { b -> ts.setG(T.BPM, b.coerceIn(30f, 300f)) } } }
        }
        val bars = ts.g[T.BARS].roundToInt()
        w.button(w.rect(434f, y, 96f, 44f), "$bars bar${if (bars == 1) "" else "s"}", size = 14f) {
            val opts = listOf(1, 2, 4, 8, 16)
            app.pick("Bars per loop (tempo grid)", opts.map { "$it" }) { i -> ts.setG(T.BARS, opts[i].toFloat()) }
        }
        val click = ts.g[T.CLICK] > 0.5f
        w.button(w.rect(536f, y, 80f, 44f), "Click", click, Col.sky, 14f) { ts.setG(T.CLICK, if (click) 0f else 1f) }
        val srcNames = listOf("Rec: synth", "Rec: input", "Rec: synth+in", "Rec: everything")
        w.button(w.rect(622f, y, 150f, 44f), srcNames[ts.g[T.SOURCE].toInt().coerceIn(0, 3)], size = 13.5f) {
            app.pick("What the tape records", listOf("Synth only", "Input only", "Synth + input", "Everything (resample: synth, input and the other loops)")) { i -> ts.setG(T.SOURCE, i.toFloat()) }
        }
        w.button(w.rect(778f, y, 110f, 44f), if (ts.inputOn) "Input on" else "Input off", ts.inputOn, Col.clay, 14f) { app.setInput(!ts.inputOn) }
        val mon = ts.g[T.MONITOR] > 0.5f
        w.button(w.rect(894f, y, 100f, 44f), "Monitor", mon, Col.clay, 14f) { ts.setG(T.MONITOR, if (mon) 0f else 1f) }
        val ip = s[St.IN_PEAK].coerceIn(0f, 1f)
        w.box(w.rect(1000f, y + 14f, 120f, 16f), Col.well, 4f)
        if (ts.inputOn) w.box(RectF(1000 * u, (y + 14) * u, (1000 + 120 * ip) * u, (y + 30) * u), if (ip > 0.95f) Col.clay else Col.moss, 4f)
        w.text("in", 1000 * u, (y + 44) * u, 11f, Col.dim)
        w.button(w.rect(1130f, y, 140f, 44f), "Clear all", accent = Col.clay, size = 14f) { app.confirm("Clear all eight loops?", "Clear") { app.tapeCmd(T.C_CLEARALL, 0) } }

        // tape character
        val y2 = 116f
        val knobs = listOf(T.WOW to "Wow", T.FLUTTER to "Flutter", T.SAT to "Saturation", T.AGE to "Age", T.VOLUME to "Tape level", T.DUBFB to "Dub keeps", T.INGAIN to "Input gain")
        for ((i, k) in knobs.withIndex()) {
            val (p, name) = k
            val maxV = if (p == T.INGAIN) 4f else 1f
            val v = ts.g[p] / maxV
            val txt = if (p == T.INGAIN) "%.2fx".format(ts.g[p]) else "${(ts.g[p] * 100).roundToInt()}%"
            w.knobPx((40f + i * 92f) * u, (y2 + 26f) * u, 19f * u, name, txt, v, false, if (p >= T.VOLUME) Col.moss else Col.amber, 11.5f * u).also {
                it.get = { ts.g[p] / maxV }; it.set = { nv -> ts.setG(p, nv * maxV) }
                it.dbl = { ts.setG(p, TapeSettings().g[p]) }
            }
        }
        // count-in and where new takes start
        val ci = ts.g[T.COUNTIN] > 0.5f
        w.button(w.rect(668f, y2, 178f, 36f), if (ci) "Count-in: 1 bar" else "Count-in: off", ci, Col.clay, 13.5f) { ts.setG(T.COUNTIN, if (ci) 0f else 1f) }
        val qn = listOf("Start: right away", "Start: next beat", "Start: next bar", "Start: next loop")
        w.button(w.rect(668f, y2 + 42f, 178f, 36f), qn[ts.g[T.QUANT].toInt().coerceIn(0, 3)], ts.g[T.QUANT] > 0.5f, Col.amber, 13.5f) {
            app.pick("When a new take starts while the tape is playing",
                listOf("Right away (still lands on the loop grid)", "On the next beat", "On the next bar", "At the top of the next loop")) { i -> ts.setG(T.QUANT, i.toFloat()) }
        }
        val info = w.rect(856f, y2, 414f, 78f)
        w.box(info, Col.panel, 8f)
        val have = s[St.HAVE_LOOP] > 0.5f
        val count = s[St.COUNT_BEATS].toInt()
        val line1 = when {
            count > 0 -> "Count-in: $count…"
            s[St.DEFINING] > 0.5f && ci -> "First loop: tap REC near the end, it finishes on the bar"
            s[St.DEFINING] > 0.5f -> "Recording the first loop… tap REC again to set the length"
            have -> "Loop %.2f s · %.1f bpm · beat %d".format(s[St.LOOP_SEC], s[St.BPM], (s[St.BEAT].toInt() % 4) + 1)
            tempo -> "Tempo grid: $bars bar${if (bars == 1) "" else "s"} at %.1f bpm".format(ts.g[T.BPM])
            ci -> "Free loop: count-in at %.0f bpm, length rounds to bars".format(ts.g[T.BPM])
            else -> "Free loop: the first take sets the length and tempo"
        }
        w.textPx(w.fit(line1, 14f * u, info.width() - 24 * u), info.left + 12 * u, info.top + 26 * u, 14f * u, Col.text)
        w.textPx(w.fit("REC records one loop and stops. DUB layers on top. Hold a lane's number for undo, copy, export…", 11.5f * u, info.width() - 24 * u),
            info.left + 12 * u, info.top + 50 * u, 11.5f * u, Col.sub)
        if (have) {
            w.fill.color = Col.alpha(Col.amber, 0xA0)
            w.canvas.drawRect(info.left + 12 * u, info.bottom - 12 * u, info.left + 12 * u + (info.width() - 24 * u) * s[St.LOOP_PHASE], info.bottom - 8 * u, w.fill)
        }

        // lanes
        val top = 204f
        val lh = (792f - top) / T.SLOTS
        if (editSlot >= 0) drawEditor(top)
        else for (k in 0 until T.SLOTS) lane(k, top + k * lh, lh - 4f)
    }

    private fun lane(k: Int, y: Float, h: Float) {
        val s = app.status
        val b = St.SLOT0 + k * St.SLOT_N
        val state = s[b + St.S_STATE].toInt()
        val sp = ts.slot[k]
        w.box(w.rect(10f, y, 1260f, h), Col.panel, 8f)
        w.play.tapePad(w.rect(14f, y + 4f, 52f, h - 8f), k, 15f)
        val bh = (h - 12f) / 2f
        val r1 = y + 4f; val r2 = y + 8f + bh
        // row 1: rec / dub / mute
        w.button(w.rect(72f, r1, 64f, bh), if (state == T.ARMED) "wait…" else "REC", state == T.REC || state == T.ARMED, Col.clay, 12.5f) { app.tapeCmd(T.C_REC, k) }
        w.button(w.rect(140f, r1, 64f, bh), "DUB", state == T.DUB, Col.amber, 12.5f) {
            if (state == T.EMPTY) app.toast("Record something first") else app.tapeCmd(T.C_DUB, k)
        }
        val muted = sp[T.MUTE] > 0.5f
        w.button(w.rect(208f, r1, 64f, bh), "MUTE", muted, Col.dim, 12.5f) { ts.setS(k, T.MUTE, if (muted) 0f else 1f) }
        // row 2: reverse / speed / length
        val rev = sp[T.REV] > 0.5f
        w.button(w.rect(72f, r2, 64f, bh), "REV", rev, Col.sky, 12.5f) { ts.setS(k, T.REV, if (rev) 0f else 1f) }
        val speeds = listOf("½×", "1×", "2×")
        val spd = sp[T.SPEED].toInt().coerceIn(0, 2)
        w.button(w.rect(140f, r2, 64f, bh), speeds[spd], spd != 1, Col.sky, 12.5f) { ts.setS(k, T.SPEED, ((spd + 1) % 3).toFloat()) }
        val mults = listOf("¼", "½", "1", "2", "4")
        val m = sp[T.MULT].toInt().coerceIn(0, 4)
        w.button(w.rect(208f, r2, 64f, bh), "len ${mults[m]}", m != 2, Col.violet, 12f) {
            app.pick("Length of the next recording in this slot (× the loop)", listOf("¼ loop", "½ loop", "1 loop", "2 loops", "4 loops")) { i -> ts.setS(k, T.MULT, i.toFloat()) }
        }

        // waveform
        val wr = w.rect(280f, y + 4f, 790f, h - 8f)
        w.box(wr, Col.well, 6f)
        val len = s[b + St.S_LEN].toInt()
        if (state == T.ARMED) {
            val count = s[St.COUNT_BEATS].toInt()
            w.text(if (count > 0) "count-in… $count" else "starts on the next ${listOf("beat", "beat", "bar", "loop")[ts.g[T.QUANT].toInt().coerceIn(0, 3)]} (tap REC to cancel)",
                wr.left + 12 * u, wr.centerY() + 5 * u, 14f, Col.amber)
        } else if (state == T.REC) {
            val prog = s[b + St.S_PHASE]
            w.fill.color = Col.alpha(Col.clay, 0x50)
            if (s[b + St.S_DEFINING] > 0.5f) {
                w.text("● recording %.1f s".format(s[b + St.S_RECSEC]), wr.left + 12 * u, wr.centerY() + 5 * u, 14f, Col.clay)
            } else {
                w.canvas.drawRect(wr.left, wr.top, wr.left + wr.width() * prog, wr.bottom, w.fill)
                w.text("● recording", wr.left + 12 * u, wr.centerY() + 5 * u, 14f, Col.clay)
            }
            updatePeaks(k, state, len, force = false)
            drawPeaks(k, wr, 0f, 1f, Col.alpha(Col.clay, 0xC0))
        } else if (state != T.EMPTY && len > 0) {
            updatePeaks(k, state, len, force = false)
            val st0 = sp[T.START]; val en = sp[T.END]
            // outside the region is dimmed
            drawPeaks(k, wr, 0f, 1f, if (muted) Col.dim else if (state == T.DUB) Col.amber else Col.moss)
            w.fill.color = Col.alpha(Col.bg, 0xB0)
            w.canvas.drawRect(wr.left, wr.top, wr.left + wr.width() * st0, wr.bottom, w.fill)
            w.canvas.drawRect(wr.left + wr.width() * en, wr.top, wr.right, wr.bottom, w.fill)
            // playhead
            val ph = s[b + St.S_PHASE]
            val f = if (rev) en - ph * (en - st0) else st0 + ph * (en - st0)
            val px = wr.left + wr.width() * f
            w.stroke.color = Col.text; w.stroke.strokeWidth = 2 * u
            w.canvas.drawLine(px, wr.top + 2 * u, px, wr.bottom - 2 * u, w.stroke)
            // region handles
            handle(wr, k, T.START, st0)
            handle(wr, k, T.END, en)
            // drag the middle to slide the loop in time (nudge)
            val mid = RectF(wr.left + wr.width() * st0 + 22 * u, wr.top, wr.left + wr.width() * en - 22 * u, wr.bottom)
            if (mid.width() > 10 * u) w.ctl(mid).also {
                it.horizontal = true; it.sens = wr.width(); it.lo = -1f; it.hi = 1f; it.wrap = true
                it.get = { ts.slot[k][T.NUDGE] }
                it.set = { v -> ts.setS(k, T.NUDGE, v) }
                it.dbl = { ts.setS(k, T.NUDGE, 0f) }
                it.long = { app.slotMenu(k) }
            }
            val secs = len / Native.sampleRate().toFloat()
            var info = "%.2f s".format(secs)
            if (sp[T.NUDGE] != 0f) info += " · nudged"
            if (sp[T.MAIN] < 0.5f) info += " · patch only"
            w.text(info, wr.right - 8 * u, wr.top + 15 * u, 11.5f, Col.sub, Paint.Align.RIGHT)
        } else {
            w.text(if (s[St.DEFINING] > 0.5f) "waiting for the first loop" else "empty", wr.left + 12 * u, wr.centerY() + 5 * u, 13f, Col.dim)
        }
        val lvl = s[b + St.S_LEVEL].coerceIn(0f, 1f)
        w.fill.color = Col.moss
        w.canvas.drawRect(wr.right - 4 * u, wr.bottom - (wr.height() - 4 * u) * lvl, wr.right - 1 * u, wr.bottom - 2 * u, w.fill)

        // volume and pan
        w.bar(w.rect(1076f, r1, 140f, bh), "Vol ${(sp[T.VOL] * 100).roundToInt()}%", sp[T.VOL] / 1.5f, false, Col.moss).also {
            it.get = { ts.slot[k][T.VOL] }; it.lo = 0f; it.hi = 1.5f; it.sens = 200 * u
            it.set = { v -> ts.setS(k, T.VOL, v) }; it.dbl = { ts.setS(k, T.VOL, 0.8f) }
        }
        val pan = sp[T.PAN]
        val pl = when { abs(pan - 0.5f) < 0.01f -> "Pan C"; pan < 0.5f -> "Pan L${((0.5f - pan) * 200).roundToInt()}"; else -> "Pan R${((pan - 0.5f) * 200).roundToInt()}" }
        w.bar(w.rect(1076f, r2, 140f, bh), pl, pan, true, Col.sky).also {
            it.get = { ts.slot[k][T.PAN] }; it.set = { v -> ts.setS(k, T.PAN, v) }; it.dbl = { ts.setS(k, T.PAN, 0.5f) }
        }
        val hh = (h - 12f) / 2f
        w.button(w.rect(1222f, y + 4f, 44f, hh), "✎", state == T.PLAY, Col.amber, 15f) {
            if (state == T.PLAY) openEditor(k) else app.toast("Record a loop first")
        }
        w.button(w.rect(1222f, y + 8f + hh, 44f, hh), "⋯", size = 17f) { app.slotMenu(k) }
    }

    private fun handle(wr: RectF, k: Int, p: Int, v: Float) {
        val x = wr.left + wr.width() * v
        w.fill.color = Col.amber
        w.canvas.drawRect(x - 2 * u, wr.top, x + 2 * u, wr.bottom, w.fill)
        val tri = if (p == T.START) RectF(x, wr.top, x + 10 * u, wr.top + 10 * u) else RectF(x - 10 * u, wr.top, x, wr.top + 10 * u)
        w.canvas.drawRect(tri, w.fill)
        w.ctl(RectF(x - 18 * u, wr.top, x + 18 * u, wr.bottom)).also {
            it.horizontal = true; it.sens = wr.width()
            it.get = { ts.slot[k][p] }
            it.set = { nv ->
                val o = ts.slot[k]
                if (p == T.START) ts.setS(k, T.START, nv.coerceIn(0f, o[T.END] - 0.01f))
                else ts.setS(k, T.END, nv.coerceIn(o[T.START] + 0.01f, 1f))
            }
            it.dbl = { ts.setS(k, p, if (p == T.START) 0f else 1f) }
        }
    }

    // ------------------------------------------------------------------ waveforms
    fun invalidatePeaks(k: Int) { peakKey[k] = null }

    private fun updatePeaks(k: Int, state: Int, len: Int, force: Boolean) {
        val key = "$state:$len:${app.slotVersion[k]}"
        val now = SystemClock.uptimeMillis()
        val busy = state == T.REC || state == T.DUB
        if (!force && key == peakKey[k] && !(busy && now - peakTime[k] > 500)) return
        peakKey[k] = key
        peakTime[k] = now
        val pk = peaks[k]
        pk.fill(0f)
        val n = if (state == T.REC) Native.tapeCapacity().coerceAtMost(maxOf(len, 1)) else len
        if (n <= 0) return
        for (ch in 0..1) {
            var pos = 0
            while (pos < n) {
                val got = Native.tapeRead(k, ch, pos, minOf(chunk.size, n - pos), chunk)
                if (got <= 0) break
                for (i in 0 until got) {
                    val bin = ((pos + i).toLong() * BINS / n).toInt().coerceIn(0, BINS - 1)
                    val v = chunk[i]
                    if (v > pk[bin * 2]) pk[bin * 2] = v
                    if (-v > pk[bin * 2 + 1]) pk[bin * 2 + 1] = -v
                }
                pos += got
            }
        }
    }

    private fun drawPeaks(k: Int, r: RectF, from: Float, to: Float, col: Int) {
        val pk = peaks[k]
        var mx = 0.05f
        for (v in pk) if (v > mx) mx = v
        val sc = (r.height() / 2 - 3 * u) / mx
        val cy = r.centerY()
        w.fill.color = col
        val bw = r.width() / BINS
        for (i in 0 until BINS) {
            val f = i / BINS.toFloat()
            if (f < from || f > to) continue
            val x = r.left + i * bw
            w.canvas.drawRect(x, cy - pk[i * 2] * sc, x + bw * 0.8f + 0.5f, cy + pk[i * 2 + 1] * sc + 1f, w.fill)
        }
    }

    // ================================================================== loop editor
    // Edits the recorded audio of one loop in place; the loop length never changes.
    var editSlot = -1
        private set
    private var edL = FloatArray(0)
    private var edR = FloatArray(0)
    private var selA = 0
    private var selB = 0
    private var gridIdx = 3
    private val gridDivs = listOf(0, 4, 8, 16, 32, 64)          // grid cells per loop (0 = off)
    private val history = ArrayList<Pair<FloatArray, FloatArray>>()
    private var clipL: FloatArray? = null
    private var clipR: FloatArray? = null
    private val EB = 1200
    private val edPeaks = FloatArray(EB * 2)
    private val waveR = RectF()
    private var dragPid = -1
    private var dragFrom = 0f
    private var dragMoved = false

    fun openEditor(k: Int) {
        val st = app.status[St.SLOT0 + k * St.SLOT_N].toInt()
        if (st != T.PLAY) { app.toast("Stop recording or overdubbing first"); return }
        val (l, r) = app.readSlot(k) ?: return
        edL = l; edR = r
        editSlot = k
        selA = 0; selB = 0
        history.clear()
        computeEdPeaks()
        w.invalidate()
    }

    fun closeEditor() { editSlot = -1; history.clear(); edL = FloatArray(0); edR = FloatArray(0); w.invalidate() }

    override fun leave() { if (editSlot >= 0) closeEditor() }

    private fun computeEdPeaks() {
        edPeaks.fill(0f)
        val n = edL.size
        if (n == 0) return
        for (i in 0 until n) {
            val b = (i.toLong() * EB / n).toInt()
            val v = (edL[i] + edR[i]) * 0.5f
            if (v > edPeaks[b * 2]) edPeaks[b * 2] = v
            if (-v > edPeaks[b * 2 + 1]) edPeaks[b * 2 + 1] = -v
        }
    }

    private fun gridFrames(): Int { val d = gridDivs[gridIdx]; return if (d == 0) 0 else maxOf(1, edL.size / d) }
    private fun snap(f: Int, up: Boolean): Int {
        val g = gridFrames()
        if (g <= 0) return f.coerceIn(0, edL.size)
        val c = if (up) ((f + g - 1) / g) * g else (f / g) * g
        return c.coerceIn(0, edL.size)
    }
    private fun frameAt(x: Float) = (((x - waveR.left) / waveR.width()).coerceIn(0f, 1f) * edL.size).toInt()
    private val hasSel get() = selB > selA

    private fun drawEditor(top: Float) {
        val k = editSlot
        val s = app.status
        if (s[St.SLOT0 + k * St.SLOT_N].toInt() != T.PLAY) { closeEditor(); return }
        val pr = w.rect(10f, top, 1260f, 792f - top)
        w.box(pr, Col.panel, 10f)
        val n = edL.size
        val secs = n / Native.sampleRate().toFloat()
        w.text("Edit loop ${k + 1}  ·  %.2f s".format(secs), pr.left + 16 * u, pr.top + 28 * u, 16f, Col.text, bold = true)
        val selTxt = if (hasSel) "selected %.3f – %.3f s".format(selA / Native.sampleRate().toFloat(), selB / Native.sampleRate().toFloat())
            else "drag across the waveform to select · tap selects one grid cell"
        w.text(selTxt, pr.left + 300 * u, pr.top + 28 * u, 13f, if (hasSel) Col.amber else Col.sub)
        w.button(w.rect(1150f, top + 8f, 110f, 34f), "Done", true, Col.moss, 14f) { closeEditor() }

        // waveform
        waveR.set(pr.left + 14 * u, pr.top + 46 * u, pr.right - 14 * u, pr.top + 300 * u)
        w.box(waveR, Col.well, 6f)
        val g = gridDivs[gridIdx]
        if (g > 0) {
            for (i in 1 until g) {
                val x = waveR.left + waveR.width() * i / g
                w.fill.color = if (i % 4 == 0) Col.panel3 else Col.panel2
                w.canvas.drawRect(x - 0.5f * u, waveR.top, x + 0.5f * u, waveR.bottom, w.fill)
            }
        }
        if (hasSel) {
            w.fill.color = Col.alpha(Col.amber, 0x40)
            w.canvas.drawRect(waveR.left + waveR.width() * selA / n, waveR.top, waveR.left + waveR.width() * selB / n, waveR.bottom, w.fill)
        }
        var mx = 0.05f
        for (v in edPeaks) if (v > mx) mx = v
        val sc = (waveR.height() / 2 - 4 * u) / mx
        val bw = waveR.width() / EB
        w.fill.color = Col.moss
        for (i in 0 until EB) {
            val x = waveR.left + i * bw
            w.canvas.drawRect(x, waveR.centerY() - edPeaks[i * 2] * sc, x + bw + 0.3f, waveR.centerY() + edPeaks[i * 2 + 1] * sc + 1f, w.fill)
        }
        // playhead (where in the recorded audio the loop is playing now)
        val sp = ts.slot[k]
        val ph = s[St.SLOT0 + k * St.SLOT_N + St.S_PHASE]
        val f = if (sp[T.REV] > 0.5f) sp[T.END] - ph * (sp[T.END] - sp[T.START]) else sp[T.START] + ph * (sp[T.END] - sp[T.START])
        w.stroke.color = Col.text; w.stroke.strokeWidth = 2 * u
        val px = waveR.left + waveR.width() * f
        w.canvas.drawLine(px, waveR.top, px, waveR.bottom, w.stroke)

        // tools
        val y1 = pr.top + 316f * u
        val bw2 = 112f; val gap = 8f
        fun tool(i: Int, row: Int, label: String, needSel: Boolean = true, accent: Int = Col.amber, act: () -> Unit) {
            val r = RectF((pr.left / u + 14f + i * (bw2 + gap)) * u, y1 + row * 52f * u, (pr.left / u + 14f + i * (bw2 + gap) + bw2) * u, y1 + (row * 52f + 44f) * u)
            w.button(r, label, false, accent, 13.5f) {
                if (needSel && !hasSel) app.toast("Select part of the loop first") else act()
            }
            if (needSel && !hasSel) { w.fill.color = Col.alpha(Col.bg, 0x80); w.canvas.drawRoundRect(r, 7 * u, 7 * u, w.fill) }
        }
        tool(0, 0, "Silence") { edit { a, b -> for (i in a until b) { edL[i] = 0f; edR[i] = 0f } } }
        tool(1, 0, "Fade in") { edit { a, b -> val len = (b - a).toFloat(); for (i in a until b) { val g2 = (i - a) / len; edL[i] *= g2; edR[i] *= g2 } } }
        tool(2, 0, "Fade out") { edit { a, b -> val len = (b - a).toFloat(); for (i in a until b) { val g2 = 1f - (i - a) / len; edL[i] *= g2; edR[i] *= g2 } } }
        tool(3, 0, "Reverse") { edit { a, b -> edL.reverse(a, b); edR.reverse(a, b) } }
        tool(4, 0, "−3 dB") { edit { a, b -> for (i in a until b) { edL[i] *= 0.708f; edR[i] *= 0.708f } } }
        tool(5, 0, "+3 dB") { edit { a, b -> for (i in a until b) { edL[i] *= 1.413f; edR[i] *= 1.413f } } }
        tool(6, 0, "Normalize") {
            edit { a, b ->
                var pk = 1e-6f
                for (i in a until b) pk = maxOf(pk, abs(edL[i]), abs(edR[i]))
                val g2 = 0.9f / pk
                for (i in a until b) { edL[i] *= g2; edR[i] *= g2 }
            }
        }
        tool(7, 0, "Stutter") {
            // repeat the first grid cell (or first 1/8 of the selection) across the selection
            edit { a, b ->
                val unit = maxOf(64, if (gridFrames() > 0) minOf(gridFrames(), b - a) else (b - a) / 8)
                for (i in a + unit until b) { edL[i] = edL[a + (i - a) % unit]; edR[i] = edR[a + (i - a) % unit] }
            }
        }
        tool(0, 1, "Copy") {
            clipL = edL.copyOfRange(selA, selB); clipR = edR.copyOfRange(selA, selB)
            app.toast("Copied %.3f s".format((selB - selA) / Native.sampleRate().toFloat()))
        }
        tool(1, 1, "Paste") {
            val cl = clipL; val cr = clipR
            if (cl == null || cr == null) app.toast("Copy something first")
            else edit(declick = true, range = selA to minOf(edL.size, selA + cl.size)) { a, b -> for (i in a until b) { edL[i] = cl[i - a]; edR[i] = cr!![i - a] } }
        }
        tool(2, 1, "Fill") {
            // repeat the copied part across the whole selection
            val cl = clipL; val cr = clipR
            if (cl == null || cr == null || cl.isEmpty()) app.toast("Copy something first")
            else edit { a, b -> for (i in a until b) { edL[i] = cl[(i - a) % cl.size]; edR[i] = cr!![(i - a) % cl.size] } }
        }
        tool(3, 1, "Select all", needSel = false, accent = Col.sky) { selA = 0; selB = edL.size }
        tool(4, 1, "Clear sel.", needSel = false, accent = Col.sky) { selA = 0; selB = 0 }
        val gl = if (gridDivs[gridIdx] == 0) "Grid: off" else "Grid: ${gridDivs[gridIdx]}"
        tool(5, 1, gl, needSel = false, accent = Col.sky) { gridIdx = (gridIdx + 1) % gridDivs.size }
        tool(6, 1, if (history.isEmpty()) "Undo" else "Undo (${history.size})", needSel = false, accent = Col.clay) { undoEdit() }
        w.text("Edits replace the loop's audio right away; its length stays the same. Grid = cells per loop.",
            pr.left + 14 * u, y1 + 124 * u, 12f, Col.dim)
    }

    /** apply an edit to the selection (or a given range), keep undo, and send the audio to the tape */
    private fun edit(declick: Boolean = true, range: Pair<Int, Int>? = null, op: (Int, Int) -> Unit) {
        val (a, b) = range ?: (selA to selB)
        if (b <= a) return
        history.add(edL.copyOf() to edR.copyOf())
        if (history.size > 4) history.removeAt(0)
        op(a, b)
        if (declick) {
            // 2 ms crossfade back into the untouched audio at both edges
            val old = history.last()
            val ramp = minOf((b - a) / 4, (0.002f * Native.sampleRate()).toInt())
            for (j in 0 until ramp) {
                val t = j / ramp.toFloat()
                val i1 = a + j; val i2 = b - 1 - j
                edL[i1] = old.first[i1] * (1 - t) + edL[i1] * t; edR[i1] = old.second[i1] * (1 - t) + edR[i1] * t
                edL[i2] = old.first[i2] * (1 - t) + edL[i2] * t; edR[i2] = old.second[i2] * (1 - t) + edR[i2] * t
            }
        }
        commitEdit()
    }

    private fun commitEdit() {
        Native.tapeFill(editSlot, edL, edR, edL.size, -1f)
        app.slotVersion[editSlot]++
        computeEdPeaks()
        w.invalidate()
    }

    private fun undoEdit() {
        if (history.isEmpty()) { app.toast("Nothing to undo"); return }
        val (l, r) = history.removeAt(history.size - 1)
        edL = l; edR = r
        commitEdit()
    }

    // selection by dragging on the waveform
    override fun down(pid: Int, x: Float, y: Float, z: Float): Boolean {
        if (editSlot < 0 || !waveR.contains(x, y) || dragPid >= 0) return false
        dragPid = pid; dragFrom = x; dragMoved = false
        return true
    }

    override fun move(pid: Int, x: Float, y: Float, z: Float) {
        if (pid != dragPid) return
        if (!dragMoved && abs(x - dragFrom) < 8 * u) return
        dragMoved = true
        val f0 = frameAt(dragFrom); val f1 = frameAt(x)
        selA = snap(minOf(f0, f1), false); selB = snap(maxOf(f0, f1), true)
    }

    override fun up(pid: Int, x: Float, y: Float) {
        if (pid != dragPid) return
        dragPid = -1
        if (!dragMoved && x >= 0) {
            // a tap selects the grid cell under the finger (1/16 of the loop when the grid is off)
            val g = if (gridFrames() > 0) gridFrames() else maxOf(1, edL.size / 16)
            val f = frameAt(x)
            selA = (f / g) * g; selB = minOf(edL.size, selA + g)
        }
    }

    override fun cancel() { dragPid = -1 }
}
