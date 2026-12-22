// TinyWorkshop - pseudo tape machine: eight loop slots recorded from the synth and/or the audio input
#pragma once
#include "dsp.h"
#include "moddef.h"
#include <atomic>
#include <memory>

enum TapeState { T_EMPTY = 0, T_REC, T_PLAY, T_DUB, T_ARMED };

// UI -> audio parameters per slot
enum SlotParam { SP_VOL = 0, SP_PAN, SP_MUTE, SP_REV, SP_SPEED, SP_START, SP_END, SP_MULT, SP_FADE, SP_NUDGE, SP_MAIN, SP_COUNT };
// UI -> audio global tape parameters
enum TapeParam {
    TP_MODE = 0,   // 0 free (first loop sets the length), 1 tempo grid
    TP_BPM,        // beats per minute (tempo mode, or before the first free loop)
    TP_BARS,       // bars per loop (4 beats each)
    TP_CLICK,      // metronome
    TP_SOURCE,     // 0 synth, 1 input, 2 synth + input, 3 everything (resample)
    TP_MONITOR,    // hear the input
    TP_WOW, TP_FLUTTER, TP_SAT, TP_AGE,
    TP_VOLUME,     // tape playback level
    TP_DUBFB,      // how much of the old loop survives each overdub pass
    TP_INGAIN,     // input gain
    TP_COUNTIN,    // one bar of clicks before recording when the tape is stopped (and before the first free loop)
    TP_QUANT,      // when a new recording starts while playing: 0 now, 1 next beat, 2 next bar, 3 next loop
    TP_COUNT
};

static const float kTapeMult[5] = {0.25f, 0.5f, 1.f, 2.f, 4.f};
static const float kTapeSpeed[3] = {0.5f, 1.f, 2.f};

struct TapeSlot {
    // buffers belong to the UI thread until published; the audio thread only swaps buf <-> undo on Undo
    std::unique_ptr<float[]> mem[4];
    float *buf[2] = {nullptr, nullptr};
    float *undo[2] = {nullptr, nullptr};
    int cap = 0;

    std::atomic<float> prm[SP_COUNT];

    // audio thread state
    int state = T_EMPTY, len = 0;
    int undoState = T_EMPTY, undoLen = 0;
    bool hasUndo = false, defining = false;
    int64_t anchor = 0;     // 0 = on the shared loop grid (every playhead lines up)
    int written = 0;
    int64_t armAt = -1;     // T_ARMED: transport position where recording starts (-1 = after the count-in)
    int snapTo = 0;         // first free loop with count-in: keep recording to this many frames (whole bars)
    float lp[2] = {0, 0};
    float level = 0;

    // per-sample results
    float outL = 0, outR = 0, phase = 0, on = 0;

    TapeSlot() {
        const float d[SP_COUNT] = {0.8f, 0.5f, 0.f, 0.f, 1.f, 0.f, 1.f, 2.f, 0.1f, 0.f, 1.f};
        for (int i = 0; i < SP_COUNT; i++) prm[i].store(d[i]);
    }
    float P(int i) const { return prm[i].load(std::memory_order_relaxed); }
};

class Tape {
public:
    TapeSlot slot[TAPE_SLOTS];
    std::atomic<float> prm[TP_COUNT];
    float sr = 48000;
    int capFrames = 0;

    // transport
    bool playing = false;
    int64_t pos = 0;
    int masterLen = 0;      // frames; 0 = not set yet (free mode before the first loop)
    float bpmEff = 120.f;
    float freeBpm = 0;      // free mode: the count-in tempo the first loop was played to (0 = work it out from the length)
    int countLeft = 0, countTotal = 0, countSlot = -1;
    float countBpm = 120.f;

    // outputs this sample
    float mixL = 0, mixR = 0, clickOut = 0;
    float outs[TAPE_SLOTS * 2] = {0}, phases[TAPE_SLOTS] = {0}, ons[TAPE_SLOTS] = {0};

    Tape() {
        const float d[TP_COUNT] = {0.f, 120.f, 2.f, 0.f, 2.f, 0.f, 0.2f, 0.15f, 0.2f, 0.1f, 0.8f, 1.f, 1.f, 1.f, 2.f};
        for (int i = 0; i < TP_COUNT; i++) prm[i].store(d[i]);
    }
    float P(int i) const { return prm[i].load(std::memory_order_relaxed); }

    void init(float s) {
        sr = s;
        capFrames = (int)(s * 30.f);   // 30 s per slot
    }

