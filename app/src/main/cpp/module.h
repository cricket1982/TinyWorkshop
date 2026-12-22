// TinyWorkshop - module base class and the per-sample context modules see
#pragma once
#include "moddef.h"
#include <atomic>
#include <vector>

// audio loaded into a Sampler module (owned by its node, swapped atomically)
struct SampleData { std::vector<float> l, r; int n = 0; float sr = 48000; };

struct Transport {
    float bpm = 120.f;
    bool playing = false;
    double beat = 0;          // beats since the transport started (runs while playing)
    double freeBeat = 0;      // always running, for clocks that ignore the transport
    float beatInc = 0;        // beats per sample
};

// what the touch grid tells one voice
struct VoiceState {
    bool active = false, gate = false;
    int touchId = -1;
    uint64_t age = 0;
    int retrig = 0;           // samples of forced gate-low when a voice is stolen or retriggered
    int trigLeft = 0;         // samples left of the note-on trigger pulse
    uint32_t notes = 0;       // counts note-ons, so modules can spot a new note
    float pitchT = 60, pitch = 60, glideC = 1;
    float tx = .5f, ty = .5f, tz = 0, tvel = .8f, tslide = 0;
    float x = .5f, y = .5f, z = 0, vel = .8f, slide = 0;
    float rnd = 0, spread = 0;
    float level = 0;
    int quiet = 0;
    float voct() const { return (pitch - 60.f) * (1.f / 12.f); }
    float gateOut() const { return (gate && retrig == 0) ? 1.f : 0.f; }
};

struct Ctx {
    float sr = 48000, isr = 1.f / 48000;
    const VoiceState *vs = nullptr;     // null for global modules
    const Transport *tr = nullptr;
    const float *audioIn = nullptr;     // [2] this sample
    const float *tapeOut = nullptr;     // [TAPE_SLOTS * 2] playback of each slot this sample
    const float *tapePhase = nullptr;   // [TAPE_SLOTS]
    const float *tapeOn = nullptr;      // [TAPE_SLOTS]
    float tiltX = 0, tiltY = 0;
};

struct Module {
    const ModuleDef *D = nullptr;
    const float *pv = nullptr;          // parameter values (shared by all voices of a node)
    const float *nv = nullptr;          // the same, clamped to 0..1
    const float *mv = nullptr;          // the same, mapped to real units (Hz, seconds ...)
    float in[MAX_IN] = {0};
    float out[MAX_OUT] = {0};
    uint32_t cmask = 0;                 // which inputs have a cable
    std::atomic<SampleData *> *sampleRef = nullptr;   // the node's sample (Sampler)
    float sr = 48000, isr = 1.f / 48000;

    virtual ~Module() {}
    virtual void init(float s) { sr = s; isr = 1.f / s; }
    virtual void reset() { for (float &o : out) o = 0; }
    virtual void process(const Ctx &c) = 0;

    bool has(int k) const { return (cmask >> k) & 1u; }
    // normalized parameter including modulation from its CV input
    bool modulated(int i) const { int k = D->modIn[i]; return k >= 0 && has(k); }
    float n(int i) const { return modulated(i) ? modN(i) : nv[i]; }
    // the engine maps a knob only when it moves; only a patched CV input needs it every sample
    float p(int i) const { return modulated(i) ? mapValue(D->params[i], modN(i)) : mv[i]; }
    float modN(int i) const { return clamp01(pv[i] + in[D->modIn[i]] * (pv[D->modAtt[i]] * 2.f - 1.f)); }
    int c(int i) const { return (int)pv[i]; }
};

// remembers the last result of a costly function while its argument stays the same
struct Memo {
    float x = -1e30f, y = 0;
    template <class F> float operator()(float a, F f) { if (a != x) { x = a; y = f(a); } return y; }
};

// rising-edge detector for gates and triggers
struct Edge {
    bool hi = false;
    // +1 on a rising edge, -1 on a falling edge, 0 otherwise (with hysteresis)
    int step(float x) { bool h = x > (hi ? 0.1f : 0.5f); int r = (h && !hi) ? 1 : ((!h && hi) ? -1 : 0); hi = h; return r; }
    bool rise(float x) { return step(x) > 0; }
};
