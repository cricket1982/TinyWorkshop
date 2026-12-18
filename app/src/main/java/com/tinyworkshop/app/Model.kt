package com.tinyworkshop.app

import org.json.JSONArray
import org.json.JSONObject

// ====================================================================== module definitions (from the engine)
class PDef(val index: Int, val name: String, val def: Float, val type: Int, val bipolar: Boolean, val choices: List<String>) {
    val isChoice get() = type == 6
    /** 16 on/off steps stored as bits */
    val isPattern get() = type == 7
    val isKnob get() = !isChoice && !isPattern
}

class InPort(val name: String, val mod: Int)

class MDef(
    val index: Int, val key: String, val name: String, val cat: String, val zone: Int, val nUser: Int, val unique: Boolean,
    val help: String, val ins: List<InPort>, val outs: List<String>, val params: List<PDef>
) {
    /** attenuverter parameter for input k (or -1) */
    val attOfInput = IntArray(ins.size) { -1 }
    init {
        var a = nUser
        for (k in ins.indices) if (ins[k].mod >= 0) attOfInput[k] = a++
    }
    val canSwitchZone get() = zone == Z_VOICE || zone == Z_GLOBAL
    val defaultVoice get() = zone == Z_VOICE || zone == Z_VOICE_ONLY

    companion object {
        const val Z_VOICE = 0; const val Z_GLOBAL = 1; const val Z_VOICE_ONLY = 2; const val Z_GLOBAL_ONLY = 3
    }
}

object Defs {
    val all: List<MDef> by lazy { Native.moduleDefs().mapIndexed { i, s -> parse(i, s) } }
    fun byKey(k: String): MDef? = all.firstOrNull { it.key == k }
    /** Airwindows modules carry their own category at the start of the help text */
    fun awCategory(d: MDef) = d.help.substringBefore(" · ")
    val awCategories: List<String> by lazy { all.filter { it.cat == "Airwindows" }.map { awCategory(it) }.distinct() }
    operator fun get(i: Int) = all[i]

    /** category -> colour */
    fun colour(cat: String) = when (cat) {
        "Source" -> Col.amber
        "Mod" -> Col.violet
        "Process" -> Col.clay
        "FX" -> Col.sky
        "Airwindows" -> Col.teal
        "Drums" -> Col.rose
        else -> Col.moss
    }

    /** colours a module can be given (0 = its category colour) */
    val palette = listOf(
        "Category colour" to 0, "Amber" to Col.amber, "Moss" to Col.moss, "Sky" to Col.sky, "Clay" to Col.clay,
        "Violet" to Col.violet, "Rose" to Col.rose, "Teal" to Col.teal, "Gold" to Col.gold, "Slate" to Col.slate
    )

    private fun parse(index: Int, s: String): MDef {
        val lines = s.split('\n')
        val h = lines[0].split('\t')
        val ins = if (lines[2].isEmpty()) emptyList() else lines[2].split('\t').map { val f = it.split('|'); InPort(f[0], f[1].toInt()) }
        val outs = if (lines[3].isEmpty()) emptyList() else lines[3].split('\t')
        val params = ArrayList<PDef>()
        for (l in lines.drop(4)) {
            if (l.isEmpty()) continue
            val f = l.split('\t')
            params.add(PDef(params.size, f[0], f[1].toFloat(), f[2].toInt(), f[3] == "1", if (f.size > 4 && f[4].isNotEmpty()) f[4].split('|') else emptyList()))
        }
        return MDef(index, h[0], h[1], h[2], h[3].toInt(), h[4].toInt(), h[5] == "1", lines[1], ins, outs, params)
    }
}

// ====================================================================== the patch
class PNode(val id: Int, val type: Int, var voice: Boolean, var x: Float, var y: Float, val v: FloatArray) {
    val def get() = Defs[type]
    /** true until the user picks V or G themselves; then the app may move it to the global zone on its own */
    var autoZone = true
    /** Sampler: file in the app's samples folder, and the name to show */
    var sampleFile: String? = null
    var sampleName: String? = null
    /** colour chosen by the user, 0 = category colour */
    var color = 0
    val colour get() = if (color != 0) color else Defs.colour(def.cat)
}

/** modules whose unpatched inputs follow the note (pitch, gate, per-note triggers), so they mean something per voice */
private val NOTE_AWARE = setOf("vco", "core", "env", "func", "lpg", "vcf", "comb", "seq", "hold", "lfo", "pan")

