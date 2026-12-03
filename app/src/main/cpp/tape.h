// TinyWorkshop - pseudo tape machine: eight loop slots recorded from the synth and/or the audio input
#pragma once
#include "dsp.h"
#include "moddef.h"
#include <atomic>
#include <memory>

enum TapeState { T_EMPTY = 0, T_REC, T_PLAY, T_DUB };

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
    int64_t anchor = 0;
    int written = 0;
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

    // outputs this sample
    float mixL = 0, mixR = 0, clickOut = 0;
    float outs[TAPE_SLOTS * 2] = {0}, phases[TAPE_SLOTS] = {0}, ons[TAPE_SLOTS] = {0};

    Tape() {
        const float d[TP_COUNT] = {0.f, 120.f, 2.f, 0.f, 2.f, 0.f, 0.2f, 0.15f, 0.2f, 0.1f, 0.8f, 1.f, 1.f};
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
        for (const auto &t : slot) if (t.state != T_EMPTY) return true;
        return false;
    }

    // the UI thread has already copied the old audio into undo and cleared buf (snapshot)
    void rec(int i) {
        TapeSlot &t = slot[i];
        if (!t.buf[0]) return;
        if (t.state == T_REC) { stopRec(i); return; }
        if (t.state == T_DUB) { t.state = T_PLAY; return; }
        for (int k = 0; k < TAPE_SLOTS; k++)
            if (k != i && slot[k].defining) return;   // wait until the first loop has a length
        int oldState = t.state, oldLen = t.len;
        int ml = framesPerLoop();
        if ((int)P(TP_MODE) == 0 && ml == 0) {
            t.defining = true;      // free mode, first loop: record until Rec is pressed again
            t.len = t.cap;
        } else {
            t.defining = false;
            int m = std::max(0, std::min(4, (int)t.P(SP_MULT)));
            t.len = std::min(t.cap, std::max(64, (int)std::lround(ml * kTapeMult[m])));
        }
        t.undoState = oldState; t.undoLen = oldLen; t.hasUndo = oldState != T_EMPTY;
        if (!playing) playing = true;
        t.anchor = pos;
        t.written = 0;
        t.state = T_REC;
    }
    void stopRec(int i) {
        TapeSlot &t = slot[i];
        if (t.state != T_REC) return;
        if (t.defining) {
            t.defining = false;
            if (t.written < (int)(0.05f * sr)) { t.state = T_EMPTY; t.len = 0; return; }   // too short: forget it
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
        else if (t.state == T_REC) stopRec(i);
    }
    void undoSlot(int i) {
        TapeSlot &t = slot[i];
        if (!t.hasUndo || t.state == T_REC || t.state == T_DUB) return;
        std::swap(t.buf[0], t.undo[0]); std::swap(t.buf[1], t.undo[1]);
        std::swap(t.state, t.undoState); std::swap(t.len, t.undoLen);
        if (t.state == T_REC || t.state == T_DUB) t.state = T_PLAY;
        if (t.len <= 0) t.state = T_EMPTY;
        if (t.state != T_EMPTY && (int)P(TP_MODE) == 0 && masterLen == 0) masterLen = t.len;
        checkEmpty();
    }
    void clear(int i) {
        TapeSlot &t = slot[i];
        if (t.state != T_EMPTY) { t.undoState = t.state == T_REC ? T_EMPTY : T_PLAY; t.undoLen = t.len; }
        // clearing keeps the old audio in buf, so swap it into undo
        if (t.buf[0]) { std::swap(t.buf[0], t.undo[0]); std::swap(t.buf[1], t.undo[1]); t.hasUndo = t.undoState != T_EMPTY; }
        t.state = T_EMPTY; t.len = 0; t.defining = false;
        checkEmpty();
    }
    // a buffer filled by the UI thread (load / copy / edit); phase = where in the loop it should be right now
    void loaded(int i, int len, float phase) {
        TapeSlot &t = slot[i];
        if (!t.buf[0] || len <= 0) return;
        t.len = std::min(len, t.cap);
        t.state = T_PLAY;
        t.defining = false;
        if ((int)P(TP_MODE) == 0 && masterLen == 0) masterLen = t.len;
        t.anchor = pos - (int64_t)(clamp01(phase) * t.len);
    }
    void checkEmpty() {
        if ((int)P(TP_MODE) == 0 && !anyContent()) masterLen = 0;
    }
    void transport(int cmd) {   // 0 stop, 1 play, 2 back to start
        if (cmd == 0) {
            playing = false;
            for (int i = 0; i < TAPE_SLOTS; i++) {
                if (slot[i].state == T_REC) stopRec(i);
                if (slot[i].state == T_DUB) slot[i].state = T_PLAY;
            }
        } else if (cmd == 1) playing = true;
        else {
            // jump back: keep every loop's relationship to the others
            int64_t d = pos;
            pos = 0;
            for (auto &t : slot) t.anchor -= d;
        }
    }
    void clearAll() {
        for (int i = 0; i < TAPE_SLOTS; i++) clear(i);
        masterLen = 0;
        pos = 0;
    }

    float tempoBpm() const {
        int mode = (int)P(TP_MODE);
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
    Rng rng{4242};

    void read() {
        bpmEff = tempoBpm();
        float wow = P(TP_WOW), fl = P(TP_FLUTTER), sat = P(TP_SAT), age = P(TP_AGE);
        wowPh = wrap1(wowPh + 0.6f / sr);
        flPh = wrap1(flPh + 7.3f / sr);
        float mod = (wow * 0.0035f * fsin2pi(wowPh) + fl * 0.0007f * fsin2pi(flPh)) * sr;   // samples of offset
        float drive = 1.f + sat * 4.f;
        float norm = 1.f / softclip(drive * 0.7f) * 0.7f;
        float lpA = 1.f - std::exp(-kTwoPi * (18000.f * fexp2(-age * 4.5f)) / sr);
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
        // metronome on each beat
        clickOut = 0;
        if (playing && P(TP_CLICK) > 0.5f) {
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
        for (int i = 0; i < TAPE_SLOTS; i++) {
            TapeSlot &t = slot[i];
            if (t.state == T_REC) {
                if (t.written < t.len) {
                    t.buf[0][t.written] = inL;
                    t.buf[1][t.written] = inR;
                    t.written++;
                }
                if (t.written >= t.len) {
                    if (t.defining) { t.written = t.len; stopRec(i); }
                    else t.state = T_PLAY;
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