    // ---- UI thread: memory
    void ensure(int i) {
        TapeSlot &t = slot[i];
        if (t.buf[0] && t.cap == capFrames) return;
        for (int k = 0; k < 4; k++) t.mem[k].reset(new float[capFrames]());
        t.buf[0] = t.mem[0].get(); t.buf[1] = t.mem[1].get();
        t.undo[0] = t.mem[2].get(); t.undo[1] = t.mem[3].get();
        t.cap = capFrames;
    }
    // UI thread, before Rec/Dub: keep the current content for Undo
    void snapshot(int i, bool clearAfter) {
        TapeSlot &t = slot[i];
        if (!t.buf[0]) return;
        for (int c = 0; c < 2; c++) {
            std::memcpy(t.undo[c], t.buf[c], sizeof(float) * t.cap);
            if (clearAfter) std::memset(t.buf[c], 0, sizeof(float) * t.cap);
        }
    }

    // ---- audio thread: commands
    int framesPerLoop() const {
        if ((int)P(TP_MODE) == 1) {
            float bpm = clampf(P(TP_BPM), 30.f, 300.f);
            return std::max(64, (int)std::lround(P(TP_BARS) * 4.f * 60.f / bpm * sr));
        }
        return masterLen;
    }
    bool anyContent() const {
        for (const auto &t : slot) if (t.state != T_EMPTY && t.state != T_ARMED) return true;
        return false;
    }
    int barFrames(float bpm) const { return std::max(64, (int)std::lround(4.f * 60.f / clampf(bpm, 30.f, 300.f) * sr)); }

    void startCountIn(int i, float bpm) {
        countBpm = clampf(bpm, 30.f, 300.f);
        countTotal = countLeft = barFrames(countBpm);
        countSlot = i;
    }

    // recording begins now (the UI thread already copied the old take into undo and cleared buf)
    void beginRec(TapeSlot &t) {
        t.state = T_REC;
        t.written = 0;
        t.armAt = -1;
        if (t.defining) { pos = 0; t.anchor = 0; }
    }

