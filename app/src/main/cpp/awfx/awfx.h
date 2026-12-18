// awfx - a small host for the curated Airwindows effects (MIT, see third_party/airwindows)
// Shared by TinyTerra, TinyStudio and TinyWorkshop.
//
// Effect index 0 is "none"; 1..count() are the effects, sorted by category.
// Parameters are always 0..1, as in the original plugins.
#pragma once
#include <atomic>
#include <string>
#include <vector>

struct AirwinConsolidatedBase;

namespace awfx {

constexpr int MAX_PARAMS = 13;   // the largest parameter count in the curated set

int count();                                  // number of effects (not counting "none")
const char *name(int idx);                    // "" for 0
const char *category(int idx);
const char *description(int idx);
bool heavy(int idx);                          // noticeably more CPU than the rest
int numParams(int idx);
int find(const std::string &name);            // index for a name, 0 if unknown (for saved files)

AirwinConsolidatedBase *create(int idx, float sr);   // a new instance (caller owns it), nullptr for 0

// ---- UI thread helpers (use a private instance per effect, never the one that is playing)
std::string paramName(int idx, int p);
float paramDefault(int idx, int p);
float paramDefault(int idx, int p, bool insert);       // insert = mix-type params start at 35% wet
bool isMix(int idx, int p);                            // a Dry/Wet style parameter
std::string paramDisplay(int idx, int p, float v);   // value text incl. unit, e.g. "0.50 dB"

// One effect slot: swap effects from the UI thread, process on the audio thread (lock free).
class Slot {
public:
    Slot();
    ~Slot();
    void setSampleRate(float sr);             // UI / setup thread; recreates the current effect
    void setType(int idx);                    // UI thread: builds the effect, hands it to the audio thread
    int type() const { return want.load(std::memory_order_relaxed); }
    // audio thread: in-place stereo processing with parameter values 0..1 (only changed values are sent)
    void process(float *L, float *R, int n, const float *params);
    // audio thread: same, but one sample at a time is too slow, so this collects BLOCK samples
    // and returns them BLOCK samples later (for per-sample hosts)
    static constexpr int BLOCK = 16;
    void tick(float &l, float &r, const float *params);
    void reset() { setType(type()); }         // UI thread: rebuild the effect to clear its tails
    void collect();                           // UI thread: free effects the audio thread let go of
private:
    struct Swap { AirwinConsolidatedBase *fx; int idx; };
    std::atomic<Swap *> pend{nullptr};
    static constexpr int TRASH = 8;
    std::atomic<Swap *> trash[TRASH];
    std::atomic<int> want{0};
    AirwinConsolidatedBase *cur = nullptr;
    int curIdx = 0;
    float sr = 48000.f;
    float last[MAX_PARAMS];
    float inL[64], inR[64], outL[64], outR[64];
    float qL[BLOCK] = {0}, qR[BLOCK] = {0}, pL[BLOCK] = {0}, pR[BLOCK] = {0};
    int qi = 0;
    void take();
};

} // namespace awfx
