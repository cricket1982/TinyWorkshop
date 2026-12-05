package com.tinyworkshop.app

import kotlin.math.ln

/** Factory patches, built in code so they always match the current modules. */
object Factory {
    private class B(name: String) {
        val p = Patch(name)
        fun add(key: String, x: Float, y: Float, voice: Boolean? = null) = p.add(key, x, y, voice)
        fun set(n: PNode, param: String, v: Float) {
            val i = n.def.params.indexOfFirst { it.name == param }
            require(i >= 0) { "${n.def.key} has no $param" }
            n.v[i] = v
        }
        fun wire(s: PNode, out: String, d: PNode, input: String) {
            val so = s.def.outs.indexOf(out)
            val di = d.def.ins.indexOfFirst { it.name == input }
            require(so >= 0 && di >= 0) { "bad cable ${s.def.key}.$out -> ${d.def.key}.$input" }
            p.connect(s.id, so, d.id, di)
        }
        /** set the attenuverter of an input, -1..1 */
        fun depth(d: PNode, input: String, amt: Float) {
            val k = d.def.ins.indexOfFirst { it.name == input }
            d.v[d.def.attOfInput[k]] = amt * 0.5f + 0.5f
        }
        fun quick(n: PNode, vararg params: String) { for (q in params) p.quick.add(Quick(n.id, n.def.params.indexOfFirst { it.name == q })) }
    }

    /** knob position for a real value on an exponential range */
    private fun ex(x: Float, lo: Float, hi: Float) = (ln(x / lo) / ln(hi / lo)).coerceIn(0f, 1f)
    private fun st(semis: Float, range: Float = 24f) = 0.5f + semis / (2 * range)
    private val ENV_A = 0.0005f to 10f
    private val ENV_D = 0.001f to 10f
    private val ENV_R = 0.001f to 20f
    private fun a(s: Float) = ex(s, ENV_A.first, ENV_A.second)
    private fun d(s: Float) = ex(s, ENV_D.first, ENV_D.second)
    private fun r(s: Float) = ex(s, ENV_R.first, ENV_R.second)
    private fun fn(s: Float) = ex(s, 1e-4f, 30f)
    private fun hz(f: Float) = ex(f, 20f, 20000f)

    private fun make(name: String, f: B.() -> Unit): Patch = B(name).apply(f).p