    // the UI thread has already copied the old audio into undo and cleared buf (snapshot)
    void rec(int i) {
        TapeSlot &t = slot[i];
        if (!t.buf[0]) return;
        if (t.state == T_REC) { stopRec(i); return; }
        if (t.state == T_DUB) { t.state = T_PLAY; return; }
        if (t.state == T_ARMED) { cancelArm(i); return; }
        for (int k = 0; k < TAPE_SLOTS; k++)
            if (k != i && (slot[k].defining || (countLeft > 0 && countSlot == k))) return;   // wait for the first loop / count-in
        int oldState = t.state, oldLen = t.len;
        t.undoState = oldState; t.undoLen = oldLen; t.hasUndo = oldState != T_EMPTY;
        bool countIn = P(TP_COUNTIN) > 0.5f;
        int ml = framesPerLoop();
        t.anchor = 0;
        t.snapTo = 0;
        if ((int)P(TP_MODE) == 0 && ml == 0) {
            // free mode, first loop: record until Rec is pressed again
            t.defining = true;
            t.len = t.cap;
            if (countIn) { freeBpm = clampf(P(TP_BPM), 30.f, 300.f); startCountIn(i, freeBpm); t.state = T_ARMED; t.armAt = -1; }
            else { freeBpm = 0; playing = true; beginRec(t); }
            return;
        }
        t.defining = false;
        int m = std::max(0, std::min(4, (int)t.P(SP_MULT)));
        t.len = std::min(t.cap, std::max(64, (int)std::lround(ml * kTapeMult[m])));
        if (!playing) {
            // stopped: start from the top of the loop, after a count-in if wanted
            pos = 0;
            if (countIn) { startCountIn(i, bpmEff); t.state = T_ARMED; t.armAt = -1; }
            else { playing = true; beginRec(t); }
            return;
        }
        // playing: start on the next beat / bar / loop so the take lines up with the others
        int q = 0;
        switch ((int)P(TP_QUANT)) {
        case 1: q = barFrames(bpmEff) / 4; break;
        case 2: q = barFrames(bpmEff); break;
        case 3: q = ml; break;
        default: q = 0; break;
        }
        if (q <= 0) { beginRec(t); return; }
        int64_t at = ((pos + q - 1) / q) * q;
        // pressed just after the line (within 1/16 of it)? start now and keep what is played
        if (pos - (at - q) < q / 16 && at - q >= 0) at = pos;
        if (at <= pos) beginRec(t);
        else { t.state = T_ARMED; t.armAt = at; }
    }
    // tapped again while waiting to record: put the old take back
    void cancelArm(int i) {
        TapeSlot &t = slot[i];
        if (countSlot == i) { countLeft = 0; countSlot = -1; }
        if (t.hasUndo) {
            std::swap(t.buf[0], t.undo[0]); std::swap(t.buf[1], t.undo[1]);
            t.state = t.undoState == T_EMPTY ? T_EMPTY : T_PLAY;
            t.len = t.undoLen;
        } else { t.state = T_EMPTY; t.len = 0; }
        if (t.len <= 0) t.state = T_EMPTY;
        t.hasUndo = false; t.undoState = T_EMPTY; t.undoLen = 0;
        t.defining = false; t.armAt = -1; t.snapTo = 0;
        checkEmpty();
    }
    void stopRec(int i) {
        TapeSlot &t = slot[i];
        if (t.state == T_ARMED) { cancelArm(i); return; }
        if (t.state != T_REC) return;
        if (t.defining) {
            if (t.written < (int)(0.05f * sr)) { t.defining = false; t.state = T_EMPTY; t.len = 0; return; }   // too short: forget it
            if (freeBpm > 0) {
                // played to a count-in: round to whole bars at that tempo, recording on to the bar line if needed
                int bar = barFrames(freeBpm);
                int bars = std::max(1, (int)std::lround((double)t.written / bar));
                int target = std::min(t.cap, bars * bar);
                if (target > t.written) { t.snapTo = target; return; }
                t.written = target;
            }
            t.defining = false;
            t.len = t.written;
            masterLen = t.len;
        }
        t.state = T_PLAY;
    }
    // the UI thread has already copied the old audio into undo (snapshot without clearing)
    void dub(int i) {
        TapeSlot &t = slot[i];
        if (t.state == T_PLAY) {
            t.undoState = T_PLAY; t.undoLen = t.len; t.hasUndo = true;
            t.state = T_DUB;
            if (!playing) playing = true;
        } else if (t.state == T_DUB) t.state = T_PLAY;
        else if (t.state == T_REC || t.state == T_ARMED) stopRec(i);
    }
    void undoSlot(int i) {
        TapeSlot &t = slot[i];
        if (!t.hasUndo || t.state == T_REC || t.state == T_DUB || t.state == T_ARMED) return;
        std::swap(t.buf[0], t.undo[0]); std::swap(t.buf[1], t.undo[1]);
        std::swap(t.state, t.undoState); std::swap(t.len, t.undoLen);
        if (t.state == T_REC || t.state == T_DUB || t.state == T_ARMED) t.state = T_PLAY;
        if (t.len <= 0) t.state = T_EMPTY;
        if (t.state != T_EMPTY && (int)P(TP_MODE) == 0 && masterLen == 0) masterLen = t.len;
        checkEmpty();
    }
    void clear(int i) {
        TapeSlot &t = slot[i];
        if (t.state == T_ARMED) { cancelArm(i); }
        if (countSlot == i) { countLeft = 0; countSlot = -1; }
        if (t.state != T_EMPTY) { t.undoState = t.state == T_REC ? T_EMPTY : T_PLAY; t.undoLen = t.len; }
        // clearing keeps the old audio in buf, so swap it into undo
        if (t.buf[0]) { std::swap(t.buf[0], t.undo[0]); std::swap(t.buf[1], t.undo[1]); t.hasUndo = t.undoState != T_EMPTY; }
        t.state = T_EMPTY; t.len = 0; t.defining = false; t.snapTo = 0;
        checkEmpty();
    }
    // a buffer filled by the UI thread (load / copy / edit); phase = where in the loop it should be right now,
    // or < 0 to sit on the shared loop grid
    void loaded(int i, int len, float phase) {
        TapeSlot &t = slot[i];
        if (!t.buf[0] || len <= 0) return;
        t.len = std::min(len, t.cap);
        t.state = T_PLAY;
        t.defining = false;
        if ((int)P(TP_MODE) == 0 && masterLen == 0) masterLen = t.len;
        t.anchor = phase < 0 ? 0 : pos - (int64_t)(clamp01(phase) * t.len);
    }
    void checkEmpty() {
        if ((int)P(TP_MODE) == 0 && !anyContent()) { masterLen = 0; freeBpm = 0; }
    }
    void transport(int cmd) {   // 0 stop, 1 play, 2 back to start
        if (cmd == 0) {
            playing = false;
            countLeft = 0;
            for (int i = 0; i < TAPE_SLOTS; i++) {
                if (slot[i].state == T_ARMED) cancelArm(i);
                if (slot[i].state == T_REC) stopRec(i);
                if (slot[i].state == T_REC) { slot[i].snapTo = 0; slot[i].written = std::max(slot[i].written, 1); stopRecNow(i); }
                if (slot[i].state == T_DUB) slot[i].state = T_PLAY;
            }
            countSlot = -1;
        } else if (cmd == 1) playing = true;
        else pos = 0;   // back to the top of the loop
    }
    // finish a first loop immediately (stop pressed while it was running on to the bar line)
    void stopRecNow(int i) {
        TapeSlot &t = slot[i];
        t.defining = false;
        t.len = t.written;
        masterLen = t.len;
        t.state = T_PLAY;
    }
    void clearAll() {
        for (int i = 0; i < TAPE_SLOTS; i++) clear(i);
        masterLen = 0;
        freeBpm = 0;
        countLeft = 0; countSlot = -1;
        pos = 0;
    }

