package com.tinyworkshop.app

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.roundToInt

/** A scale as cents above the root (first entry 0) plus the period (1200 = octave). */
class Scale(val name: String, val cents: FloatArray, val period: Float = 1200f) {
    val size get() = cents.size
    val is12 get() = period == 1200f && cents.all { abs(it / 100f - (it / 100f).roundToInt()) < 0.01f }

    /** pitch in semitones above the root for any scale degree (negative degrees allowed) */
    fun semis(degree: Int): Float {
        val n = cents.size
        val oct = Math.floorDiv(degree, n)
        val d = Math.floorMod(degree, n)
        return (oct * period + cents[d]) / 100f
    }

    fun toJson() = JSONObject().apply {
        put("name", name); put("period", period.toDouble())
        put("cents", JSONArray().apply { cents.forEach { put(it.toDouble()) } })
    }

    companion object {
        fun fromJson(o: JSONObject): Scale {
            val a = o.getJSONArray("cents")
            return Scale(o.optString("name", "Custom"), FloatArray(a.length()) { a.getDouble(it).toFloat() }, o.optDouble("period", 1200.0).toFloat())
        }

        private fun ratioCents(r: Double) = (1200.0 * ln(r) / ln(2.0)).toFloat()

        /**
         * Parses a Scala .scl file: description line, note count, then one pitch per line
         * (cents if it contains a '.', otherwise a ratio like 3/2 or 2). The last pitch is the period.
         */
        fun parseScala(text: String, fallbackName: String): Scale {
            val lines = text.lines().map { it.trim() }.filter { !it.startsWith("!") }
            if (lines.size < 2) throw IllegalArgumentException("not a Scala file")
            val desc = lines[0].ifEmpty { fallbackName }
            val count = lines[1].split(Regex("\\s+"))[0].toInt()
            val pitches = ArrayList<Float>()
            for (l in lines.drop(2)) {
                if (pitches.size >= count) break
                if (l.isEmpty()) continue
                val tok = l.split(Regex("\\s+"))[0]
                val c = when {
                    tok.contains('.') -> tok.toFloat()
                    tok.contains('/') -> { val (a, b) = tok.split('/'); ratioCents(a.toDouble() / b.toDouble()) }
                    else -> ratioCents(tok.toDouble())
                }
                pitches.add(c)
            }
            if (pitches.isEmpty()) throw IllegalArgumentException("no pitches")
            val period = pitches.last()
            val cents = floatArrayOf(0f) + pitches.dropLast(1).toFloatArray()
            return Scale(desc.take(40), cents, period)
        }

        private fun st(name: String, vararg s: Int) = Scale(name, FloatArray(s.size) { s[it] * 100f })
        private fun ratios(name: String, vararg r: Double) = Scale(name, FloatArray(r.size) { ratioCents(r[it]) })
        private fun edo(n: Int) = Scale("$n-EDO", FloatArray(n) { it * 1200f / n })

        val all: List<Scale> = listOf(
            st("Chromatic", 0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11),
            st("Major", 0, 2, 4, 5, 7, 9, 11),
            st("Minor", 0, 2, 3, 5, 7, 8, 10),
            st("Dorian", 0, 2, 3, 5, 7, 9, 10),
            st("Phrygian", 0, 1, 3, 5, 7, 8, 10),
            st("Lydian", 0, 2, 4, 6, 7, 9, 11),
            st("Mixolydian", 0, 2, 4, 5, 7, 9, 10),
            st("Major pent", 0, 2, 4, 7, 9),
            st("Minor pent", 0, 3, 5, 7, 10),
            st("Hirajoshi", 0, 2, 3, 7, 8),
            st("Whole tone", 0, 2, 4, 6, 8, 10),
            ratios("Just major", 1.0, 9.0 / 8, 5.0 / 4, 4.0 / 3, 3.0 / 2, 5.0 / 3, 15.0 / 8),
            ratios("Harmonic 8-16", 1.0, 9.0 / 8, 10.0 / 8, 11.0 / 8, 12.0 / 8, 13.0 / 8, 14.0 / 8, 15.0 / 8),
            Scale("Slendro", floatArrayOf(0f, 231f, 474f, 717f, 955f)),
            Scale("Pelog", floatArrayOf(0f, 120f, 270f, 540f, 670f, 785f, 950f)),
            edo(19), edo(22), edo(24)
        )
    }
}
