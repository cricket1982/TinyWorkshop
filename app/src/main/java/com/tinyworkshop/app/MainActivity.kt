package com.tinyworkshop.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Surface
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.EditText
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import kotlin.concurrent.thread
import kotlin.math.abs

class MainActivity : Activity(), SensorEventListener {

    var patch: Patch = Patch("Init")
    var playSet = PlaySettings()
    var tapeSet = TapeSettings()
    val status = FloatArray(St.N)
    /** bumped whenever a slot's audio may have changed (waveform refresh, saving) */
    val slotVersion = IntArray(T.SLOTS)
    private val savedVersion = IntArray(T.SLOTS) { -1 }
    private lateinit var view: WorkshopView
    private val ui = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            Native.status(status)
            for (k in 0 until T.SLOTS) {
                val st = status[St.SLOT0 + k * St.SLOT_N].toInt()
                if (st == T.REC || st == T.DUB) slotVersion[k]++
            }
            view.invalidate()
            ui.postDelayed(this, 33)
        }
    }
    private val patchDir by lazy { File(filesDir, "patches").apply { mkdirs() } }
    private val tapeDir by lazy { File(filesDir, "tape").apply { mkdirs() } }
    private val autosave by lazy { File(filesDir, "autosave.json") }
    @Volatile private var saving = false

    // tilt
    private var sensors: SensorManager? = null
    private var tiltX0 = 0f
    private var tiltY0 = 0f
    private var calibrate = true
    var tiltNow = floatArrayOf(0f, 0f)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        Native.start()
        thread { Native.warmup() }
        try {
            if (autosave.exists()) {
                val o = JSONObject(autosave.readText())
                o.optJSONObject("patch")?.let { patch = Patch.fromJson(it) }
                o.optJSONObject("play")?.let { playSet = PlaySettings.fromJson(it) }
                o.optJSONObject("tape")?.let { tapeSet = TapeSettings.fromJson(it) }
            } else patch = Factory.all[0].copy()
        } catch (_: Exception) { patch = Factory.all[0].copy() }
        if (patch.nodes.isEmpty()) patch = Factory.all[0].copy()
        patch.autoZones()
        patch.sendAll()
        sendSamples()
        resetHistory()
        tapeSet.sendAll()
        if (tapeSet.inputOn) {
            if (hasMic()) { if (!Native.setInput(true)) tapeSet.inputOn = false } else tapeSet.inputOn = false
        }
        loadTape()
        sensors = getSystemService(Context.SENSOR_SERVICE) as SensorManager?
        view = WorkshopView(this)
        setContentView(view)
        hideSystemBars()
    }

    override fun onResume() {
        super.onResume()
        hideSystemBars()
        if (playSet.tilt) startTilt()
        ui.post(ticker)
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(ticker)
        stopTilt()
        view.releaseAll()
        saveState()
        saveTape()
    }

    override fun onDestroy() { super.onDestroy(); if (isFinishing) Native.stop() }
    override fun onWindowFocusChanged(hasFocus: Boolean) { super.onWindowFocusChanged(hasFocus); if (hasFocus) hideSystemBars() }

    private fun saveState() {
        try {
            autosave.writeText(JSONObject().apply {
                put("patch", patch.toJson()); put("play", playSet.toJson()); put("tape", tapeSet.toJson())
            }.toString())
        } catch (_: Exception) {}
    }

    @Suppress("DEPRECATION")
    private fun hideSystemBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.insetsController?.let {
                it.hide(WindowInsets.Type.systemBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
        }
    }

    // ------------------------------------------------------------------ patch editing
    fun setParam(n: PNode, p: Int, v: Float) { patch.set(n, p, v); view.invalidate() }

    fun graphChanged(sendParamsOf: PNode? = null) {
        val moved = patch.autoZones()
        if (moved.isNotEmpty()) toast(moved.joinToString { it.def.name } + " moved to global: it comes after a global module")
        patch.sendGraph()
        sendParamsOf?.let { patch.sendParams(it) }
        commit()
        view.invalidate()
    }

    // ------------------------------------------------------------------ patch undo / redo (snapshots of the patch)
    private val undoStack = ArrayList<String>()
    private val redoStack = ArrayList<String>()
    private var lastJson = ""
    val canUndo get() = undoStack.isNotEmpty()
    val canRedo get() = redoStack.isNotEmpty()

    /** remember the patch as it is now (call after each finished edit) */
    fun commit() {
        val j = patch.toJson().toString()
        if (j == lastJson) return
        if (lastJson.isNotEmpty()) { undoStack.add(lastJson); if (undoStack.size > 80) undoStack.removeAt(0) }
        redoStack.clear()
        lastJson = j
    }

    private fun resetHistory() { undoStack.clear(); redoStack.clear(); lastJson = patch.toJson().toString() }

    fun undo() {
        commit()
        if (undoStack.isEmpty()) return
        redoStack.add(lastJson)
        restore(undoStack.removeAt(undoStack.size - 1))
    }

    fun redo() {
        if (redoStack.isEmpty()) return
        undoStack.add(lastJson)
        restore(redoStack.removeAt(redoStack.size - 1))
    }

    private fun restore(j: String) {
        val samples = patch.nodes.associate { it.id to it.sampleFile }
        patch = Patch.fromJson(JSONObject(j))
        patch.sendAll()
        for (n in patch.nodes) if (n.sampleFile != null && samples[n.id] != n.sampleFile) sendSample(n)
        lastJson = j
        view.invalidate()
    }

    fun voicesMenu() {
        val items = listOf("Mono (1 voice, legato)") + (2..8).map { "$it voices" }
        pick("Voices", items) { i -> patch.voices = i + 1; Native.setVoices(patch.voices) }
    }

    fun glideMenu() {
        val ms = listOf(0, 20, 50, 100, 200, 400, 800)
        pick("Glide (pitch slides between notes)", ms.map { if (it == 0) "Off" else "$it ms" }) { i -> patch.glide = ms[i] / 1000f; Native.setGlide(patch.glide) }
    }

    fun help(d: MDef) {
        val zone = when (d.zone) {
            MDef.Z_VOICE_ONLY -> "Always per voice."
            MDef.Z_GLOBAL_ONLY -> "Always global."
            else -> "Can run per voice (V) or once for everything (G): tap the badge in its title bar."
        }
        val ins = if (d.ins.isEmpty()) "–" else d.ins.joinToString(", ") { it.name + if (it.mod >= 0) " (CV, with depth knob)" else "" }
        val outs = if (d.outs.isEmpty()) "–" else d.outs.joinToString(", ")
        dialog().setTitle(d.name).setMessage("${d.help}\n\nInputs: $ins\nOutputs: $outs\n\n$zone").setPositiveButton("OK", null).show()
    }

    // ------------------------------------------------------------------ samples (Sampler module)
    private val sampleDir by lazy { File(filesDir, "samples").apply { mkdirs() } }
    private val peakCache = HashMap<String, FloatArray>()
    private var pendingSampleNode = -1

    fun samplePeaks(n: PNode): FloatArray? = n.sampleFile?.let { peakCache[it] }

    fun sampleMenu(n: PNode) {
        val items = ArrayList<String>()
        val acts = ArrayList<() -> Unit>()
        items.add("Load WAV…"); acts.add {
            pendingSampleNode = n.id
            val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "audio/*" }
            try { startActivityForResult(i, REQ_SAMPLE) } catch (e: Exception) { toast("No file picker available") }
        }
        val loops = (0 until T.SLOTS).filter { status[St.SLOT0 + it * St.SLOT_N].toInt() == T.PLAY }
        if (loops.isNotEmpty()) { items.add("Use a tape loop…"); acts.add {
            pick("Which loop?", loops.map { "Loop ${it + 1}" }) { i ->
                val (l, r) = readSlot(loops[i]) ?: return@pick
                storeSample(n, "Tape loop ${loops[i] + 1}", l, r, Native.sampleRate())
            }
        } }
        if (n.sampleFile != null) { items.add("Remove sample"); acts.add {
            n.sampleFile = null; n.sampleName = null
            Native.setSample(n.id, null, null, 0, Native.sampleRate())
        } }
        pick("Sampler ${n.id}", items) { acts[it]() }
    }

    private fun peaksOf(l: FloatArray, r: FloatArray): FloatArray {
        val bins = 300
        val pk = FloatArray(bins * 2)
        if (l.isEmpty()) return pk
        for (i in l.indices) {
            val b = (i.toLong() * bins / l.size).toInt()
            val v = (l[i] + r[i]) * 0.5f
            if (v > pk[b * 2]) pk[b * 2] = v
            if (-v > pk[b * 2 + 1]) pk[b * 2 + 1] = -v
        }
        return pk
    }

    /** save the audio in the app's samples folder, then give it to the node */
    private fun storeSample(n: PNode, name: String, l: FloatArray, r: FloatArray, sr: Int) {
        thread {
            try {
                val file = "s${System.currentTimeMillis()}.raw"
                DataOutputStream(File(sampleDir, file).outputStream().buffered(1 shl 16)).use { o ->
                    o.writeInt(sr); o.writeInt(l.size)
                    for (v in l) o.writeFloat(v)
                    for (v in r) o.writeFloat(v)
                }
                val pk = peaksOf(l, r)
                ui.post {
                    peakCache[file] = pk
                    n.sampleFile = file; n.sampleName = name
                    Native.setSample(n.id, l, r, l.size, sr)
                    view.invalidate()
                }
            } catch (e: Exception) { ui.post { toast("Couldn't store the sample: ${e.message}") } }
        }
    }

    /** load a node's sample from its file into the engine (background) */
    fun sendSample(n: PNode) {
        val file = n.sampleFile ?: return
        val id = n.id
        thread {
            try {
                DataInputStream(File(sampleDir, file).inputStream().buffered(1 shl 16)).use { inp ->
                    val sr = inp.readInt(); val len = inp.readInt()
                    val l = FloatArray(len); val r = FloatArray(len)
                    for (i in 0 until len) l[i] = inp.readFloat()
                    for (i in 0 until len) r[i] = inp.readFloat()
                    val pk = peaksOf(l, r)
                    ui.post { peakCache[file] = pk; Native.setSample(id, l, r, len, sr); view.invalidate() }
                }
            } catch (e: Exception) { ui.post { toast("Sample missing for Sampler $id") } }
        }
    }

    private fun sendSamples() { for (n in patch.nodes) if (n.sampleFile != null) sendSample(n) }

    // ------------------------------------------------------------------ dialogs
    private fun dialog() = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)

    fun pick(title: String, items: List<String>, onPick: (Int) -> Unit) {
        dialog().setTitle(title).setItems(items.toTypedArray()) { _, i -> onPick(i); commit(); view.invalidate() }.show()
    }

    fun ask(title: String, initial: String, onOk: (String) -> Unit) {
        val e = EditText(this).apply { setText(initial); inputType = InputType.TYPE_CLASS_TEXT; setSelectAllOnFocus(true) }
        dialog().setTitle(title).setView(e)
            .setPositiveButton("OK") { _, _ -> val s = e.text.toString().trim(); if (s.isNotEmpty()) onOk(s); view.invalidate() }
            .setNegativeButton("Cancel", null).show()
    }

    fun confirm(title: String, yes: String, onYes: () -> Unit) {
        dialog().setTitle(title).setPositiveButton(yes) { _, _ -> onYes(); view.invalidate() }.setNegativeButton("Cancel", null).show()
    }

    fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    // ------------------------------------------------------------------ patches
    private fun userPatches(): List<File> = (patchDir.listFiles { f -> f.name.endsWith(".json") } ?: arrayOf()).sortedBy { it.name.lowercase() }
    private fun safeName(s: String) = s.replace(Regex("[^A-Za-z0-9 _.-]"), "_").take(40)

    fun load(p: Patch) {
        view.releaseAll()
        Native.panic()
        patch = p.copy()
        patch.autoZones()
        patch.sendAll()
        sendSamples()
        resetHistory()
        view.patchPage.refit()
        view.invalidate()
    }

    /** presets by type, your saved patches, and save / delete / empty */
    fun patchMenu() {
        val user = userPatches()
        val cats = Factory.categories.filter { c -> Factory.all.any { it.category == c } }
        val items = ArrayList<String>()
        val acts = ArrayList<() -> Unit>()
        if (user.isNotEmpty()) { items.add("★ My patches (${user.size})"); acts.add { userPatchMenu(user) } }
        for (c in cats) {
            val list = Factory.all.filter { it.category == c }
            items.add("$c (${list.size})")
            acts.add { pick(c, list.map { it.name }) { i -> load(list[i]) } }
        }
        items.add("💾 Save current patch as…"); acts.add {
            ask("Save patch as", patch.name) { n ->
                patch.name = n
                try { File(patchDir, safeName(n) + ".json").writeText(patch.toJson().toString(2)); toast("Saved \"$n\" in My patches") }
                catch (e: Exception) { toast("Save failed: ${e.message}") }
            }
        }
        items.add("Empty patch"); acts.add { load(Patch.blank()) }
        dialog().setTitle("Patches").setItems(items.toTypedArray()) { _, i -> acts[i](); view.invalidate() }.show()
    }

    private fun userPatchMenu(user: List<File>) {
        val names = user.map { it.name.removeSuffix(".json") }
        dialog().setTitle("My patches")
            .setItems(names.toTypedArray()) { _, i ->
                try { load(Patch.fromJson(JSONObject(user[i].readText()))) } catch (e: Exception) { toast("Could not load: ${e.message}") }
            }
            .setNeutralButton("Delete…") { _, _ ->
                pick("Delete which patch?", names) { j -> confirm("Delete \"${names[j]}\"?", "Delete") { user[j].delete() } }
            }
            .setNegativeButton("Back") { _, _ -> patchMenu() }
            .show()
    }

    // ------------------------------------------------------------------ tape
    fun tapeCmd(cmd: Int, slot: Int) {
        if (cmd == T.C_REC) {
            val st = status[St.SLOT0 + slot * St.SLOT_N].toInt()
            if (st == T.EMPTY && status[St.DEFINING] > 0.5f && status[St.SLOT0 + slot * St.SLOT_N + St.S_DEFINING] < 0.5f) {
                toast("Finish the first loop first: tap its REC to set the length")
                return
            }
        }
        Native.tapeCmd(cmd, slot)
        if (cmd == T.C_CLEARALL) for (k in 0 until T.SLOTS) slotVersion[k]++ else if (slot in 0 until T.SLOTS) slotVersion[slot]++
        view.invalidate()
    }

    fun slotMenu(k: Int) {
        val b = St.SLOT0 + k * St.SLOT_N
        val st = status[b].toInt()
        val sp = tapeSet.slot[k]
        val items = ArrayList<String>()
        val acts = ArrayList<() -> Unit>()
        fun add(s: String, a: () -> Unit) { items.add(s); acts.add(a) }
        add(if (st == T.REC) "Stop recording" else "Record a new take") { tapeCmd(T.C_REC, k) }
        if (st == T.PLAY || st == T.DUB) add(if (st == T.DUB) "Stop overdub" else "Overdub") { tapeCmd(T.C_DUB, k) }
        if (status[b + St.S_UNDO] > 0.5f && st != T.REC && st != T.DUB) add("Undo") { tapeCmd(T.C_UNDO, k) }
        if (st == T.PLAY) {
            add("Copy to slot…") { pick("Copy loop ${k + 1} to", (1..T.SLOTS).filter { it != k + 1 }.map { "Slot $it" }) { i -> copySlot(k, if (i >= k) i + 1 else i) } }
            add("Normalize") { normalize(k) }
            add("Export WAV…") { exportSlot(k) }
        }
        if (st == T.PLAY) add("Edit audio (silence, fade, reverse, copy…)") { view.tapePage.openEditor(k) }
        add("Import WAV…") { importSlot(k) }
        add("Reset edits (trim, nudge, speed, reverse)") {
            tapeSet.setS(k, T.START, 0f); tapeSet.setS(k, T.END, 1f); tapeSet.setS(k, T.NUDGE, 0f)
            tapeSet.setS(k, T.SPEED, 1f); tapeSet.setS(k, T.REV, 0f)
        }
        val fades = listOf(0f, 0.02f, 0.1f, 0.3f, 1f)
        add("Edge fade: ${(sp[T.FADE] * 50).toInt()} ms") { pick("Fade at the loop edges", fades.map { "${(it * 50).toInt()} ms" }) { i -> tapeSet.setS(k, T.FADE, fades[i]) } }
        add(if (sp[T.MAIN] > 0.5f) "Play only into the patch (Tape Out)" else "Play to the main output") { tapeSet.setS(k, T.MAIN, if (sp[T.MAIN] > 0.5f) 0f else 1f) }
        if (st != T.EMPTY) add("Clear") { tapeCmd(T.C_CLEAR, k) }
        pick("Loop ${k + 1}", items) { acts[it]() }
    }

    fun readSlot(k: Int): Pair<FloatArray, FloatArray>? {
        val len = status[St.SLOT0 + k * St.SLOT_N + St.S_LEN].toInt()
        if (len <= 0) return null
        val l = FloatArray(len); val r = FloatArray(len)
        val nl = Native.tapeRead(k, 0, 0, len, l)
        Native.tapeRead(k, 1, 0, len, r)
        return if (nl <= 0) null else Pair(l, r)
    }

    private fun copySlot(from: Int, to: Int) {
        val (l, r) = readSlot(from) ?: return
        for (p in 0 until T.SP_COUNT) tapeSet.setS(to, p, tapeSet.slot[from][p])
        Native.tapeFill(to, l, r, l.size, -1f)
        slotVersion[to]++
        toast("Copied loop ${from + 1} to slot ${to + 1}")
    }

    private fun normalize(k: Int) {
        val (l, r) = readSlot(k) ?: return
        var pk = 1e-6f
        for (i in l.indices) pk = maxOf(pk, abs(l[i]), abs(r[i]))
        val g = 0.9f / pk
        for (i in l.indices) { l[i] *= g; r[i] *= g }
        Native.tapeFill(k, l, r, l.size, -1f)
        slotVersion[k]++
        toast("Loop ${k + 1}: %+.1f dB".format(20 * kotlin.math.log10(g)))
    }

    private var pendingSlot = 0

    private fun exportSlot(k: Int) {
        pendingSlot = k
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE); type = "audio/wav"
            putExtra(Intent.EXTRA_TITLE, "TinyWorkshop loop ${k + 1}.wav")
        }
        try { startActivityForResult(i, REQ_EXPORT) } catch (e: Exception) { toast("No file picker available") }
    }

    private fun importSlot(k: Int) {
        pendingSlot = k
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "audio/*" }
        try { startActivityForResult(i, REQ_IMPORT) } catch (e: Exception) { toast("No file picker available") }
    }

    /** the part you hear: the trimmed region, reversed if REV is on */
    private fun renderRegion(k: Int): Pair<FloatArray, FloatArray>? {
        val (l, r) = readSlot(k) ?: return null
        val sp = tapeSet.slot[k]
        val a = (sp[T.START] * l.size).toInt().coerceIn(0, l.size - 1)
        val b = (sp[T.END] * l.size).toInt().coerceIn(a + 1, l.size)
        var oL = l.copyOfRange(a, b); var oR = r.copyOfRange(a, b)
        if (sp[T.REV] > 0.5f) { oL = oL.reversedArray(); oR = oR.reversedArray() }
        return Pair(oL, oR)
    }

    // ------------------------------------------------------------------ tape persistence (raw float files in app storage)
    private fun saveTape() {
        if (saving) return
        val snap = status.copyOf()
        val dirty = (0 until T.SLOTS).filter { savedVersion[it] != slotVersion[it] }
        if (dirty.isEmpty()) return
        val versions = slotVersion.copyOf()
        saving = true
        thread {
            try {
                val meta = JSONArray()
                for (k in 0 until T.SLOTS) {
                    val b = St.SLOT0 + k * St.SLOT_N
                    val st = snap[b].toInt()
                    val len = snap[b + St.S_LEN].toInt()
                    val f = File(tapeDir, "slot$k.raw")
                    val has = (st == T.PLAY || st == T.DUB) && len > 0
                    meta.put(JSONObject().apply { put("len", if (has) len else 0); put("phase", snap[b + St.S_PHASE].toDouble()) })
                    if (k !in dirty) continue
                    if (!has) { f.delete(); savedVersion[k] = versions[k]; continue }
                    DataOutputStream(f.outputStream().buffered(1 shl 16)).use { o ->
                        val buf = FloatArray(1 shl 15)
                        for (ch in 0..1) {
                            var pos = 0
                            while (pos < len) {
                                val got = Native.tapeRead(k, ch, pos, minOf(buf.size, len - pos), buf)
                                if (got <= 0) break
                                for (i in 0 until got) o.writeFloat(buf[i])
                                pos += got
                            }
                            while (pos < len) { o.writeFloat(0f); pos++ }
                        }
                    }
                    savedVersion[k] = versions[k]
                }
                File(tapeDir, "meta.json").writeText(JSONObject().put("sr", Native.sampleRate()).put("slots", meta).toString())
            } catch (_: Exception) {
            } finally { saving = false }
        }
    }

    private fun loadTape() {
        val mf = File(tapeDir, "meta.json")
        if (!mf.exists()) return
        thread {
            try {
                val o = JSONObject(mf.readText())
                val sr = o.optInt("sr", Native.sampleRate())
                val slots = o.getJSONArray("slots")
                for (k in 0 until minOf(T.SLOTS, slots.length())) {
                    val m = slots.getJSONObject(k)
                    val len = m.optInt("len", 0)
                    val f = File(tapeDir, "slot$k.raw")
                    if (len <= 0 || !f.exists() || f.length() < len * 8L) continue
                    val l = FloatArray(len); val r = FloatArray(len)
                    DataInputStream(f.inputStream().buffered(1 shl 16)).use { inp ->
                        for (i in 0 until len) l[i] = inp.readFloat()
                        for (i in 0 until len) r[i] = inp.readFloat()
                    }
                    val cap = Native.tapeCapacity()
                    val rl = Wav.resample(l, sr, Native.sampleRate(), cap)
                    val rr = Wav.resample(r, sr, Native.sampleRate(), cap)
                    Native.tapeFill(k, rl, rr, rl.size, -1f)   // every loop sits on the shared grid
                    savedVersion[k] = slotVersion[k]
                }
            } catch (_: Exception) {}
        }
    }

    // ------------------------------------------------------------------ input
    private fun hasMic() = Build.VERSION.SDK_INT < 23 || checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    fun setInput(on: Boolean) {
        if (on && !hasMic()) { requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC); return }
        val ok = Native.setInput(on)
        tapeSet.inputOn = on && ok
        if (on && !ok) toast("Couldn't open the audio input")
        view.invalidate()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_MIC) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) setInput(true)
            else toast("Recording from the input needs the microphone permission")
        }
    }

    // ------------------------------------------------------------------ files
    fun openScala() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "*/*" }
        try { startActivityForResult(i, REQ_SCALA) } catch (e: Exception) { toast("No file picker available") }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        when (requestCode) {
            REQ_SCALA -> try {
                val text = contentResolver.openInputStream(uri)!!.bufferedReader().use { it.readText() }
                val sc = Scale.parseScala(text, uri.lastPathSegment ?: "Scala")
                playSet.custom = sc
                playSet.scale = -1
                toast("Loaded ${sc.name} (${sc.size} notes)")
            } catch (e: Exception) { toast("Not a Scala file: ${e.message}") }
            REQ_SAMPLE -> {
                val n = patch.node(pendingSampleNode) ?: return
                val name = (uri.lastPathSegment ?: "sample").substringAfterLast('/').substringAfterLast(':')
                thread {
                    try {
                        val a = contentResolver.openInputStream(uri)!!.use { Wav.read(it) }
                        val max = a.sr * 60
                        val l = if (a.l.size > max) a.l.copyOf(max) else a.l
                        val r = if (a.r.size > max) a.r.copyOf(max) else a.r
                        ui.post { storeSample(n, name, l, r, a.sr); if (a.l.size > max) toast("Sample cut to 60 s") }
                    } catch (e: Exception) { ui.post { toast("Couldn't read that file: ${e.message}") } }
                }
            }
            REQ_EXPORT -> {
                val k = pendingSlot
                val (l, r) = renderRegion(k) ?: run { toast("Nothing to export"); return }
                thread {
                    try {
                        contentResolver.openOutputStream(uri)!!.use { Wav.write(it, l, r, l.size, Native.sampleRate()) }
                        ui.post { toast("Exported loop ${k + 1}") }
                    } catch (e: Exception) { ui.post { toast("Export failed: ${e.message}") } }
                }
            }
            REQ_IMPORT -> {
                val k = pendingSlot
                thread {
                    try {
                        val a = contentResolver.openInputStream(uri)!!.use { Wav.read(it) }
                        val cap = Native.tapeCapacity()
                        val l = Wav.resample(a.l, a.sr, Native.sampleRate(), cap)
                        val r = Wav.resample(a.r, a.sr, Native.sampleRate(), cap)
                        ui.post {
                            tapeSet.setS(k, T.START, 0f); tapeSet.setS(k, T.END, 1f); tapeSet.setS(k, T.NUDGE, 0f)
                            Native.tapeFill(k, l, r, l.size, -1f)
                            slotVersion[k]++
                            val cut = a.l.size.toLong() * Native.sampleRate() / a.sr > cap
                            toast(if (cut) "Loaded (cut to 30 s)" else "Loaded into slot ${k + 1}")
                        }
                    } catch (e: Exception) { ui.post { toast("Couldn't read that file: ${e.message}") } }
                }
            }
        }
        view.invalidate()
    }

    // ------------------------------------------------------------------ tilt
    fun setTilt(on: Boolean) {
        playSet.tilt = on
        if (on) startTilt() else { stopTilt(); Native.setTilt(0f, 0f); tiltNow = floatArrayOf(0f, 0f) }
    }

    private fun startTilt() {
        val sm = sensors ?: return
        val s = sm.getDefaultSensor(Sensor.TYPE_GRAVITY) ?: sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return
        calibrate = true
        sm.registerListener(this, s, SensorManager.SENSOR_DELAY_GAME)
    }
    private fun stopTilt() { sensors?.unregisterListener(this) }

    @Suppress("DEPRECATION")
    override fun onSensorChanged(e: SensorEvent) {
        val ax = e.values[0]; val ay = e.values[1]
        val rot = if (Build.VERSION.SDK_INT >= 30) display?.rotation ?: 0 else windowManager.defaultDisplay.rotation
        val (sx, sy) = when (rot) {
            Surface.ROTATION_90 -> Pair(-ay, ax)
            Surface.ROTATION_180 -> Pair(-ax, -ay)
            Surface.ROTATION_270 -> Pair(ay, -ax)
            else -> Pair(ax, ay)
        }
        val tx = -sx / 9.81f
        val ty = sy / 9.81f
        if (calibrate) { tiltX0 = tx; tiltY0 = ty; calibrate = false }
        val x = ((tx - tiltX0) * 2f).coerceIn(-1f, 1f)
        val y = ((ty - tiltY0) * 2f).coerceIn(-1f, 1f)
        tiltNow = floatArrayOf(x, y)
        Native.setTilt(x, y)
    }
    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        dialog().setTitle("Quit TinyWorkshop?").setPositiveButton("Quit") { _, _ -> finish() }.setNegativeButton("Stay", null).show()
    }

    companion object {
        const val REQ_SCALA = 42; const val REQ_EXPORT = 43; const val REQ_IMPORT = 44; const val REQ_MIC = 45; const val REQ_SAMPLE = 46
    }
}