    float tempoBpm() const {
        int mode = (int)P(TP_MODE);
        if (mode == 0 && freeBpm > 0) return freeBpm;
        if (mode == 0 && masterLen > 0) {
            // free mode: the loop is one bar; fold the tempo into a musical range
            float b = 4.f * 60.f * sr / (float)masterLen;
            while (b > 160.f) b *= 0.5f;
            while (b < 70.f) b *= 2.f;
            return b;
        }
        return clampf(P(TP_BPM), 30.f, 300.f);
    }

    // ---- audio thread: per sample. Call read() before the patch runs, write() after.
    float wowPh = 0, flPh = 0, hissLp = 0;
    float cSat = -1, cAge = -1, drive = 1, norm = 1, lpA = 1;   // worked out when the knobs move
    Rng rng{4242};

    void read() {
        bpmEff = tempoBpm();
        float wow = P(TP_WOW), fl = P(TP_FLUTTER), sat = P(TP_SAT), age = P(TP_AGE);
        wowPh = wrap1(wowPh + 0.6f / sr);
        flPh = wrap1(flPh + 7.3f / sr);
        float mod = (wow * 0.0035f * fsin2pi(wowPh) + fl * 0.0007f * fsin2pi(flPh)) * sr;   // samples of offset
        if (sat != cSat) { cSat = sat; drive = 1.f + sat * 4.f; norm = 1.f / softclip(drive * 0.7f) * 0.7f; }
        if (age != cAge) { cAge = age; lpA = 1.f - std::exp(-kTwoPi * (18000.f * fexp2(-age * 4.5f)) / sr); }
        float hiss = age * age * 0.004f * rng.next();
        float vol = P(TP_VOLUME);
        mixL = mixR = 0;
        for (int i = 0; i < TAPE_SLOTS; i++) {
            TapeSlot &t = slot[i];
            float l = 0, r = 0;
            t.phase = 0; t.on = 0;
            if ((t.state == T_PLAY || t.state == T_DUB) && t.len > 0) {
                double L = t.len;
                double s0 = clamp01(t.P(SP_START)) * L, s1 = clamp01(t.P(SP_END)) * L;
                if (s1 - s0 < 64) s1 = std::min(L, s0 + 64);
                double R = s1 - s0;
                double sp = kTapeSpeed[std::max(0, std::min(2, (int)t.P(SP_SPEED)))];
                double tt = (double)(pos - t.anchor) * sp + t.P(SP_NUDGE) * L;
                double ph = std::fmod(tt, R);
                if (ph < 0) ph += R;
                double idx = (t.P(SP_REV) > 0.5f) ? (s1 - 1 - ph) : (s0 + ph);
                idx += mod;
                if (idx < 0) idx += L;
                if (idx >= L - 1) idx -= (L - 1);
                if (idx < 0) idx = 0;
                int i0 = (int)idx;
                float fr = (float)(idx - i0);
                int i1 = i0 + 1 < t.len ? i0 + 1 : 0;
                l = t.buf[0][i0] + (t.buf[0][i1] - t.buf[0][i0]) * fr;
                r = t.buf[1][i0] + (t.buf[1][i1] - t.buf[1][i0]) * fr;
                float fadeN = std::max(1.f, t.P(SP_FADE) * 0.05f * sr);   // 0..50 ms
                float dist = (float)std::min(ph, R - ph);
                float g = std::min(1.f, dist / fadeN);
                l *= g; r *= g;
                if (sat > 0.001f) { l = softclip(l * drive) * norm; r = softclip(r * drive) * norm; }
                t.lp[0] += (l - t.lp[0]) * lpA; t.lp[1] += (r - t.lp[1]) * lpA;
                l = t.lp[0] + hiss; r = t.lp[1] + hiss;
                t.phase = (float)(ph / R);
                t.on = t.P(SP_MUTE) > 0.5f ? 0.f : 1.f;
            }
            outs[i * 2] = l; outs[i * 2 + 1] = r;
            phases[i] = t.phase; ons[i] = t.on;
            float a = std::fabs(l) + std::fabs(r);
            t.level = std::max(a * 0.5f, t.level * 0.9995f);
            if (t.on > 0 && t.P(SP_MAIN) > 0.5f) {
                float v = t.P(SP_VOL) * vol;
                float pn = clamp01(t.P(SP_PAN));
                mixL += l * v * std::min(1.f, 2.f - 2.f * pn);
                mixR += r * v * std::min(1.f, 2.f * pn);
            }
        }
        // count-in clicks, and the metronome on each beat (also while a first loop is played to a count-in)
        clickOut = 0;
        bool firstWithCount = false;
        for (const auto &t : slot) if (t.defining && t.state == T_REC && freeBpm > 0) firstWithCount = true;
        if (countLeft > 0) {
            double spb = 60.0 / countBpm * sr;
            double age_ = std::fmod((double)(countTotal - countLeft), spb);
            if (age_ < 0.03 * sr) {
                bool first = countTotal - countLeft < spb;
                float env = (float)(1.0 - age_ / (0.03 * sr));
                clickOut = fsin2pi((float)(age_ / sr) * (first ? 1760.f : 1320.f)) * env * env * 0.4f;
            }
        } else if (playing && (P(TP_CLICK) > 0.5f || firstWithCount)) {
            double spb = 60.0 / bpmEff * sr;
            double b = (double)pos / spb;
            double fb = b - std::floor(b);
            double age_ = fb * spb;
            if (age_ < 0.03 * sr) {
                bool bar = ((int64_t)std::floor(b)) % 4 == 0;
                float env = (float)(1.0 - age_ / (0.03 * sr));
                clickOut = fsin2pi((float)(age_ / sr) * (bar ? 1760.f : 1320.f)) * env * env * 0.35f;
            }
        }
    }

