package com.tinyworkshop.app

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Minimal WAV reading (PCM 8/16/24/32, float 32/64) and writing (16-bit stereo). */
object Wav {
    class Audio(val sr: Int, val l: FloatArray, val r: FloatArray)

    fun write(out: OutputStream, l: FloatArray, r: FloatArray, n: Int, sr: Int) {
        val data = n * 4
        val b = ByteBuffer.allocate(44 + data).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()); b.putInt(36 + data); b.put("WAVE".toByteArray())
        b.put("fmt ".toByteArray()); b.putInt(16); b.putShort(1); b.putShort(2); b.putInt(sr); b.putInt(sr * 4); b.putShort(4); b.putShort(16)
        b.put("data".toByteArray()); b.putInt(data)
        for (i in 0 until n) {
            b.putShort((l[i].coerceIn(-1f, 1f) * 32767f).toInt().toShort())
            b.putShort((r[i].coerceIn(-1f, 1f) * 32767f).toInt().toShort())
        }
        out.write(b.array())
        out.flush()
    }

    fun read(input: InputStream, maxBytes: Int = 200 shl 20): Audio {
        val bytes = ByteArrayOutputStream().use { bo ->
            val buf = ByteArray(1 shl 16)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) throw IllegalArgumentException("file is too big")
                bo.write(buf, 0, n)
            }
            bo.toByteArray()
        }
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        fun tag(): String { val a = ByteArray(4); b.get(a); return String(a, Charsets.US_ASCII) }
        if (bytes.size < 12 || tag() != "RIFF") throw IllegalArgumentException("not a WAV file")
        b.int
        if (tag() != "WAVE") throw IllegalArgumentException("not a WAV file")
        var fmt = -1; var ch = 0; var sr = 0; var bits = 0
        var dataPos = -1; var dataLen = 0
        while (b.remaining() >= 8) {
            val id = tag()
            val len = b.int
            val start = b.position()
            if (len < 0 || start + len > bytes.size + 1) { if (id == "data") { dataPos = start; dataLen = bytes.size - start }; break }
            when (id) {
                "fmt " -> {
                    fmt = b.short.toInt() and 0xFFFF; ch = b.short.toInt(); sr = b.int; b.int; b.short; bits = b.short.toInt()
                    if (fmt == 0xFFFE && len >= 26) { b.short; b.short; b.int; fmt = b.short.toInt() and 0xFFFF }
                }
                "data" -> { dataPos = start; dataLen = len }
            }
            b.position(minOf(bytes.size, start + len + (len and 1)))
        }
        if (fmt < 0 || dataPos < 0 || ch < 1) throw IllegalArgumentException("unsupported WAV file")
        val bps = bits / 8
        val frames = dataLen / (bps * ch)
        val l = FloatArray(frames); val r = FloatArray(frames)
        b.position(dataPos)
        fun sample(): Float = when {
            fmt == 3 && bits == 32 -> b.float
            fmt == 3 && bits == 64 -> b.double.toFloat()
            bits == 8 -> ((b.get().toInt() and 0xFF) - 128) / 128f
            bits == 16 -> b.short / 32768f
            bits == 24 -> { val lo = b.get().toInt() and 0xFF; val mid = b.get().toInt() and 0xFF; val hi = b.get().toInt(); ((hi shl 16) or (mid shl 8) or lo) / 8388608f }
            bits == 32 -> b.int / 2147483648f
            else -> throw IllegalArgumentException("unsupported sample format ($bits bit)")
        }
        if (fmt != 1 && fmt != 3) throw IllegalArgumentException("compressed WAV files aren't supported")
        for (i in 0 until frames) {
            val a = sample()
            val c = if (ch > 1) sample() else a
            for (k in 2 until ch) sample()
            l[i] = a; r[i] = c
        }
        return Audio(sr, l, r)
    }

    /** linear resampling */
    fun resample(x: FloatArray, from: Int, to: Int, maxOut: Int): FloatArray {
        if (from == to) return if (x.size > maxOut) x.copyOf(maxOut) else x
        val n = minOf(maxOut, (x.size.toLong() * to / from).toInt())
        val out = FloatArray(n)
        val step = from.toDouble() / to
        for (i in 0 until n) {
            val p = i * step
            val i0 = p.toInt()
            val f = (p - i0).toFloat()
            val a = x[minOf(i0, x.size - 1)]
            val b = x[minOf(i0 + 1, x.size - 1)]
            out[i] = a + (b - a) * f
        }
        return out
    }
}