data class Cable(val src: Int, val so: Int, val dst: Int, val di: Int)

/** a Play page knob: a parameter of a module */
data class Quick(val node: Int, val param: Int)

class Patch(var name: String) {
    val nodes = ArrayList<PNode>()
    val cables = ArrayList<Cable>()
    val quick = ArrayList<Quick>()
    var voices = 8
    var glide = 0f          // seconds
    var category = ""       // factory presets: the type they're listed under
    private var nextId = 1

    fun node(id: Int) = nodes.firstOrNull { it.id == id }

    fun add(key: String, x: Float, y: Float, voice: Boolean? = null): PNode {
        val d = Defs.byKey(key) ?: throw IllegalArgumentException("no module $key")
        val n = PNode(nextId++, d.index, voice ?: d.defaultVoice, x, y, FloatArray(d.params.size) { d.params[it].def })
        nodes.add(n)
        return n
    }

    fun remove(n: PNode) {
        nodes.remove(n)
        cables.removeAll { it.src == n.id || it.dst == n.id }
        quick.removeAll { it.node == n.id }
    }

    /** connect, replacing whatever was in that input */
    fun connect(src: Int, so: Int, dst: Int, di: Int) {
        cables.removeAll { it.dst == dst && it.di == di }
        cables.add(Cable(src, so, dst, di))
    }

    fun cableInto(dst: Int, di: Int) = cables.firstOrNull { it.dst == dst && it.di == di }

    /**
     * A voice module fed only by global modules (e.g. a wavefolder after the reverb) would only run while notes are
     * held, and would get the global signal once per voice. Move such modules to the global zone, unless they follow
     * the note themselves or the user chose the zone. Returns the modules that moved.
     */
    fun autoZones(): List<PNode> {
        val moved = ArrayList<PNode>()
        var changed = true
        while (changed) {
            changed = false
            for (n in nodes) {
                if (!n.voice || !n.autoZone || !n.def.canSwitchZone || n.def.key in NOTE_AWARE) continue
                val ins = cables.filter { it.dst == n.id }
                if (ins.isEmpty()) continue
                if (ins.all { c -> node(c.src)?.voice == false }) { n.voice = false; moved.add(n); changed = true }
            }
        }
        return moved
    }

    /** a voice module whose only sources are global (shown as a hint, it will only sound while notes are held) */
    fun fedOnlyByGlobal(n: PNode): Boolean {
        val ins = cables.filter { it.dst == n.id }
        return n.voice && ins.isNotEmpty() && ins.all { c -> node(c.src)?.voice == false }
    }

    fun set(n: PNode, p: Int, value: Float) { n.v[p] = value; Native.setParam(n.id, p, value) }

    // ---- engine sync
    fun sendGraph() {
        val ids = IntArray(nodes.size) { nodes[it].id }
        val types = IntArray(nodes.size) { nodes[it].type }
        val zones = IntArray(nodes.size) { if (nodes[it].voice) 1 else 0 }
        val cab = IntArray(cables.size * 4)
        for ((i, c) in cables.withIndex()) { cab[i * 4] = c.dst; cab[i * 4 + 1] = c.di; cab[i * 4 + 2] = c.src; cab[i * 4 + 3] = c.so }
        Native.setGraph(ids, types, zones, cab)
    }
    fun sendParams(n: PNode) { for (p in n.v.indices) Native.setParam(n.id, p, n.v[p]) }
    fun sendAll() {
        sendGraph()
        for (n in nodes) sendParams(n)
        Native.setVoices(voices)
        Native.setGlide(glide)
    }

    fun copy(): Patch = fromJson(toJson())