    void write(float inL, float inR) {
        float fbk = clamp01(P(TP_DUBFB));
        if (countLeft > 0 && --countLeft == 0 && countSlot >= 0) {
            TapeSlot &t = slot[countSlot];
            countSlot = -1;
            if (t.state == T_ARMED) { pos = 0; playing = true; beginRec(t); }
        }
        for (int i = 0; i < TAPE_SLOTS; i++) {
            TapeSlot &t = slot[i];
            if (t.state == T_ARMED && t.armAt >= 0 && playing && pos >= t.armAt) beginRec(t);
            if (t.state == T_REC) {
                if (t.defining) {
                    if (t.written < t.len) { t.buf[0][t.written] = inL; t.buf[1][t.written] = inR; t.written++; }
                    if (t.snapTo > 0 && t.written >= t.snapTo) { t.written = t.snapTo; t.snapTo = 0; stopRecNow(i); }
                    else if (t.written >= t.len) { t.snapTo = 0; stopRecNow(i); }
                } else {
                    // on the loop grid: write where this loop's playhead is, for exactly one pass
                    int64_t w = ((pos - t.anchor) % t.len + t.len) % t.len;
                    t.buf[0][w] = inL;
                    t.buf[1][w] = inR;
                    if (++t.written >= t.len) t.state = T_PLAY;
                }
                float a = std::fabs(inL) + std::fabs(inR);
                t.level = std::max(a * 0.5f, t.level * 0.9995f);
            } else if (t.state == T_DUB && t.len > 0) {
                // write where we are reading (forward, unmodulated)
                double L = t.len;
                double s0 = clamp01(t.P(SP_START)) * L, s1 = clamp01(t.P(SP_END)) * L;
                if (s1 - s0 < 64) s1 = std::min(L, s0 + 64);
                double R = s1 - s0;
                double sp = kTapeSpeed[std::max(0, std::min(2, (int)t.P(SP_SPEED)))];
                double ph = std::fmod((double)(pos - t.anchor) * sp + t.P(SP_NUDGE) * L, R);
                if (ph < 0) ph += R;
                int idx = (int)((t.P(SP_REV) > 0.5f) ? (s1 - 1 - ph) : (s0 + ph));
                idx = std::max(0, std::min(t.len - 1, idx));
                t.buf[0][idx] = t.buf[0][idx] * fbk + inL;
                t.buf[1][idx] = t.buf[1][idx] * fbk + inR;
            }
        }
        if (playing) pos++;
    }

    double beat() const { return (double)pos / (60.0 / bpmEff * sr); }
    float loopPhase() const {
        int ml = framesPerLoop();
        if (ml <= 0) return 0.f;
        int64_t m = pos % ml;
        return (float)m / ml;
    }
};