    val all: List<Patch> by lazy {
        listOf(
            make("Saw Voice") {
                val t = add("touch", 30f, 140f)
                val o = add("vco", 260f, 60f)
                val f = add("vcf", 520f, 60f)
                val e = add("env", 780f, 60f)
                val pn = add("pan", 1080f, 60f)
                val rv = add("reverb", 1080f, 330f)
                val out = add("output", 1360f, 330f)
                wire(o, "Saw", f, "In"); wire(t, "Y", f, "Cutoff"); depth(f, "Cutoff", 0.45f)
                wire(t, "X", o, "PW")
                wire(f, "LP", e, "Audio"); wire(e, "VCA", pn, "In")
                wire(pn, "L", rv, "L"); wire(pn, "R", rv, "R"); wire(rv, "L", out, "L"); wire(rv, "R", out, "R")
                set(f, "Cutoff", hz(700f)); set(f, "Res", 0.35f); set(f, "Key trk", 0.6f)
                set(e, "Attack", a(0.004f)); set(e, "Release", r(0.6f))
                quick(f, "Cutoff", "Res"); quick(e, "Attack", "Release"); quick(rv, "Mix")
            },
            make("Terra Pluck") {
                val t = add("touch", 30f, 140f)
                val c = add("core", 260f, 60f)
                val g = add("lpg", 560f, 60f)
                val pn = add("pan", 820f, 60f)
                val dl = add("delay", 1080f, 60f)
                val rv = add("reverb", 1080f, 360f)
                val out = add("output", 1360f, 360f)
                set(c, "Type", 3f); set(c, "Timbre", 0.55f); set(c, "Colour", 0.3f); set(c, "Shape", 0.6f)
                wire(t, "Y", c, "Timbre"); depth(c, "Timbre", 0.6f)
                wire(t, "Press", c, "Colour"); depth(c, "Colour", 0.5f)
                wire(c, "Out", g, "In"); wire(g, "Out", pn, "In")
                set(g, "Response", 0.55f)
                wire(pn, "L", dl, "L"); wire(pn, "R", dl, "R"); wire(dl, "L", rv, "L"); wire(dl, "R", rv, "R")
                wire(rv, "L", out, "L"); wire(rv, "R", out, "R")
                set(dl, "Sync", 3f); set(dl, "Mix", 0.3f); set(rv, "Mix", 0.35f); set(rv, "Size", 0.75f)
                quick(c, "Timbre", "Shape"); quick(g, "Response"); quick(dl, "Feedback", "Mix"); quick(rv, "Mix")
            },
            make("Audio Rate Bloom") {
                val t = add("touch", 30f, 140f)
                val fg = add("func", 260f, 40f)
                val c = add("core", 560f, 40f)
                val e = add("env", 860f, 40f)
                val dl = add("delay", 1160f, 40f)
                val out = add("output", 1440f, 40f)
                set(fg, "Loop", 2f); set(fg, "Key trk", 1f); set(fg, "Rise", fn(0.0019f)); set(fg, "Fall", fn(0.0019f))
                set(c, "Type", 1f); set(c, "Timbre", 0.05f)
                wire(fg, "Out", c, "Timbre"); depth(c, "Timbre", 0.8f)
                wire(t, "X", fg, "Rise"); depth(fg, "Rise", 0.35f)
                wire(t, "Press", c, "Colour"); depth(c, "Colour", 0.45f)
                wire(t, "Y", c, "Shape"); depth(c, "Shape", 0.7f)
                wire(c, "Out", e, "Audio"); wire(e, "VCA", dl, "L"); wire(dl, "L", out, "L"); wire(dl, "R", out, "R")
                set(e, "Attack", a(0.01f)); set(e, "Release", r(1.5f)); set(dl, "Mix", 0.25f)
                quick(fg, "Rise", "Fall"); quick(c, "Timbre", "Colour"); quick(e, "Release")
            },
            make("Finger Arp") {
                val t = add("touch", 30f, 160f)
                val sq = add("seq", 260f, 40f, voice = true)
                val o = add("vco", 600f, 40f)
                val f = add("vcf", 860f, 40f)
                val e = add("env", 860f, 330f)
                val pn = add("pan", 1140f, 330f)
                val dl = add("delay", 1140f, 40f)
                val out = add("output", 1420f, 40f)
                val steps = listOf(0f, 7f, 12f, 3f, 10f, 7f, 15f, 12f)
                for (i in 0 until 8) set(sq, "Step ${i + 1}", st(steps[i]))
                set(sq, "Rate", 0f); set(sq, "Length", 0.4f)
                wire(sq, "Pitch", o, "V/Oct"); wire(sq, "Gate", e, "Gate")
                wire(o, "Saw", f, "In"); wire(f, "LP", e, "Audio"); wire(e, "VCA", pn, "In")
                wire(t, "Y", f, "Cutoff"); depth(f, "Cutoff", 0.5f)
                set(f, "Cutoff", hz(900f)); set(f, "Res", 0.4f)
                set(e, "Attack", a(0.002f)); set(e, "Decay", d(0.18f)); set(e, "Sustain", 0.2f); set(e, "Release", r(0.15f))
                wire(pn, "L", dl, "L"); wire(pn, "R", dl, "R"); wire(dl, "L", out, "L"); wire(dl, "R", out, "R")
                set(dl, "Sync", 3f); set(dl, "Mix", 0.3f)
                quick(sq, "Rate", "Length"); quick(f, "Cutoff", "Res"); quick(dl, "Mix")
            },
            make("Input Resonator") {
                // the audio input rings a comb filter tuned by each finger
                val t = add("touch", 30f, 160f)
                val inp = add("audioin", 30f, 420f)
                val cm = add("comb", 300f, 60f)
                val e = add("env", 580f, 60f)
                val pn = add("pan", 880f, 60f)
                val rv = add("reverb", 1140f, 60f)
                val out = add("output", 1420f, 60f)
                wire(inp, "L", cm, "In"); wire(cm, "Out", e, "Audio"); wire(e, "VCA", pn, "In")
                wire(t, "Y", cm, "Fb"); depth(cm, "Fb", 0.3f)
                set(cm, "Mix", 1f); set(cm, "Feedback", 0.95f); set(cm, "Damp", 0.2f)
                set(e, "Attack", a(0.02f)); set(e, "Release", r(1.2f))
                wire(pn, "L", rv, "L"); wire(pn, "R", rv, "R"); wire(rv, "L", out, "L"); wire(rv, "R", out, "R")
                set(rv, "Mix", 0.35f)
                quick(cm, "Feedback", "Damp"); quick(inp, "Gain"); quick(rv, "Mix")
            },
            make("Drums + Bass") {
                // a drum machine on the tape's tempo, with a plucky bass voice to play on top
                val sq = add("drumseq", 40f, 40f)
                val k = add("drum", 560f, 30f); val sn = add("drum", 560f, 250f); val hh = add("drum", 560f, 470f); val cl = add("drum", 560f, 690f)
                val mx = add("mix", 880f, 250f, voice = false)
                val mx2 = add("mix", 1160f, 120f, voice = false)
                val rv = add("reverb", 1160f, 480f)
                val out = add("output", 1440f, 250f)
                add("touch", 40f, 560f)
                val o = add("vco", 260f, 640f)
                val f = add("lpg", 880f, 640f)
                set(sn, "Type", 1f); set(hh, "Type", 2f); set(cl, "Type", 4f)
                set(k, "Decay", 0.45f); set(hh, "Level", 0.6f); set(cl, "Level", 0.6f)
                set(sq, "A", 0x1111.toFloat()); set(sq, "B", 0x1010.toFloat()); set(sq, "C", 0x5555.toFloat()); set(sq, "D", 0x8080.toFloat())
                set(sq, "Acc", 0x0101.toFloat()); set(sq, "Swing", 0.25f); set(sq, "Prob C", 0.85f)
                wire(sq, "A", k, "Trig"); wire(sq, "B", sn, "Trig"); wire(sq, "C", hh, "Trig"); wire(sq, "D", cl, "Trig")
                for (d in listOf(k, sn, hh, cl)) wire(sq, "Acc", d, "Accent")
                wire(k, "Out", mx, "In 1"); wire(sn, "Out", mx, "In 2"); wire(hh, "Out", mx, "In 3"); wire(cl, "Out", mx, "In 4")
                set(o, "Tune", st(-24f)); set(f, "Response", 0.3f)
                wire(o, "Saw", f, "In")
                wire(mx, "Out", mx2, "In 1"); wire(f, "Out", mx2, "In 2")
                wire(mx2, "Out", rv, "L"); wire(rv, "L", out, "L"); wire(rv, "R", out, "R")
                set(rv, "Mix", 0.15f)
                quick(sq, "Swing"); quick(k, "Decay", "Tune"); quick(hh, "Decay"); quick(f, "Response"); quick(mx2, "Level 2")
            },
            make("Tape Mangler") {
                // slot 1 of the tape feeds a filter and ring mod; play a voice on top
                val t = add("touch", 30f, 160f)
                val c = add("core", 260f, 60f)
                val e = add("env", 540f, 60f)
                val tp = add("tapeout", 260f, 420f)
                val lfo = add("lfo", 540f, 420f)
                val rg = add("ring", 820f, 420f, voice = false)
                val f = add("vcf", 1080f, 420f, voice = false)
                val mx = add("mix", 1080f, 60f, voice = false)
                val out = add("output", 1380f, 60f)
                set(c, "Type", 2f)
                wire(t, "Y", c, "Timbre"); depth(c, "Timbre", 0.6f)
                wire(c, "Out", e, "Audio"); wire(e, "VCA", mx, "In 1")
                wire(tp, "L", rg, "In"); wire(rg, "Out", f, "In"); wire(lfo, "Sine", f, "Cutoff"); depth(f, "Cutoff", 0.3f)
                set(rg, "Mix", 0.4f); set(rg, "Freq", 0.45f); set(lfo, "Sync", 3f)
                wire(f, "LP", mx, "In 2")
                wire(mx, "Out", out, "L")
                quick(rg, "Freq", "Mix"); quick(f, "Cutoff", "Res"); quick(mx, "Level 2")
            }
        )
    }
}
