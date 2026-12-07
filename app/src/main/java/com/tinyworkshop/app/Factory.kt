package com.tinyworkshop.app

import kotlin.math.ln
import kotlin.math.sqrt

/**
 * Factory patches, built in code so they always match the current modules.
 * No reverb or delay: each one is a dry starting point to customise.
 */
object Factory {
    private class B(name: String, cat: String) {
        val p = Patch(name).also { it.category = cat }
        private var cx = 40f
        private var lowX = 40f
        private fun width(key: String) = when (key) { "drumseq" -> 560f; "seq" -> 420f; "plaits", "sampler" -> 360f; else -> 290f }

        /** next module along the top row */
        fun at(key: String, voice: Boolean? = null): PNode { val n = p.add(key, cx, 40f, voice); cx += width(key); return n }
        /** next module along the lower row (touch, modulation) */
        fun low(key: String, voice: Boolean? = null): PNode { val n = p.add(key, lowX, 470f, voice); lowX += width(key); return n }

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
        /** the attenuverter of an input, -1..1 */
        fun depth(d: PNode, input: String, amt: Float) {
            val k = d.def.ins.indexOfFirst { it.name == input }
            d.v[d.def.attOfInput[k]] = amt * 0.5f + 0.5f
        }
        fun quick(n: PNode, vararg params: String) { for (q in params) p.quick.add(Quick(n.id, n.def.params.indexOfFirst { it.name == q })) }

        fun touch() = low("touch")
        /** amp envelope: src -> Env + VCA */
        fun env(src: PNode, out: String, att: Float, dec: Float, sus: Float, rel: Float): PNode {
            val e = at("env")
            wire(src, out, e, "Audio")
            set(e, "Attack", a(att)); set(e, "Decay", d(dec)); set(e, "Sustain", sus); set(e, "Release", r(rel))
            return e
        }
        /** per-voice pan (spread) into the output */
        fun out(src: PNode, o: String, spread: Float = 0.5f): PNode {
            val pn = at("pan")
            set(pn, "Spread", spread)
            wire(src, o, pn, "In")
            val out = at("output")
            wire(pn, "L", out, "L"); wire(pn, "R", out, "R")
            return pn
        }
        fun outMono(src: PNode, o: String) { val out = at("output"); wire(src, o, out, "L") }
        /** a Function generator used as a one-shot filter/mod envelope */
        fun modEnv(rise: Float, fall: Float, sus: Float = 0f): PNode {
            val f = low("func")
            set(f, "Rise", fn(rise)); set(f, "Fall", fn(fall)); set(f, "Sustain", sus); set(f, "Loop", 0f)
            return f
        }
    }

    // knob positions for real values
    private fun ex(x: Float, lo: Float, hi: Float) = (ln(x / lo) / ln(hi / lo)).coerceIn(0f, 1f)
    private fun st(semis: Float, range: Float = 24f) = 0.5f + semis / (2 * range)
    private fun a(s: Float) = ex(s, 0.0005f, 10f)
    private fun d(s: Float) = ex(s, 0.001f, 10f)
    private fun r(s: Float) = ex(s, 0.001f, 20f)
    private fun fn(s: Float) = ex(s, 1e-4f, 30f)
    private fun hz(f: Float) = ex(f, 20f, 20000f)
    private fun lfoHz(f: Float) = ex(f, 0.02f, 200f)
    private fun gain(g: Float) = sqrt(g / 2f)          // Mixer / VCA / Output levels (max 2x)
    private fun bip(x: Float) = x * 0.5f + 0.5f        // -1..1 knobs

    // Macro Osc models (index in its Model menu)
    private const val VA = 0; private const val WAVESHAPER = 1; private const val FM2 = 2; private const val FORMANT = 3
    private const val HARMONIC = 4; private const val WAVETABLE = 5; private const val CHORDS = 6; private const val SPEECH = 7
    private const val SWARM = 8; private const val NOISE = 9; private const val PARTICLES = 10; private const val STRING = 11
    private const val MODAL = 12; private const val BD = 13; private const val SD = 14; private const val HH = 15
    private const val PHASEDIST = 17; private const val FM6A = 18; private const val FM6B = 19
    private const val TERRAIN = 21; private const val STRINGMACHINE = 22; private const val CHIPTUNE = 23

    private fun make(cat: String, name: String, f: B.() -> Unit): Patch = B(name, cat).apply(f).p

    /** category order for the menu */
    val categories = listOf("Starting points", "Bass", "Lead", "Pad", "Keys", "Pluck", "Bell & metal", "Texture & FX", "Drums", "Sequenced", "Input & tape")

