package com.tinyworkshop.app

/** JNI bridge to the C++ engine (libtinyworkshop.so). */
object Native {
    init { System.loadLibrary("tinyworkshop") }

    @JvmStatic external fun start()
    @JvmStatic external fun stop()
    @JvmStatic external fun sampleRate(): Int
    /** builds the wavetables (slow-ish, call on a background thread) */
    @JvmStatic external fun warmup()
    /** opens or closes the audio input (needs RECORD_AUDIO); false if it couldn't be opened */
    @JvmStatic external fun setInput(on: Boolean): Boolean

    /** one string per module type, see Defs.parse */
    @JvmStatic external fun moduleDefs(): Array<String>
    @JvmStatic external fun paramText(type: Int, param: Int, v: Float): String

    /** cables = (dstId, dstIn, srcId, srcOut) quads; zones 1 = voice */
    @JvmStatic external fun setGraph(ids: IntArray, types: IntArray, zones: IntArray, cables: IntArray)
    @JvmStatic external fun setParam(nodeId: Int, param: Int, v: Float)
    /** audio for a Sampler node (n = 0 clears it) */
    @JvmStatic external fun setSample(nodeId: Int, l: FloatArray?, r: FloatArray?, n: Int, sampleRate: Int)
    @JvmStatic external fun nodeOut(nodeId: Int, out: Int): Float
    @JvmStatic external fun setVoices(n: Int)
    @JvmStatic external fun setGlide(seconds: Float)

    @JvmStatic external fun noteOn(id: Int, pitch: Float, vel: Float, x: Float, y: Float, z: Float)
    @JvmStatic external fun touch(id: Int, pitch: Float, vel: Float, x: Float, y: Float, z: Float, slide: Float)
    @JvmStatic external fun noteOff(id: Int)
    @JvmStatic external fun panic()
    @JvmStatic external fun setTilt(x: Float, y: Float)

    @JvmStatic external fun tapeCmd(cmd: Int, slot: Int)
    @JvmStatic external fun tapeParam(p: Int, v: Float)
    @JvmStatic external fun slotParam(slot: Int, p: Int, v: Float)
    @JvmStatic external fun tapeFill(slot: Int, l: FloatArray, r: FloatArray?, n: Int, phase: Float)
    @JvmStatic external fun tapeRead(slot: Int, ch: Int, start: Int, n: Int, dst: FloatArray): Int
    @JvmStatic external fun tapeCapacity(): Int

    /** see St */
    @JvmStatic external fun status(out: FloatArray)
}

/** Indexes into the status array (must match engine.cpp). */
object St {
    const val N = 80
    const val CPU = 0; const val VOICES = 1; const val PEAK = 2; const val VCOUNT = 3
    const val PLAYING = 4; const val LOOP_PHASE = 5; const val LOOP_SEC = 6; const val BPM = 7; const val BEAT = 8
    const val IN_PEAK = 9; const val HAVE_LOOP = 10; const val DEFINING = 11; const val INPUT_ON = 12; const val COUNT_BEATS = 13
    const val SLOT0 = 16; const val SLOT_N = 8
    // per slot
    const val S_STATE = 0; const val S_LEN = 1; const val S_PHASE = 2; const val S_LEVEL = 3; const val S_UNDO = 4
    const val S_RECSEC = 5; const val S_ON = 6; const val S_DEFINING = 7
}

/** Tape constants (must match tape.h / engine.h). */
object T {
    const val EMPTY = 0; const val REC = 1; const val PLAY = 2; const val DUB = 3; const val ARMED = 4
    // commands
    const val C_REC = 0; const val C_DUB = 1; const val C_STOPREC = 2; const val C_CLEAR = 3; const val C_UNDO = 4
    const val C_STOP = 6; const val C_PLAY = 7; const val C_RESTART = 8; const val C_CLEARALL = 9
    // slot params
    const val VOL = 0; const val PAN = 1; const val MUTE = 2; const val REV = 3; const val SPEED = 4; const val START = 5
    const val END = 6; const val MULT = 7; const val FADE = 8; const val NUDGE = 9; const val MAIN = 10; const val SP_COUNT = 11
    // global params
    const val MODE = 0; const val BPM = 1; const val BARS = 2; const val CLICK = 3; const val SOURCE = 4; const val MONITOR = 5
    const val WOW = 6; const val FLUTTER = 7; const val SAT = 8; const val AGE = 9; const val VOLUME = 10; const val DUBFB = 11
    const val INGAIN = 12; const val COUNTIN = 13; const val QUANT = 14; const val TP_COUNT = 15
    const val SLOTS = 8
}
