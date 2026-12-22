// TinyWorkshop - patch engine: a graph of modules, a voice zone copied per finger, the tape machine
#pragma once
#include "module.h"
#include "tape.h"
#include <atomic>
#include <map>
#include <memory>
#include <mutex>
#include <vector>

// one module in the patch; voice modules hold one instance per voice
struct Node {
    int id = 0, type = 0;
    const ModuleDef *def = nullptr;
    bool voice = false;
    int nInst = 1;
    std::unique_ptr<Module> inst[MAX_VOICES];
    std::atomic<float> target[MAX_PARAM];
    float pv[MAX_PARAM] = {0};
    float nv[MAX_PARAM] = {0}, mv[MAX_PARAM] = {0};   // pv clamped / mapped to real units (see Module::n and p)
    void setValue(int p, float v) { pv[p] = v; nv[p] = clamp01(v); mv[p] = mapValue(def->params[p], nv[p]); }
    int nParams = 0;
    std::atomic<SampleData *> sample{nullptr};
    ~Node() { delete sample.load(); }
};

enum ConnMode { C_NONE = 0, C_SAME, C_G2V, C_V2G };
// a cable into input `in`; from[v] is where voice v's value is (from[0] for a global source)
struct Conn { int in = 0, mode = C_NONE; const float *from[MAX_VOICES] = {nullptr}; };
struct Step { Node *node = nullptr; uint32_t mask = 0; int nConn = 0; Conn conn[MAX_IN]; };
struct Plan {
    int gen = 0;
    std::vector<Step> steps;
    std::vector<Node *> nodes;
    Node *output = nullptr;
    std::vector<std::pair<Node *, int>> v2g;   // voice outputs feeding global modules (voice level metering)
};

struct Event {
    enum { ON, MOVE, OFF, PANIC, TAPE };
    int type, id;
    float pitch, vel, x, y, z, slide;
};

enum TapeCmd { TC_REC = 0, TC_DUB, TC_STOPREC, TC_CLEAR, TC_UNDO, TC_LOADED, TC_STOP, TC_PLAY, TC_RESTART, TC_CLEARALL };

class Engine {
public:
    explicit Engine(float sampleRate);
    ~Engine();
    // in: interleaved stereo input or null
    void process(float *out, const float *in, int frames);

    // ---- UI thread
    // the whole graph at once: node ids/types/zones (1 = voice) and cables as (dstId, dstIn, srcId, srcOut) quads
    void setGraph(int n, const int *ids, const int *types, const int *zones, int nCables, const int *cables);
    void setParam(int nodeId, int p, float v);
    // an output's latest value, for the UI (e.g. the Drum Seq's current step)
    float nodeOut(int nodeId, int out);
    // give a Sampler node its audio (UI thread); the old sample is freed a little later
    void setSample(int nodeId, const float *L, const float *R, int n, float sampleRate);
    void setVoices(int n) { voiceCount.store(std::max(1, std::min(MAX_VOICES, n))); }
    void setGlide(float s) { glide.store(s); }
    void noteOn(int id, float pitch, float vel, float x, float y, float z) { push({Event::ON, id, pitch, vel, x, y, z, 0}); }
    void touch(int id, float pitch, float vel, float x, float y, float z, float slide) { push({Event::MOVE, id, pitch, vel, x, y, z, slide}); }
    void noteOff(int id) { push({Event::OFF, id, 0, 0, 0, 0, 0, 0}); }
    void panic() { push({Event::PANIC, 0, 0, 0, 0, 0, 0, 0}); }
    void setTilt(float x, float y) { tiltX.store(x); tiltY.store(y); }
    void tapeCmd(int cmd, int slot, float a = 0, float b = 0);
    void setTapeParam(int p, float v) { if (p >= 0 && p < TP_COUNT) tape.prm[p].store(v); }
    void setSlotParam(int s, int p, float v) { if (s >= 0 && s < TAPE_SLOTS && p >= 0 && p < SP_COUNT) tape.slot[s].prm[p].store(v); }
    // fill a slot from the UI thread (load a file, paste, edits); the old audio goes to Undo
    void tapeFill(int s, const float *L, const float *R, int n, float phase);
    // read a slot's audio (export, waveform); returns frames copied
    int tapeRead(int s, int ch, int start, int n, float *dst);
    int tapeLen(int s);
    // index in the status array where slot s starts, and fields
    static constexpr int ST_SLOT0 = 16, ST_SLOT_N = 8;
    static constexpr int STATUS_N = ST_SLOT0 + ST_SLOT_N * TAPE_SLOTS;
    void status(float *o);
    void setSampleRate(float s);

    Tape tape;
    float sr;

private:
    std::mutex uiLock;
    std::map<int, std::unique_ptr<Node>> nodes;            // UI-side ownership
    std::vector<std::pair<int, std::unique_ptr<Node>>> graveyard;   // removed nodes, freed once the audio thread moved on
    std::vector<std::unique_ptr<Plan>> plans;              // published plans, freed once stale
    int genCounter = 0;
    std::atomic<Plan *> pending{nullptr};
    std::atomic<int> liveGen{0};
    Plan *cur = nullptr;
    void collect();
    std::vector<std::pair<double, SampleData *>> oldSamples;   // (time retired, sample)
    Node *makeNode(int id, int type, bool voice);

    // voices
    VoiceState voices[MAX_VOICES];
    std::atomic<int> voiceCount{8};
    std::atomic<float> glide{0.f};
    uint64_t ageCounter = 0;
    static constexpr int MONO_STACK = 10;
    int monoIds[MONO_STACK];
    float monoPitch[MONO_STACK];
    int monoN = 0;
    float touchC = 0.02f, glideCache = -1, glideC = 1, slideC = 1;
    void handle(const Event &e);
    void startVoice(int vi, int id, const Event &e, bool legato);
    int findVoice(int id);
    void killVoice(int vi);

    // event queue (UI -> audio)
    static constexpr int QN = 2048;
    Event queue[QN];
    std::atomic<int> qHead{0}, qTail{0};
    std::mutex pushLock;
    void push(const Event &e);

    std::atomic<float> tiltX{0}, tiltY{0};
    Transport tr;
    float dcL = 0, dcR = 0, dcXL = 0, dcXR = 0, dcR_ = 0.995f;
    float cpuLoad = 0, peak = 0, inPeak = 0;
    std::atomic<float> st[STATUS_N];
};