    // ---- JSON (modules by key, params and ports by name, so old patches survive new versions)
    fun toJson(): JSONObject {
        val o = JSONObject()
        o.put("name", name); o.put("category", category); o.put("voices", voices); o.put("glide", glide.toDouble()); o.put("version", 1)
        val ns = JSONArray()
        for (n in nodes) {
            val d = n.def
            val vals = JSONObject()
            for (p in d.params) vals.put(p.name, n.v[p.index].toDouble())
            ns.put(JSONObject().apply {
                put("id", n.id); put("key", d.key); put("voice", n.voice); put("auto", n.autoZone)
                n.sampleFile?.let { put("sample", it); put("sampleName", n.sampleName ?: it) }
                if (n.color != 0) put("color", n.color)
                put("x", n.x.toDouble()); put("y", n.y.toDouble()); put("values", vals)
            })
        }
        o.put("nodes", ns)
        val cs = JSONArray()
        for (c in cables) {
            val s = node(c.src) ?: continue
            val d = node(c.dst) ?: continue
            cs.put(JSONObject().apply { put("src", c.src); put("out", s.def.outs[c.so]); put("dst", c.dst); put("in", d.def.ins[c.di].name) })
        }
        o.put("cables", cs)
        val q = JSONArray()
        for (k in quick) {
            val n = node(k.node) ?: continue
            q.put(JSONObject().apply { put("node", k.node); put("param", n.def.params[k.param].name) })
        }
        o.put("quick", q)
        return o
    }

    companion object {
        fun fromJson(o: JSONObject): Patch {
            val p = Patch(o.optString("name", "Patch"))
            p.category = o.optString("category", "")
            p.voices = o.optInt("voices", 8).coerceIn(1, 8)
            p.glide = o.optDouble("glide", 0.0).toFloat()
            val ns = o.optJSONArray("nodes") ?: JSONArray()
            for (i in 0 until ns.length()) {
                val j = ns.getJSONObject(i)
                Migrate.node(j)
                val d = Defs.byKey(j.optString("key")) ?: continue
                val id = j.getInt("id")
                val n = PNode(id, d.index, j.optBoolean("voice", d.defaultVoice), j.optDouble("x", 0.0).toFloat(), j.optDouble("y", 0.0).toFloat(),
                    FloatArray(d.params.size) { d.params[it].def })
                n.autoZone = j.optBoolean("auto", true)
                n.color = j.optInt("color", 0)
                if (j.has("sample")) { n.sampleFile = j.optString("sample"); n.sampleName = j.optString("sampleName", n.sampleFile) }
                if (!d.canSwitchZone) n.voice = d.defaultVoice
                j.optJSONObject("values")?.let { vals -> for (pd in d.params) if (vals.has(pd.name)) n.v[pd.index] = vals.getDouble(pd.name).toFloat() }
                p.nodes.add(n)
                p.nextId = maxOf(p.nextId, id + 1)
            }
            val cs = o.optJSONArray("cables") ?: JSONArray()
            for (i in 0 until cs.length()) {
                val j = cs.getJSONObject(i)
                Migrate.cable(j, ns)
                val s = p.node(j.optInt("src")) ?: continue
                val d = p.node(j.optInt("dst")) ?: continue
                val so = s.def.outs.indexOf(j.optString("out"))
                val di = d.def.ins.indexOfFirst { it.name == j.optString("in") }
                if (so >= 0 && di >= 0) p.connect(s.id, so, d.id, di)
            }
            val q = o.optJSONArray("quick") ?: JSONArray()
            for (i in 0 until q.length()) {
                val j = q.getJSONObject(i)
                val n = p.node(j.optInt("node")) ?: continue
                val pi = n.def.params.indexOfFirst { it.name == j.optString("param") }
                if (pi >= 0) p.quick.add(Quick(n.id, pi))
            }
            return p
        }

        fun blank(): Patch {
            val p = Patch("Empty")
            p.add("touch", 40f, 120f)
            p.add("output", 900f, 120f)
            return p
        }
    }
}

// ====================================================================== play grid settings
class PlaySettings {
    var root = 0
    var octave = 3
    var scale = 1
    var custom: Scale? = null
    var cols = 6
    var rows = 4
    var rowStep = 3
    var slide = 0              // 0 lock to cell, 1 glide pitch, 2 retrigger
    var tilt = false
    var touchVel = true
    var pressSens = 0.5f
    var dubMode = false        // tape pads on the Play page: tapping a playing loop overdubs instead of muting

    val currentScale: Scale get() = if (scale < 0) (custom ?: Scale.all[0]) else Scale.all[scale.coerceIn(0, Scale.all.size - 1)]

    fun toJson() = JSONObject().apply {
        put("root", root); put("octave", octave); put("scale", scale); put("cols", cols); put("rows", rows)
        put("rowStep", rowStep); put("slide", slide); put("tilt", tilt); put("touchVel", touchVel); put("pressSens", pressSens.toDouble())
        put("dubMode", dubMode)
        custom?.let { put("custom", it.toJson()) }
    }