    val all: List<Patch> by lazy {
        listOf(
            // ================================================================ starting points
            make("Starting points", "Init: VCO voice") {
                val t = touch()
                val o = at("vco"); val f = at("vcf")
                wire(o, "Saw", f, "In")
                wire(t, "Y", f, "Cutoff"); depth(f, "Cutoff", 0.4f)
                set(f, "Cutoff", hz(1500f)); set(f, "Key trk", 0.5f)
                val e = env(f, "LP", 0.005f, 0.3f, 0.8f, 0.4f)
                out(e, "VCA")
                quick(f, "Cutoff", "Res"); quick(e, "Attack", "Decay", "Sustain", "Release")
            },
            make("Starting points", "Init: Macro Osc") {
                val t = touch()
                val m = at("plaits")
                set(m, "Envelope", 1f)
                wire(t, "Y", m, "Timbre"); depth(m, "Timbre", 0.5f)
                val e = env(m, "Out", 0.005f, 0.3f, 0.8f, 0.4f)
                out(e, "VCA")
                quick(m, "Model", "Harmonics", "Timbre", "Morph"); quick(e, "Attack", "Release")
            },
            make("Starting points", "Init: Terra Core") {
                val t = touch()
                val c = at("core")
                wire(t, "Y", c, "Timbre"); depth(c, "Timbre", 0.5f)
                wire(t, "Press", c, "Colour"); depth(c, "Colour", 0.4f)
                val e = env(c, "Out", 0.005f, 0.3f, 0.8f, 0.4f)
                out(e, "VCA")
                quick(c, "Type", "Timbre", "Colour", "Shape"); quick(e, "Attack", "Release")
            },

            // ================================================================ bass
            make("Bass", "Saw Bass") {
                touch()
                val o = at("vco"); set(o, "Tune", st(-24f))
                val f = at("vcf"); wire(o, "Saw", f, "In")
                set(f, "Cutoff", hz(220f)); set(f, "Res", 0.3f); set(f, "Key trk", 0.5f)
                val fe = modEnv(0.002f, 0.25f)
                wire(fe, "Out", f, "Cutoff"); depth(f, "Cutoff", 0.45f)
                val e = env(f, "LP", 0.002f, 0.4f, 0.8f, 0.15f)
                out(e, "VCA", 0.1f)
                quick(f, "Cutoff", "Res"); quick(fe, "Fall"); quick(e, "Release")
            },
            make("Bass", "Sub Bass") {
                touch()
                val o = at("vco"); set(o, "Tune", st(-24f))
                val mx = at("mix"); wire(o, "Sine", mx, "In 1"); wire(o, "Tri", mx, "In 2")
                set(mx, "Level 1", gain(1f)); set(mx, "Level 2", gain(0.25f))
                val dr = at("drive"); wire(mx, "Out", dr, "In"); set(dr, "Drive", 0.2f); set(dr, "Tone", ex(3000f, 500f, 20000f))
                val e = env(dr, "Out", 0.004f, 0.5f, 1f, 0.12f)
                outMono(e, "VCA")
                quick(mx, "Level 2"); quick(dr, "Drive"); quick(e, "Release")
            },
            make("Bass", "Acid Bass") {
                p.voices = 1; p.glide = 0.06f
                touch()
                val o = at("vco"); set(o, "Tune", st(-24f))
                val f = at("vcf"); wire(o, "Saw", f, "In")
                set(f, "Cutoff", hz(300f)); set(f, "Res", 0.78f); set(f, "Drive", 0.35f); set(f, "Key trk", 0.4f)
                val fe = modEnv(0.001f, 0.18f)
                wire(fe, "Out", f, "Cutoff"); depth(f, "Cutoff", 0.55f)
                val t = p.nodes.first { it.def.key == "touch" }
                wire(t, "Y", f, "Res"); depth(f, "Res", 0.25f)
                val e = env(f, "LP", 0.002f, 0.3f, 0.9f, 0.05f)
                outMono(e, "VCA")
                quick(f, "Cutoff", "Res", "Drive"); quick(fe, "Fall")
            },
            make("Bass", "FM Bass") {
                touch()
                val m = at("plaits")
                set(m, "Model", FM2.toFloat()); set(m, "Tune", st(-24f)); set(m, "Harmonics", 0.25f); set(m, "Timbre", 0.45f)
                set(m, "Morph", 0.3f); set(m, "Decay", 0.45f); set(m, "LPG colour", 0.3f)
                outMono(m, "Out")
                quick(m, "Harmonics", "Timbre", "Morph", "Decay")
            },
            make("Bass", "Reese") {
                touch()
                val o1 = at("vco"); set(o1, "Tune", st(-24f)); set(o1, "Fine", bip(-0.12f))
                val o2 = low("vco"); set(o2, "Tune", st(-24f)); set(o2, "Fine", bip(0.12f))
                val mx = at("mix"); wire(o1, "Saw", mx, "In 1"); wire(o2, "Saw", mx, "In 2")
                val f = at("vcf"); wire(mx, "Out", f, "In"); set(f, "Cutoff", hz(500f)); set(f, "Res", 0.2f); set(f, "Drive", 0.25f)
                val e = env(f, "LP", 0.01f, 0.5f, 1f, 0.2f)
                out(e, "VCA", 0.2f)
                quick(o2, "Fine"); quick(f, "Cutoff", "Res", "Drive")
            },
            make("Bass", "Wobble") {
                p.voices = 1
                touch()
                val o = at("vco"); set(o, "Tune", st(-24f))
                val f = at("vcf"); wire(o, "Saw", f, "In"); set(f, "Cutoff", hz(250f)); set(f, "Res", 0.55f)
                val l = low("lfo"); set(l, "Sync", 6f)
                wire(l, "Tri", f, "Cutoff"); depth(f, "Cutoff", 0.5f)
                val e = env(f, "LP", 0.005f, 0.3f, 1f, 0.1f)
                outMono(e, "VCA")
                quick(l, "Sync", "Level"); quick(f, "Cutoff", "Res")
            },
            make("Bass", "Pluck Bass") {
                touch()
                val c = at("core"); set(c, "Type", 3f); set(c, "Tune", st(-24f)); set(c, "Timbre", 0.35f); set(c, "Colour", 0.2f); set(c, "Shape", 0.45f)
                val g = at("lpg"); wire(c, "Out", g, "In"); set(g, "Response", 0.45f)
                outMono(g, "Out")
                quick(c, "Timbre", "Colour", "Shape"); quick(g, "Response")
            },

            // ================================================================ lead
            make("Lead", "Square Lead") {
                p.voices = 1; p.glide = 0.04f
                val t = touch()
                val o = at("vco"); wire(t, "X", o, "PW"); depth(o, "PW", 0.6f)
                val f = at("vcf"); wire(o, "Square", f, "In"); set(f, "Cutoff", hz(2200f)); set(f, "Res", 0.25f); set(f, "Key trk", 0.6f)
                wire(t, "Y", f, "Cutoff"); depth(f, "Cutoff", 0.3f)
                val e = env(f, "LP", 0.005f, 0.4f, 0.85f, 0.25f)
                outMono(e, "VCA")
                quick(o, "PW"); quick(f, "Cutoff", "Res"); quick(e, "Release")
            },
            make("Lead", "Sync Lead") {
                p.voices = 4
                val t = touch()
                val master = low("vco")
                val mt = low("math")
                wire(t, "Pitch", mt, "A"); wire(t, "Y", mt, "B"); set(mt, "B gain", bip(0.75f))
                val o = at("vco"); wire(mt, "A+B", o, "V/Oct"); wire(master, "Square", o, "Sync"); set(o, "Tune", st(7f))
                val f = at("vcf"); wire(o, "Saw", f, "In"); set(f, "Cutoff", hz(4000f)); set(f, "Res", 0.15f)
                val e = env(f, "LP", 0.004f, 0.3f, 0.8f, 0.3f)
                out(e, "VCA")
                quick(o, "Tune"); quick(mt, "B gain"); quick(f, "Cutoff"); quick(e, "Release")
            },
            make("Lead", "Folded Lead") {
                val t = touch()
                val o = at("vco")
                val fo = at("fold"); wire(o, "Tri", fo, "In"); set(fo, "Fold", 0.25f)
                wire(t, "Y", fo, "Fold"); depth(fo, "Fold", 0.7f)
                wire(t, "X", fo, "Sym"); depth(fo, "Sym", 0.4f)
                val f = at("vcf"); wire(fo, "Out", f, "In"); set(f, "Cutoff", hz(6000f))
                val e = env(f, "LP", 0.005f, 0.4f, 0.8f, 0.3f)
                out(e, "VCA")
                quick(fo, "Fold", "Symmetry"); quick(f, "Cutoff"); quick(e, "Release")
            },
            make("Lead", "Chiptune") {
                p.voices = 3
                touch()
                val m = at("plaits"); set(m, "Model", CHIPTUNE.toFloat()); set(m, "Envelope", 1f)
                set(m, "Harmonics", 0.5f); set(m, "Timbre", 0.5f); set(m, "Morph", 0.3f)
                val e = env(m, "Out", 0.001f, 0.2f, 0.9f, 0.08f)
                outMono(e, "VCA")
                quick(m, "Harmonics", "Timbre", "Morph"); quick(e, "Release")
            },
            make("Lead", "Formant Voice") {
                val t = touch()
                val c = at("core"); set(c, "Type", 4f); set(c, "Timbre", 0.4f); set(c, "Colour", 0.5f); set(c, "Shape", 0.3f)
                wire(t, "Y", c, "Timbre"); depth(c, "Timbre", 0.6f)
                wire(t, "X", c, "Colour"); depth(c, "Colour", 0.4f)
                val l = low("lfo"); set(l, "Rate", lfoHz(5.5f)); set(l, "Level", 0.15f); set(l, "Retrig", 1f)
                l.voice = true
                wire(l, "Sine", c, "Shape"); depth(c, "Shape", 0.5f)
                val e = env(c, "Out", 0.03f, 0.4f, 0.9f, 0.4f)
                out(e, "VCA")
                quick(c, "Timbre", "Colour"); quick(l, "Level"); quick(e, "Attack")
            },
            make("Lead", "Phase Lead") {
                p.voices = 4; p.glide = 0.03f
                val t = touch()
                val m = at("plaits"); set(m, "Model", PHASEDIST.toFloat()); set(m, "Envelope", 1f); set(m, "Harmonics", 0.4f)
                wire(t, "Y", m, "Timbre"); depth(m, "Timbre", 0.5f)
                wire(t, "Press", m, "Morph"); depth(m, "Morph", 0.5f)
                val e = env(m, "Out", 0.005f, 0.3f, 0.85f, 0.3f)
                out(e, "VCA")
                quick(m, "Harmonics", "Timbre", "Morph"); quick(e, "Release")
            },

            // ================================================================ pad
            make("Pad", "Warm Pad") {
                touch()
                val o1 = at("vco"); set(o1, "Fine", bip(-0.08f))
                val o2 = low("vco"); set(o2, "Fine", bip(0.08f)); set(o2, "Tune", st(12f))
                val mx = at("mix"); wire(o1, "Saw", mx, "In 1"); wire(o2, "Saw", mx, "In 2"); set(mx, "Level 2", gain(0.4f))
                val f = at("vcf"); wire(mx, "Out", f, "In"); set(f, "Cutoff", hz(900f)); set(f, "Res", 0.15f)
                val l = low("lfo"); set(l, "Rate", lfoHz(0.15f))
                wire(l, "Sine", f, "Cutoff"); depth(f, "Cutoff", 0.15f)
                val e = env(f, "LP", 0.8f, 1f, 0.9f, 2.5f)
                out(e, "VCA", 0.9f)
                quick(f, "Cutoff", "Res"); quick(e, "Attack", "Release"); quick(mx, "Level 2")
            },
            make("Pad", "String Machine") {
                touch()
                val m = at("plaits"); set(m, "Model", STRINGMACHINE.toFloat()); set(m, "Envelope", 1f)
                set(m, "Harmonics", 0.4f); set(m, "Timbre", 0.5f); set(m, "Morph", 0.4f)
                val e = env(m, "Out", 0.4f, 1f, 1f, 1.8f)
                val pn = out(e, "VCA", 0.8f)
                wire(m, "Aux", pn, "Pan"); depth(pn, "Pan", 0.2f)
                quick(m, "Harmonics", "Timbre", "Morph"); quick(e, "Attack", "Release")
            },
            make("Pad", "Wavetable Drift") {
                val t = touch()
                val c = at("core"); set(c, "Type", 2f); set(c, "Timbre", 0.3f); set(c, "Colour", 0.4f); set(c, "Shape", 0.3f)
                val l = low("lfo"); set(l, "Rate", lfoHz(0.08f)); set(l, "Retrig", 1f); l.voice = true
                wire(l, "Smooth", c, "Timbre"); depth(c, "Timbre", 0.45f)
                wire(t, "Y", c, "Colour"); depth(c, "Colour", 0.4f)
                val f = at("vcf"); wire(c, "Out", f, "In"); set(f, "Cutoff", hz(2500f))
                val e = env(f, "LP", 1.2f, 1f, 1f, 3f)
                out(e, "VCA", 0.9f)
                quick(c, "Timbre", "Colour", "Shape"); quick(l, "Rate"); quick(e, "Attack", "Release")
            },
            make("Pad", "Glass Terrain") {
                val t = touch()
                val m = at("plaits"); set(m, "Model", TERRAIN.toFloat()); set(m, "Envelope", 1f); set(m, "Harmonics", 0.3f)
                wire(t, "Y", m, "Timbre"); depth(m, "Timbre", 0.5f)
                val l = low("lfo"); set(l, "Rate", lfoHz(0.2f))
                wire(l, "Sine", m, "Morph"); depth(m, "Morph", 0.3f)
                val e = env(m, "Out", 0.6f, 1f, 1f, 2.5f)
                out(e, "VCA", 0.9f)
                quick(m, "Harmonics", "Timbre", "Morph"); quick(e, "Attack", "Release")
            },
            make("Pad", "Choir") {
                val t = touch()
                val c = at("core"); set(c, "Type", 6f); set(c, "Timbre", 0.35f); set(c, "Colour", 0.5f); set(c, "Shape", 0.2f)
                val ch = low("chaos"); set(ch, "Type", 1f); set(ch, "Rate", 0.25f)
                wire(ch, "Out", c, "Colour"); depth(c, "Colour", 0.2f)
                wire(t, "Y", c, "Timbre"); depth(c, "Timbre", 0.4f)
                val e = env(c, "Out", 0.5f, 1f, 1f, 2f)
                out(e, "VCA", 0.8f)
                quick(c, "Timbre", "Colour", "Shape"); quick(e, "Attack", "Release")
            },
            make("Pad", "Swarm") {
                touch()
                val m = at("plaits"); set(m, "Model", SWARM.toFloat()); set(m, "Envelope", 1f)
                set(m, "Harmonics", 0.3f); set(m, "Timbre", 0.5f); set(m, "Morph", 0.6f)
                val f = at("vcf"); wire(m, "Out", f, "In"); set(f, "Cutoff", hz(3000f))
                val e = env(f, "LP", 0.7f, 1f, 1f, 2.5f)
                out(e, "VCA", 0.8f)
                quick(m, "Harmonics", "Timbre", "Morph"); quick(f, "Cutoff"); quick(e, "Release")
            },

            // ================================================================ keys
            make("Keys", "DX Keys") {
                touch()
                val m = at("plaits"); set(m, "Model", FM6A.toFloat()); set(m, "Harmonics", 0.1f); set(m, "Timbre", 0.5f)
                set(m, "Morph", 0.5f); set(m, "Decay", 0.65f); set(m, "LPG colour", 0.8f)
                out(m, "Out", 0.4f)
                quick(m, "Harmonics", "Timbre", "Morph", "Decay")
            },
            make("Keys", "DX Bank 2") {
                touch()
                val m = at("plaits"); set(m, "Model", FM6B.toFloat()); set(m, "Harmonics", 0.3f); set(m, "Timbre", 0.5f)
                set(m, "Morph", 0.5f); set(m, "Decay", 0.65f); set(m, "LPG colour", 0.8f)
                out(m, "Out", 0.4f)
                quick(m, "Harmonics", "Timbre", "Morph", "Decay")
            },
            make("Keys", "Drawbar Organ") {
                val t = touch()
                val m = at("plaits"); set(m, "Model", HARMONIC.toFloat()); set(m, "Envelope", 1f)
                set(m, "Harmonics", 0.55f); set(m, "Timbre", 0.35f); set(m, "Morph", 0.6f)
                val l = low("lfo"); set(l, "Rate", lfoHz(6.5f)); set(l, "Level", 0.08f)
                wire(l, "Sine", m, "FM"); set(m, "FM amt", bip(0.3f))
                wire(t, "Y", m, "Morph"); depth(m, "Morph", 0.3f)
                val e = env(m, "Out", 0.003f, 0.1f, 1f, 0.06f)
                out(e, "VCA", 0.3f)
                quick(m, "Harmonics", "Timbre", "Morph"); quick(l, "Level")
            },
            make("Keys", "Clav") {
                val t = touch()
                val o = at("vco"); set(o, "PW", 0.12f)
                val f = at("vcf"); wire(o, "Square", f, "In"); set(f, "Cutoff", hz(1800f)); set(f, "Res", 0.45f); set(f, "Key trk", 0.7f)
                wire(t, "Vel", f, "Cutoff"); depth(f, "Cutoff", 0.25f)
                val e = env(f, "BP", 0.001f, 0.35f, 0f, 0.12f)
                out(e, "VCA", 0.3f)
                quick(o, "PW"); quick(f, "Cutoff", "Res"); quick(e, "Decay")
            },
            make("Keys", "Chord Stabs") {
                touch()
                val m = at("plaits"); set(m, "Model", CHORDS.toFloat()); set(m, "Harmonics", 0.25f); set(m, "Timbre", 0.5f)
                set(m, "Morph", 0.4f); set(m, "Decay", 0.4f)
                out(m, "Out", 0.3f)
                quick(m, "Harmonics", "Timbre", "Morph", "Decay")
            },

            // ================================================================ pluck
            make("Pluck", "Terra Pluck") {
                val t = touch()
                val c = at("core"); set(c, "Type", 3f); set(c, "Timbre", 0.55f); set(c, "Colour", 0.3f); set(c, "Shape", 0.6f)
                wire(t, "Y", c, "Timbre"); depth(c, "Timbre", 0.6f)
                wire(t, "Press", c, "Colour"); depth(c, "Colour", 0.5f)
                val g = at("lpg"); wire(c, "Out", g, "In"); set(g, "Response", 0.55f)
                out(g, "Out")
                quick(c, "Timbre", "Shape"); quick(g, "Response")
            },
            make("Pluck", "Karplus String") {
                val t = touch()
                val m = at("plaits"); set(m, "Model", STRING.toFloat()); set(m, "Harmonics", 0.4f); set(m, "Timbre", 0.5f)
                set(m, "Morph", 0.6f); set(m, "Decay", 0.6f)
                wire(t, "Y", m, "Timbre"); depth(m, "Timbre", 0.4f)
                out(m, "Out")
                quick(m, "Harmonics", "Timbre", "Morph", "Decay")
            },
            make("Pluck", "Marimba") {
                touch()
                val m = at("plaits"); set(m, "Model", MODAL.toFloat()); set(m, "Harmonics", 0.25f); set(m, "Timbre", 0.35f)
                set(m, "Morph", 0.4f); set(m, "Decay", 0.5f)
                out(m, "Out")
                quick(m, "Harmonics", "Timbre", "Morph", "Decay")
            },
            make("Pluck", "Bongo LPG") {
                val t = touch()
                val o = at("vco")
                val fo = at("fold"); wire(o, "Sine", fo, "In"); set(fo, "Fold", 0.15f)
                wire(t, "Vel", fo, "Fold"); depth(fo, "Fold", 0.5f)
                val g = at("lpg"); wire(fo, "Out", g, "In"); set(g, "Response", 0.25f); set(g, "Res", 0.3f)
                out(g, "Out", 0.6f)
                quick(fo, "Fold"); quick(g, "Response", "Res")
            },
            make("Pluck", "Comb Pluck") {
                val t = touch()
                val nz = at("noise")
                val e = env(nz, "Pink", 0.0005f, 0.03f, 0f, 0.03f)
                val cm = at("comb"); wire(e, "VCA", cm, "In"); set(cm, "Feedback", bip(0.97f)); set(cm, "Damp", 0.35f); set(cm, "Mix", 1f)
                wire(t, "Y", cm, "Fb"); depth(cm, "Fb", -0.15f)
                val f = at("vcf"); wire(cm, "Out", f, "In"); set(f, "Cutoff", hz(5000f))
                val ve = at("env"); wire(f, "LP", ve, "Audio"); set(ve, "Attack", a(0.001f)); set(ve, "Sustain", 1f); set(ve, "Release", r(0.3f))
                out(ve, "VCA")
                quick(cm, "Feedback", "Damp"); quick(e, "Decay"); quick(f, "Cutoff")
            },
            make("Pluck", "Harp") {
                touch()
                val c = at("core"); set(c, "Type", 3f); set(c, "Timbre", 0.75f); set(c, "Colour", 0.15f); set(c, "Shape", 0.8f)
                out(c, "Out", 0.7f)
                quick(c, "Timbre", "Colour", "Shape")
            },

            // ================================================================ bells & metal
            make("Bell & metal", "FM Bell") {
                touch()
                val m = at("plaits"); set(m, "Model", FM2.toFloat()); set(m, "Harmonics", 0.72f); set(m, "Timbre", 0.35f)
                set(m, "Morph", 0.15f); set(m, "Decay", 0.8f); set(m, "LPG colour", 0.9f)
                out(m, "Out", 0.6f)
                quick(m, "Harmonics", "Timbre", "Decay")
            },
            make("Bell & metal", "Ring Bell") {
                touch()
                val o1 = at("vco")
                val o2 = low("vco"); set(o2, "Tune", st(19f)); set(o2, "Fine", bip(0.13f))
                val rg = at("ring"); wire(o1, "Sine", rg, "In"); wire(o2, "Sine", rg, "Mod"); set(rg, "Mix", 0.85f)
                val e = env(rg, "Out", 0.001f, 2.5f, 0f, 2.5f)
                set(e, "Curve", bip(0.6f))
                out(e, "VCA", 0.6f)
                quick(o2, "Tune", "Fine"); quick(rg, "Mix"); quick(e, "Decay")
            },
            make("Bell & metal", "Gamelan") {
                val t = touch()
                val c = at("core"); set(c, "Type", 0f); set(c, "Timbre", 0.45f); set(c, "Colour", 0.62f); set(c, "Shape", 0.3f)
                wire(t, "Y", c, "Colour"); depth(c, "Colour", 0.2f)
                val e = env(c, "Out", 0.001f, 1.8f, 0f, 1.8f)
                out(e, "VCA", 0.6f)
                quick(c, "Timbre", "Colour", "Shape"); quick(e, "Decay")
            },
            make("Bell & metal", "Metal Modal") {
                touch()
                val m = at("plaits"); set(m, "Model", MODAL.toFloat()); set(m, "Harmonics", 0.85f); set(m, "Timbre", 0.75f)
                set(m, "Morph", 0.8f); set(m, "Decay", 0.75f)
                out(m, "Out", 0.6f)
                quick(m, "Harmonics", "Timbre", "Morph", "Decay")
            },

            // ================================================================ texture & FX
            make("Texture & FX", "Particles") {
                val t = touch()
                val m = at("plaits"); set(m, "Model", PARTICLES.toFloat()); set(m, "Envelope", 1f)
                set(m, "Harmonics", 0.4f); set(m, "Timbre", 0.5f); set(m, "Morph", 0.5f)
                wire(t, "Y", m, "Timbre"); depth(m, "Timbre", 0.5f)
                val e = env(m, "Out", 0.2f, 1f, 1f, 1.5f)
                out(e, "VCA", 0.9f)
                quick(m, "Harmonics", "Timbre", "Morph"); quick(e, "Release")
            },
            make("Texture & FX", "Wind") {
                val t = touch()
                val nz = at("noise")
                val f = at("vcf"); wire(nz, "Pink", f, "In"); set(f, "Res", 0.75f); set(f, "Key trk", 1f)
                wire(t, "Y", f, "Cutoff"); depth(f, "Cutoff", 0.35f)
                wire(t, "X", f, "Res"); depth(f, "Res", 0.25f)
                val e = env(f, "BP", 0.6f, 1f, 1f, 2f)
                out(e, "VCA", 0.9f)
                quick(f, "Cutoff", "Res"); quick(e, "Attack", "Release")
            },
            make("Texture & FX", "Speech") {
                val t = touch()
                val m = at("plaits"); set(m, "Model", SPEECH.toFloat()); set(m, "Harmonics", 0.6f); set(m, "Timbre", 0.5f); set(m, "Decay", 0.7f)
                wire(t, "Y", m, "Morph"); depth(m, "Morph", 0.8f)
                out(m, "Out", 0.4f)
                quick(m, "Harmonics", "Timbre", "Morph")
            },
            make("Texture & FX", "Audio Rate Bloom") {
                val t = touch()
                val fg = low("func")
                set(fg, "Loop", 2f); set(fg, "Key trk", 1f); set(fg, "Rise", fn(0.0019f)); set(fg, "Fall", fn(0.0019f))
                val c = at("core"); set(c, "Type", 1f); set(c, "Timbre", 0.05f)
                wire(fg, "Out", c, "Timbre"); depth(c, "Timbre", 0.8f)
                wire(t, "X", fg, "Rise"); depth(fg, "Rise", 0.35f)
                wire(t, "Press", c, "Colour"); depth(c, "Colour", 0.45f)
                wire(t, "Y", c, "Shape"); depth(c, "Shape", 0.7f)
                val e = env(c, "Out", 0.01f, 0.5f, 0.8f, 1.5f)
                out(e, "VCA")
                quick(fg, "Rise", "Fall"); quick(c, "Timbre", "Colour"); quick(e, "Release")
            },
            make("Texture & FX", "Random Bleeps") {
                // plays by itself on the tape tempo: a random quantized melody
                val cl = low("clock")
                val h = low("hold", voice = false); wire(cl, "1/16", h, "Trig")
                val q = low("quant", voice = false); wire(h, "Held", q, "In"); set(q, "Scale", 5f)
                val o = at("vco", voice = false); wire(q, "Out", o, "V/Oct"); set(o, "Tune", st(12f))
                val f = at("vcf", voice = false); wire(o, "Square", f, "In"); set(f, "Cutoff", hz(2500f)); set(f, "Res", 0.4f)
                val e = at("env", voice = false); wire(f, "LP", e, "Audio"); wire(cl, "1/16", e, "Gate")
                set(e, "Attack", a(0.001f)); set(e, "Decay", d(0.08f)); set(e, "Sustain", 0f); set(e, "Release", r(0.05f))
                outMono(e, "VCA")
                quick(cl, "Width"); quick(q, "Scale"); quick(f, "Cutoff", "Res"); quick(e, "Decay")
            },
            make("Texture & FX", "Noise Sweep") {
                p.voices = 2
                val t = touch()
                val m = at("plaits"); set(m, "Model", NOISE.toFloat()); set(m, "Envelope", 1f); set(m, "Harmonics", 0.6f); set(m, "Morph", 0.7f)
                wire(t, "Y", m, "Timbre"); depth(m, "Timbre", 0.8f)
                val e = env(m, "Out", 0.1f, 1f, 1f, 1f)
                out(e, "VCA", 0.9f)
                quick(m, "Harmonics", "Timbre", "Morph"); quick(e, "Release")
            },

            // ================================================================ drums
            make("Drums", "Basic Beat") {
                val sq = at("drumseq")
                val k = low("drum"); val sn = low("drum"); val hh = low("drum"); val cl = low("drum")
                set(sn, "Type", 1f); set(hh, "Type", 2f); set(cl, "Type", 4f)
                set(sq, "A", 0x0111.toFloat()); set(sq, "B", 0x1010.toFloat()); set(sq, "C", 0x5555.toFloat()); set(sq, "D", 0x0000.toFloat())
                for ((dr, tr) in listOf(k to "A", sn to "B", hh to "C", cl to "D")) { wire(sq, tr, dr, "Trig"); wire(sq, "Acc", dr, "Accent") }
                val mx = at("mix", voice = false)
                wire(k, "Out", mx, "In 1"); wire(sn, "Out", mx, "In 2"); wire(hh, "Out", mx, "In 3"); wire(cl, "Out", mx, "In 4")
                set(hh, "Level", 0.55f)
                outMono(mx, "Out")
                quick(sq, "Swing"); quick(k, "Decay"); quick(sn, "Tone"); quick(hh, "Decay")
            },
            make("Drums", "Drums + Bass") {
                val sq = at("drumseq")
                val k = low("drum"); val sn = low("drum"); val hh = low("drum"); val cl = low("drum")
                set(sn, "Type", 1f); set(hh, "Type", 2f); set(cl, "Type", 4f)
                set(k, "Decay", 0.45f); set(hh, "Level", 0.6f); set(cl, "Level", 0.6f)
                set(sq, "A", 0x1111.toFloat()); set(sq, "B", 0x1010.toFloat()); set(sq, "C", 0x5555.toFloat()); set(sq, "D", 0x8080.toFloat())
                set(sq, "Acc", 0x0101.toFloat()); set(sq, "Swing", 0.25f); set(sq, "Prob C", 0.85f)
                for ((dr, tr) in listOf(k to "A", sn to "B", hh to "C", cl to "D")) { wire(sq, tr, dr, "Trig"); wire(sq, "Acc", dr, "Accent") }
                val mx = at("mix", voice = false)
                wire(k, "Out", mx, "In 1"); wire(sn, "Out", mx, "In 2"); wire(hh, "Out", mx, "In 3"); wire(cl, "Out", mx, "In 4")
                low("touch")
                val o = low("vco"); set(o, "Tune", st(-24f))
                val g = low("lpg"); wire(o, "Saw", g, "In"); set(g, "Response", 0.3f)
                val mx2 = at("mix", voice = false); wire(mx, "Out", mx2, "In 1"); wire(g, "Out", mx2, "In 2")
                outMono(mx2, "Out")
                quick(sq, "Swing"); quick(k, "Decay", "Tune"); quick(hh, "Decay"); quick(g, "Response"); quick(mx2, "Level 2")
            },
            make("Drums", "Plaits Kit") {
                val sq = at("drumseq")
                val bd = low("plaits", voice = false); set(bd, "Model", BD.toFloat()); set(bd, "Tune", st(-12f))
                val sd = low("plaits", voice = false); set(sd, "Model", SD.toFloat())
                val hh = low("plaits", voice = false); set(hh, "Model", HH.toFloat()); set(hh, "Decay", 0.3f)
                set(sq, "A", 0x0911.toFloat()); set(sq, "B", 0x1010.toFloat()); set(sq, "C", 0xEEEE.toFloat()); set(sq, "Prob C", 0.8f)
                wire(sq, "A", bd, "Trig"); wire(sq, "B", sd, "Trig"); wire(sq, "C", hh, "Trig")
                val mx = at("mix", voice = false)
                wire(bd, "Out", mx, "In 1"); wire(sd, "Out", mx, "In 2"); wire(hh, "Out", mx, "In 3"); set(mx, "Level 3", gain(0.35f))
                outMono(mx, "Out")
                quick(bd, "Harmonics", "Decay"); quick(sd, "Timbre"); quick(hh, "Decay"); quick(sq, "Swing")
            },
            make("Drums", "Finger Percussion") {
                // each finger plays a short tuned drum (voice zone, plucked by the note)
                touch()
                val m = at("plaits"); set(m, "Model", BD.toFloat()); set(m, "Harmonics", 0.6f); set(m, "Timbre", 0.5f); set(m, "Decay", 0.4f)
                out(m, "Out", 0.7f)
                quick(m, "Model", "Harmonics", "Timbre", "Decay")
            },

            // ================================================================ sequenced
            make("Sequenced", "Finger Arp") {
                val t = touch()
                val sq = at("seq", voice = true)
                val steps = listOf(0f, 7f, 12f, 3f, 10f, 7f, 15f, 12f)
                for (i in 0 until 8) set(sq, "Step ${i + 1}", st(steps[i]))
                set(sq, "Rate", 0f); set(sq, "Length", 0.4f)
                val o = at("vco"); wire(sq, "Pitch", o, "V/Oct")
                val f = at("vcf"); wire(o, "Saw", f, "In"); set(f, "Cutoff", hz(900f)); set(f, "Res", 0.4f)
                wire(t, "Y", f, "Cutoff"); depth(f, "Cutoff", 0.5f)
                val e = env(f, "LP", 0.002f, 0.18f, 0.2f, 0.15f)
                wire(sq, "Gate", e, "Gate")
                out(e, "VCA")
                quick(sq, "Rate", "Length", "Direction"); quick(f, "Cutoff", "Res")
            },
            make("Sequenced", "Mono Sequence") {
                // plays by itself on the tape tempo; edit the steps on the Sequencer
                val sq = at("seq")
                val steps = listOf(0f, 0f, 12f, 0f, 3f, 0f, 10f, 7f)
                for (i in 0 until 8) set(sq, "Step ${i + 1}", st(steps[i]))
                set(sq, "Rate", 0f); set(sq, "Length", 0.45f)
                val o = at("vco", voice = false); wire(sq, "Pitch", o, "V/Oct"); set(o, "Tune", st(-24f))
                val f = at("vcf", voice = false); wire(o, "Saw", f, "In"); set(f, "Cutoff", hz(400f)); set(f, "Res", 0.6f); set(f, "Drive", 0.3f)
                val fe = low("func", voice = false); wire(sq, "Gate", fe, "Gate"); set(fe, "Rise", fn(0.001f)); set(fe, "Fall", fn(0.15f)); set(fe, "Sustain", 0f)
                wire(fe, "Out", f, "Cutoff"); depth(f, "Cutoff", 0.5f)
                val e = at("env", voice = false); wire(f, "LP", e, "Audio"); wire(sq, "Gate", e, "Gate")
                set(e, "Attack", a(0.002f)); set(e, "Sustain", 0.8f); set(e, "Release", r(0.08f))
                outMono(e, "VCA")
                quick(sq, "Rate", "Length"); quick(f, "Cutoff", "Res"); quick(fe, "Fall")
            },
            make("Sequenced", "Pluck Arp") {
                touch()
                val sq = at("seq", voice = true)
                val steps = listOf(0f, 12f, 7f, 19f, 3f, 15f, 10f, 22f)
                for (i in 0 until 8) set(sq, "Step ${i + 1}", st(steps[i]))
                set(sq, "Rate", 0f); set(sq, "Direction", 2f)
                val m = at("plaits"); set(m, "Model", STRING.toFloat()); set(m, "Decay", 0.45f)
                wire(sq, "Pitch", m, "V/Oct"); wire(sq, "Trig", m, "Trig")
                out(m, "Out", 0.8f)
                quick(sq, "Rate", "Direction"); quick(m, "Timbre", "Morph", "Decay")
            },

            // ================================================================ input & tape
            make("Input & tape", "Input Resonator") {
                // the audio input rings a comb filter tuned by each finger
                val t = touch()
                val inp = low("audioin")
                val cm = at("comb"); wire(inp, "L", cm, "In")
                wire(t, "Y", cm, "Fb"); depth(cm, "Fb", 0.3f)
                set(cm, "Mix", 1f); set(cm, "Feedback", 0.95f); set(cm, "Damp", 0.2f)
                val e = env(cm, "Out", 0.02f, 0.5f, 1f, 1.2f)
                out(e, "VCA")
                quick(cm, "Feedback", "Damp"); quick(inp, "Gain"); quick(e, "Release")
            },
            make("Input & tape", "Input Through Filter") {
                val inp = low("audioin")
                val f = at("vcf", voice = false); wire(inp, "L", f, "In"); set(f, "Res", 0.5f); set(f, "Cutoff", hz(1200f))
                val l = low("lfo"); set(l, "Sync", 5f)
                wire(l, "Tri", f, "Cutoff"); depth(f, "Cutoff", 0.35f)
                val out = at("output"); wire(f, "LP", out, "L")
                quick(f, "Cutoff", "Res", "Drive"); quick(l, "Sync", "Level"); quick(inp, "Gain")
            },
            make("Input & tape", "Tape Mangler") {
                // slot 1 of the tape feeds a ring mod and filter; play a voice on top
                val t = touch()
                val c = at("core"); set(c, "Type", 2f)
                wire(t, "Y", c, "Timbre"); depth(c, "Timbre", 0.6f)
                val e = env(c, "Out", 0.005f, 0.3f, 0.8f, 0.4f)
                val tp = low("tapeout")
                val lfo = low("lfo"); set(lfo, "Sync", 3f)
                val rg = low("ring", voice = false); wire(tp, "L", rg, "In"); set(rg, "Mix", 0.4f); set(rg, "Freq", 0.45f)
                val f = low("vcf", voice = false); wire(rg, "Out", f, "In"); wire(lfo, "Sine", f, "Cutoff"); depth(f, "Cutoff", 0.3f)
                val mx = at("mix", voice = false); wire(e, "VCA", mx, "In 1"); wire(f, "LP", mx, "In 2")
                outMono(mx, "Out")
                quick(rg, "Freq", "Mix"); quick(f, "Cutoff", "Res"); quick(mx, "Level 2")
            },
            make("Input & tape", "Loop Slicer") {
                // the Sampler plays tape loop 1: tap its waveform and pick 'Use a tape loop'
                val t = touch()
                val s = at("sampler"); set(s, "Mode", 1f)
                wire(t, "X", s, "Start"); depth(s, "Start", 0.9f)
                val e = env(s, "L", 0.002f, 0.3f, 1f, 0.08f)
                out(e, "VCA", 0.5f)
                quick(s, "Tune", "Start", "End", "Mode")
            }
        )
    }
}
