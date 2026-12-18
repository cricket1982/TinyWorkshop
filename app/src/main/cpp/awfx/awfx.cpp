// awfx - host for the curated Airwindows effects
#include "awfx.h"
#include "../third_party/airwindows/awfx_list.inc"
#include <cmath>
#include <cstring>
#include <cstdio>
#include <cstdlib>
#include <map>
#include <memory>
#include <mutex>

namespace awfx {
namespace {
struct Entry {
    const char *name, *cat, *what;
    bool heavy;
    int nParams;
    AirwinConsolidatedBase *(*make)();
};
#define AWFX_ENTRY(N, C, W, H) {#N, C, W, H, airwinconsolidated::N::kNumParameters, []() -> AirwinConsolidatedBase * { return new airwinconsolidated::N::N(0); }},
const Entry kEntries[] = {AWFX_LIST(AWFX_ENTRY)};
#undef AWFX_ENTRY
constexpr int kCount = (int)(sizeof(kEntries) / sizeof(kEntries[0]));

const Entry *entry(int idx) { return (idx >= 1 && idx <= kCount) ? &kEntries[idx - 1] : nullptr; }

AirwinConsolidatedBase *build(int idx, float sr) {
    const Entry *e = entry(idx);
    if (!e) return nullptr;
    AirwinConsolidatedBase::defaultSampleRate = sr;   // some effects read it in their constructor
    AirwinConsolidatedBase *fx = e->make();
    fx->setSampleRate(sr);
    return fx;
}

// UI-side instances for names / defaults / display text
std::mutex scratchLock;
std::map<int, std::unique_ptr<AirwinConsolidatedBase>> scratch;
AirwinConsolidatedBase *scratchFor(int idx) {
    auto it = scratch.find(idx);
    if (it != scratch.end()) return it->second.get();
    AirwinConsolidatedBase *fx = build(idx, 48000.f);
    if (!fx) return nullptr;
    scratch[idx].reset(fx);
    return fx;
}
std::map<int, std::vector<float>> defaults;   // captured before any display call changes a value
} // namespace

int count() { return kCount; }
AirwinConsolidatedBase *create(int idx, float sr) { return build(idx, sr); }
const char *name(int idx) { const Entry *e = entry(idx); return e ? e->name : ""; }
const char *category(int idx) { const Entry *e = entry(idx); return e ? e->cat : ""; }
const char *description(int idx) { const Entry *e = entry(idx); return e ? e->what : ""; }
bool heavy(int idx) { const Entry *e = entry(idx); return e && e->heavy; }
int numParams(int idx) { const Entry *e = entry(idx); return e ? std::min(e->nParams, MAX_PARAMS) : 0; }
int find(const std::string &n) {
    for (int i = 0; i < kCount; i++) if (n == kEntries[i].name) return i + 1;
    return 0;
}

static std::vector<float> &defaultsFor(int idx) {
    auto it = defaults.find(idx);
    if (it != defaults.end()) return it->second;
    std::vector<float> d;
    AirwinConsolidatedBase *fx = build(idx, 48000.f);
    if (fx) { for (int p = 0; p < numParams(idx); p++) d.push_back(fx->getParameter(p)); delete fx; }
    return defaults[idx] = d;
}

std::string paramName(int idx, int p) {
    std::lock_guard<std::mutex> lk(scratchLock);
    AirwinConsolidatedBase *fx = scratchFor(idx);
    if (!fx || p < 0 || p >= numParams(idx)) return "";
    auto nameOf = [&](int k) { char b[128] = {0}; fx->getParameterName(k, b); return std::string(b); };
    std::string n = nameOf(p);
    int dup = 1;
    for (int k = 0; k < p; k++) if (nameOf(k) == n) dup++;
    return dup > 1 ? n + " " + std::to_string(dup) : n;
}
bool isMix(int idx, int p) {
    std::string n = paramName(idx, p);
    return n == "Dry/Wet" || n == "Wet" || n == "Dry/Wet 2" || n == "Mix";
}
float paramDefault(int idx, int p, bool insert) {
    float d = paramDefault(idx, p);
    if (insert && d > 0.5f && isMix(idx, p)) return 0.35f;   // an insert at 100% wet would swallow the dry sound
    return d;
}
float paramDefault(int idx, int p) {
    std::lock_guard<std::mutex> lk(scratchLock);
    auto &d = defaultsFor(idx);
    return (p >= 0 && p < (int)d.size()) ? d[p] : 0.5f;
}
std::string paramDisplay(int idx, int p, float v) {
    std::lock_guard<std::mutex> lk(scratchLock);
    AirwinConsolidatedBase *fx = scratchFor(idx);
    if (!fx || p < 0 || p >= numParams(idx)) return "";
    fx->setParameter(p, std::fmin(1.f, std::fmax(0.f, v)));
    char d[128] = {0}, l[128] = {0};
    fx->getParameterDisplay(p, d);
    fx->getParameterLabel(p, l);
    std::string s = d;
    // long decimals ("0.5000") -> two places
    char *end = nullptr;
    float num = std::strtof(d, &end);
    if (end && end != d && s.find('.') != std::string::npos && s.size() - s.find('.') > 3) {
        char t[32]; snprintf(t, sizeof t, "%.2f", num); s = t;
    }
    // trim the padding some plugins print
    size_t a = s.find_first_not_of(' '), b = s.find_last_not_of(' ');
    s = a == std::string::npos ? "" : s.substr(a, b - a + 1);
    if (l[0]) s += std::string(" ") + l;
    return s;
}

// ------------------------------------------------------------------ Slot
Slot::Slot() {
    for (auto &t : trash) t.store(nullptr);
    for (float &x : last) x = -1.f;
}
Slot::~Slot() {
    collect();
    if (Swap *s = pend.exchange(nullptr)) { delete s->fx; delete s; }
    delete cur;
}
void Slot::setSampleRate(float s) {
    sr = s;
    setType(want.load());
}
void Slot::setType(int idx) {
    collect();
    want.store(idx);
    Swap *s = new Swap{build(idx, sr), idx};
    if (Swap *old = pend.exchange(s)) { delete old->fx; delete old; }
}
void Slot::collect() {
    for (auto &t : trash)
        if (Swap *s = t.exchange(nullptr)) { delete s->fx; delete s; }
}
void Slot::take() {
    Swap *s = pend.exchange(nullptr, std::memory_order_acq_rel);
    if (!s) return;
    AirwinConsolidatedBase *old = cur;
    cur = s->fx; curIdx = s->idx;
    for (float &x : last) x = -1.f;
    s->fx = old;   // reuse the Swap to hand the old effect back to the UI thread
    for (auto &t : trash) {
        Swap *expected = nullptr;
        if (t.compare_exchange_strong(expected, s)) return;
    }
    // trash full (UI hasn't collected): keep it rather than freeing on the audio thread
    // (this leaks only if the user swaps effects many times without the UI ever collecting)
}
void Slot::process(float *L, float *R, int n, const float *params) {
    take();
    if (!cur) return;
    const int np = numParams(curIdx);
    for (int p = 0; p < np; p++) {
        float v = std::fmin(1.f, std::fmax(0.f, params[p]));
        if (v != last[p]) { last[p] = v; cur->setParameter(p, v); }
    }
    int done = 0;
    while (done < n) {
        int k = std::min(64, n - done);
        std::memcpy(inL, L + done, k * sizeof(float));
        std::memcpy(inR, R + done, k * sizeof(float));
        float *ins[2] = {inL, inR}, *outs[2] = {outL, outR};
        cur->processReplacing(ins, outs, k);
        for (int i = 0; i < k; i++) {
            float l = outL[i], r = outR[i];
            if (!std::isfinite(l) || !std::isfinite(r)) { l = r = 0.f; }
            L[done + i] = std::fmin(8.f, std::fmax(-8.f, l));
            R[done + i] = std::fmin(8.f, std::fmax(-8.f, r));
        }
        done += k;
    }
}
void Slot::tick(float &l, float &r, const float *params) {
    take();
    if (!cur) return;   // empty slot: straight through, no added latency
    qL[qi] = l; qR[qi] = r;
    l = pL[qi]; r = pR[qi];
    if (++qi == BLOCK) {
        qi = 0;
        std::memcpy(pL, qL, sizeof(qL));
        std::memcpy(pR, qR, sizeof(qR));
        process(pL, pR, BLOCK, params);
    }
}

} // namespace awfx