    companion object {
        fun fromJson(o: JSONObject) = PlaySettings().apply {
            root = o.optInt("root", 0); octave = o.optInt("octave", 3); scale = o.optInt("scale", 1)
            cols = o.optInt("cols", 6); rows = o.optInt("rows", 4); rowStep = o.optInt("rowStep", 3)
            slide = o.optInt("slide", 0); tilt = o.optBoolean("tilt", false); touchVel = o.optBoolean("touchVel", true)
            pressSens = o.optDouble("pressSens", 0.5).toFloat(); dubMode = o.optBoolean("dubMode", false)
            custom = o.optJSONObject("custom")?.let { Scale.fromJson(it) }
            if (scale < 0 && custom == null) scale = 1
        }
    }
}

// ====================================================================== tape settings (the audio itself is saved separately)
class TapeSettings {
    val g = floatArrayOf(0f, 120f, 2f, 0f, 2f, 0f, 0.2f, 0.15f, 0.2f, 0.1f, 0.8f, 1f, 1f, 1f, 2f)
    val slot = Array(T.SLOTS) { floatArrayOf(0.8f, 0.5f, 0f, 0f, 1f, 0f, 1f, 2f, 0.1f, 0f, 1f) }
    var inputOn = false

    fun setG(p: Int, v: Float) { g[p] = v; Native.tapeParam(p, v) }
    fun setS(s: Int, p: Int, v: Float) { slot[s][p] = v; Native.slotParam(s, p, v) }
    fun sendAll() {
        for (i in g.indices) Native.tapeParam(i, g[i])
        for (s in 0 until T.SLOTS) for (p in 0 until T.SP_COUNT) Native.slotParam(s, p, slot[s][p])
    }

    fun toJson() = JSONObject().apply {
        put("g", JSONArray().apply { g.forEach { put(it.toDouble()) } })
        put("slots", JSONArray().apply { slot.forEach { s -> put(JSONArray().apply { s.forEach { put(it.toDouble()) } }) } })
        put("inputOn", inputOn)
    }

    companion object {
        fun fromJson(o: JSONObject) = TapeSettings().apply {
            o.optJSONArray("g")?.let { a -> for (i in 0 until minOf(a.length(), g.size)) g[i] = a.getDouble(i).toFloat() }
            o.optJSONArray("slots")?.let { a ->
                for (s in 0 until minOf(a.length(), T.SLOTS)) {
                    val b = a.getJSONArray(s)
                    for (i in 0 until minOf(b.length(), T.SP_COUNT)) slot[s][i] = b.getDouble(i).toFloat()
                }
            }
            inputOn = o.optBoolean("inputOn", false)
        }
    }
}


/**
 * The built-in Tape Delay and Reverb were replaced by Airwindows TapeDelay2 and Galactic.
 * Saved patches that used them are converted when they load (closest settings, same cables).
 */
object Migrate {
    private val keys = mapOf("delay" to "aw.TapeDelay2", "reverb" to "aw.Galactic")
    private val names = mapOf(
        "delay" to mapOf("Time" to "Time", "Feedback" to "Regen", "Tone" to "Freq", "Wow" to "Flutter", "Mix" to "Dry/Wet",
            "Time CV" to "Time CV", "Feedback CV" to "Regen CV"),
        "reverb" to mapOf("Size" to "Bigness", "Mix" to "Dry/Wet"))
    private val ports = mapOf("delay" to mapOf("Fb" to "Regen"), "reverb" to emptyMap<String, String>())

    fun node(j: JSONObject) {
        val old = j.optString("key")
        val nk = keys[old] ?: return
        j.put("key", nk)
        val vals = j.optJSONObject("values") ?: return
        val out = JSONObject()
        for ((a, b) in names[old]!!) if (vals.has(a)) out.put(b, vals.get(a))
        if (old == "reverb" && vals.has("Damp")) out.put("Brightness", 1.0 - vals.getDouble("Damp"))
        j.put("values", out)
        j.put("migratedFrom", old)
    }

    fun cable(c: JSONObject, nodes: JSONArray) {
        val dst = c.optInt("dst")
        for (i in 0 until nodes.length()) {
            val n = nodes.getJSONObject(i)
            if (n.optInt("id") != dst) continue
            val old = n.optString("migratedFrom")
            if (old.isEmpty()) return
            ports[old]?.get(c.optString("in"))?.let { c.put("in", it) }
        }
    }
}
