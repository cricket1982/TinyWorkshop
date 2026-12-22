// TinyWorkshop - the module library
// Signals: audio and bipolar CV are about -1..1, unipolar CV 0..1, gates 0/1,
// pitch is 1 per octave with 0 = middle C (C4, 261.63 Hz).
#include "module.h"
#include "cores.h"
#include "modsrc.h"
#include "third_party/airwindows/airwin_consolidated_base.h"
#include <memory>
#include <atomic>

static std::atomic<uint32_t> gSeed{12345};
static uint32_t nextSeed() { return gSeed.fetch_add(7919) * 2654435761u + 1u; }
static inline float hz(float voct) { return 261.6256f * fexp2(voct); }

// pitch input normalled to the note's pitch in the voice zone
static inline float pitchIn(const Module &m, int k, const Ctx &c) { return m.has(k) ? m.in[k] : (c.vs ? c.vs->voct() : 0.f); }
// gate input normalled to the note's gate in the voice zone
static inline float gateIn(const Module &m, int k, const Ctx &c) { return m.has(k) ? m.in[k] : (c.vs ? c.vs->gateOut() : 0.f); }

// ================================================================== sources
struct MTouch : Module {
    void process(const Ctx &c) override {
        const VoiceState *v = c.vs;
        if (!v) { for (float &o : out) o = 0; return; }
        out[0] = v->voct(); out[1] = v->gateOut(); out[2] = v->trigLeft > 0 ? 1.f : 0.f; out[3] = v->vel;
        out[4] = v->x; out[5] = v->y; out[6] = v->z; out[7] = v->slide; out[8] = v->rnd; out[9] = v->spread;
    }
};

struct MMacros : Module {
    float sm[4] = {0, 0, 0, 0};
    void process(const Ctx &c) override {
        out[0] = c.tiltX; out[1] = c.tiltY;
        for (int i = 0; i < 4; i++) { sm[i] += (pv[i] - sm[i]) * 0.002f; out[2 + i] = sm[i]; }
    }
};

struct MVco : Module {
    float ph = 0;
    Edge sync;
    void init(float s) override { Module::init(s); Rng r(nextSeed()); ph = r.uni(); }
    void process(const Ctx &c) override {
        float f = hz(pitchIn(*this, 0, c) + p(0) * (1.f / 12.f) + p(1) * (1.f / 1200.f));
        float dt = f * isr * (1.f + in[1] * p(3) * 4.f);
        dt = clampf(dt, -0.45f, 0.45f);
        if (has(3) && sync.rise(in[3])) ph = 0;
        float adt = std::fabs(dt) + 1e-9f;
        float pw = p(2);
        out[0] = fsin2pi(ph);
        out[1] = 1.f - 4.f * std::fabs(ph - 0.5f);
        out[2] = 2.f * ph - 1.f - polyblep(ph, adt);
        float sq = ph < pw ? 1.f : -1.f;
        sq += polyblep(ph, adt) - polyblep(wrap1(ph + 1.f - pw), adt);
        out[3] = sq * 0.9f;
        ph = wrap1(ph + dt);
    }
};

struct MCore : Module {
    Core core;
    int type = -1;
    uint32_t seen = 0;
    Edge strike;
    void process(const Ctx &c) override {
        int t = std::max(0, std::min(CT_COUNT - 1, this->c(0)));
        if (t != type) { type = t; core.reset(t, nextSeed()); }
        if (has(5)) { if (strike.rise(in[5])) core.strike(1.f); }
        else if (c.vs && c.vs->notes != seen) { seen = c.vs->notes; core.strike(c.vs->vel); }
        float f = hz(pitchIn(*this, 0, c) + p(1) * (1.f / 12.f) + p(2) * (1.f / 1200.f));
        f = clampf(f, 1.f, sr * 0.45f);
        out[0] = clampf(core.tick(f, sr, n(3), n(4), n(5), in[4] * p(6)), -2.f, 2.f);
    }
};

struct MSampler : Module {
    enum { ONESHOT, GATED, LOOP };
    double pos = 0;
    bool playing = false, releasing = false;
    float env = 0;
    int eoc = 0;
    Edge gate;
    void reset() override { Module::reset(); playing = false; env = 0; pos = 0; }
    void process(const Ctx &c) override {
        SampleData *sd = sampleRef ? sampleRef->load(std::memory_order_acquire) : nullptr;
        out[2] = eoc > 0 ? 1.f : 0.f;
        if (eoc > 0) eoc--;
        int g = gate.step(gateIn(*this, 1, c));
        if (!sd || sd->n < 32) { out[0] = out[1] = 0; playing = false; return; }
        int mode = std::max(0, std::min(2, this->c(4)));
        bool rev = this->c(5) == 1;
        double N = sd->n;
        double s0 = clamp01(n(2)) * N, s1 = clamp01(pv[3]) * N;
        if (s1 < s0) std::swap(s0, s1);
        if (s1 - s0 < 32) s1 = std::min(N, s0 + 32);
        if (g > 0) { playing = true; releasing = false; pos = rev ? s1 - 1 : s0; }
        else if (g < 0 && mode != ONESHOT) releasing = true;
        if (!playing) { out[0] = out[1] = 0; env = 0; return; }
        float target = releasing ? 0.f : 1.f;
        env += (target - env) * (releasing ? 0.004f : 0.05f) * 48000.f * isr;
        if (releasing && env < 1e-4f) { playing = false; out[0] = out[1] = 0; return; }
        double rate = (double)sd->sr * isr * fexp2(pitchIn(*this, 0, c) + p(0) * (1.f / 12.f) + p(1) * (1.f / 1200.f));
        // read with linear interpolation
        int i0 = (int)pos;
        double fr = pos - i0;
        int i1 = std::min(sd->n - 1, i0 + 1);
        i0 = std::max(0, std::min(sd->n - 1, i0));
        // short fades at the region edges keep one-shots and loops click-free
        double edge = std::min(pos - s0, s1 - pos);
        float eg = (float)clampf((float)(edge / (0.002 * sd->sr)), 0.f, 1.f);
        float l = (float)(sd->l[i0] + (sd->l[i1] - sd->l[i0]) * fr) * env * eg;
        float r = (float)(sd->r[i0] + (sd->r[i1] - sd->r[i0]) * fr) * env * eg;
        out[0] = l; out[1] = r;
        pos += rev ? -rate : rate;
        bool past = rev ? pos < s0 : pos >= s1;
        if (past) {
            eoc = (int)(0.002f * sr) + 1;
            if (mode == LOOP) pos += rev ? (s1 - s0) : -(s1 - s0);
            else playing = false;
        }
    }
};

struct MNoise : Module {
    Rng rng{nextSeed()};
    float b0 = 0, b1 = 0, b2 = 0, br = 0;
    void process(const Ctx &) override {
        float w = rng.next();
        b0 = 0.99765f * b0 + w * 0.0990460f;
        b1 = 0.96300f * b1 + w * 0.2965164f;
        b2 = 0.57000f * b2 + w * 1.0526913f;
        br = clampf(br * 0.998f + w * 0.06f, -1.f, 1.f);
        out[0] = w * 0.7f;
        out[1] = (b0 + b1 + b2 + w * 0.1848f) * 0.25f;
        out[2] = br;
        out[3] = rng.uni() < p(0) * isr ? rng.next() : 0.f;
    }
};

// ================================================================== modulation
struct MEnv : Module {
    enum { IDLE, ATT, DEC, SUS, REL };
    int st = IDLE;
    float env = 0, start = 0, ph = 0, lvl = 1;
    Edge gate, retrig;
    void reset() override { Module::reset(); st = IDLE; env = start = ph = 0; }
    void process(const Ctx &c) override {
        int g = gate.step(gateIn(*this, 0, c));
        bool rt = has(1) && retrig.rise(in[1]);
        if (g > 0 || (rt && gate.hi)) { st = ATT; start = env; ph = 0; }
        else if (g < 0 && st != IDLE) { st = REL; start = env; ph = 0; }
        float cv = (pv[4] - 0.5f) * 2.f;
        float a = cv >= 0.f ? cv * 8.f : cv * 0.9f;
        float S = p(2);
        switch (st) {
        case ATT:
            ph += isr / p(0);
            if (ph >= 1.f) { env = 1.f; st = DEC; ph = 0; }
            else env = start + (1.f - start) * bend(ph, cv >= 0.f ? cv * 2.f : cv * 0.9f);
            break;
        case DEC:
            ph += isr / p(1);
            if (ph >= 1.f) { env = S; st = SUS; }
            else env = 1.f + (S - 1.f) * bend(ph, a);
            break;
        case SUS: env += (S - env) * 0.005f; break;
        case REL:
            ph += isr / p(3);
            if (ph >= 1.f) { env = 0; st = IDLE; }
            else env = start * (1.f - bend(ph, a));
            break;
        default: env = 0; break;
        }
        lvl += (pv[5] - lvl) * 0.002f;
        out[0] = env * lvl;
        out[1] = -env * lvl;
        out[2] = in[2] * env * lvl;
    }
};

struct MFunc : Module {
    FuncGen fg;
    Edge gate;
    int eoc = 0;
    void reset() override { Module::reset(); fg.reset(); eoc = 0; }
    void process(const Ctx &c) override {
        int loop = std::max(0, std::min(2, this->c(4)));
        float gv = gateIn(*this, 0, c);
        int g = gate.step(gv);
        if (g > 0) fg.trigger();
        else if (g < 0) fg.release(loop);
        if (loop == 2 && fg.st == FuncGen::IDLE) fg.trigger();
        int before = fg.st;
        float o = fg.tick(n(0), n(1), p(2), pv[3], loop, pv[5], pitchIn(*this, 1, c), sr, gate.hi);
        if (before == FuncGen::FALL && fg.st != FuncGen::FALL) eoc = (int)(0.002f * sr) + 1;
        out[0] = o;
        out[1] = o * 2.f - 1.f;
        out[2] = 1.f - o;
        out[3] = eoc > 0 ? 1.f : 0.f;
        if (eoc > 0) eoc--;
    }
};

static const float kBeatsPerCycle[] = {0, 16, 8, 4, 2, 1, 0.5f, 0.25f, 1.f / 3.f, 1.f / 6.f};

struct MLfo : Module {
    float ph = 0, last = 0, r0 = 0, r1 = 0;
    uint32_t seen = 0;
    Edge reset_;
    Rng rng{nextSeed()};
    void init(float s) override { Module::init(s); ph = rng.uni(); r1 = rng.next(); }
    void process(const Ctx &c) override {
        int sync = std::max(0, std::min(9, this->c(1)));
        if (has(1) && reset_.rise(in[1])) ph = 0;
        if (this->c(3) == 1 && c.vs && c.vs->notes != seen) { seen = c.vs->notes; ph = 0; }
        if (sync == 0) ph = wrap1(ph + p(0) * isr);
        else {
            double b = c.tr->playing ? c.tr->beat : c.tr->freeBeat;
            ph = (float)(b / kBeatsPerCycle[sync] - std::floor(b / kBeatsPerCycle[sync]));
        }
        float q = wrap1(ph + pv[2]);
        if (q < last - 0.5f) { r0 = r1; r1 = rng.next(); }
        last = q;
        out[0] = fsin2pi(q);
        out[1] = 1.f - 4.f * std::fabs(q - 0.5f);
        out[2] = 2.f * q - 1.f;
        out[3] = q < 0.5f ? 1.f : -1.f;
        out[4] = r1;
        float s = q * q * (3.f - 2.f * q);
        out[5] = r0 + (r1 - r0) * s;
        lvl += (p(4) - lvl) * 0.002f;
        for (int i = 0; i < 6; i++) out[i] *= lvl;
    }
    float lvl = 1.f;
};

struct MChaos : Module {
    Chaos ch;
    void init(float s) override { Module::init(s); ch.reset(nextSeed()); }
    void process(const Ctx &) override {
        float o = ch.tick(std::max(0, std::min(3, c(0))), n(1), n(2), sr);
        out[0] = o;
        out[1] = o * 0.5f + 0.5f;
    }
};

struct MHold : Module {
    float held = 0, sm = 0;
    Memo slewC;
    uint32_t seen = 0;
    Edge trig;
    Rng rng{nextSeed()};
    void process(const Ctx &c) override {
        float noise = rng.next();
        float src = has(0) ? in[0] : noise;
        bool t = false;
        if (has(1)) {
            int e = trig.step(in[1]);
            t = e > 0 || (this->c(1) == 1 && trig.hi);
        } else if (c.vs && c.vs->notes != seen) { seen = c.vs->notes; t = true; }
        if (t) held = src;
        sm += (held - sm) * slewC(p(0), [&](float s) { return smoothCoef(s, sr); });
        out[0] = held;
        out[1] = sm;
        out[2] = noise;
    }
};

struct MClock : Module {
    double prev = 0;
    int rst = 0;
    void process(const Ctx &c) override {
        bool run = c.tr->playing || this->c(0) == 0;
        double b = c.tr->playing ? c.tr->beat : c.tr->freeBeat;
        if (b < prev) rst = (int)(0.002f * sr) + 1;
        prev = b;
        float w = clampf(pv[1], 0.02f, 0.98f);
        auto gate = [&](double div) { return run && (b / div - std::floor(b / div)) < w ? 1.f : 0.f; };
        out[0] = gate(0.25); out[1] = gate(0.5); out[2] = gate(1.0); out[3] = gate(4.0);
        out[4] = rst > 0 ? 1.f : 0.f;
        if (rst > 0) rst--;
        out[5] = run ? (float)(b / 4.0 - std::floor(b / 4.0)) : 0.f;
    }
};

static const float kSeqDiv[] = {0.25f, 0.5f, 1.f, 2.f, 4.f};

struct MSeq : Module {
    int step = 0, dir = 1, trigLeft = 0;
    long long lastTick = -1;
    uint32_t seen = 0;
    Edge clk, rst;
    Rng rng{nextSeed()};
    float gateFrac = 0;
    void reset() override { Module::reset(); step = 0; dir = 1; lastTick = -1; }
    int steps() const { return std::max(1, std::min(8, (int)mapValue(D->params[16], pv[16]))); }
    void advance() {
        int n = steps();
        switch (std::max(0, std::min(3, c(19)))) {
        case 0: step = (step + 1) % n; break;
        case 1: step = (step - 1 + n) % n; break;
        case 2:
            if (n == 1) { step = 0; break; }
            step += dir;
            if (step >= n) { dir = -1; step = n - 2; }
            if (step < 0) { dir = 1; step = 1; }
            break;
        default: step = (int)(rng.uni() * n) % n; break;
        }
        trigLeft = (int)(0.002f * sr) + 1;
    }
    void process(const Ctx &c) override {
        bool doReset = false;
        if (has(1)) doReset = rst.rise(in[1]);
        else if (c.vs && c.vs->notes != seen) { seen = c.vs->notes; doReset = true; }
        if (doReset) { step = 0; dir = 1; trigLeft = (int)(0.002f * sr) + 1; lastTick = -1; }
        bool gateOn;
        if (has(0)) {
            if (clk.rise(in[0]) && !doReset) advance();
            gateOn = clk.hi;
        } else {
            double b = c.tr->playing ? c.tr->beat : c.tr->freeBeat;
            float div = kSeqDiv[std::max(0, std::min(4, this->c(18)))];
            long long tick = (long long)std::floor(b / div);
            if (lastTick < 0) lastTick = tick;
            else if (tick != lastTick) { lastTick = tick; if (!doReset) advance(); }
            gateFrac = (float)(b / div - std::floor(b / div));
            gateOn = gateFrac < clampf(pv[17], 0.02f, 0.98f);
        }
        if (step >= steps()) step = 0;
        float semis = std::floor(p(step) + 0.5f);
        float tr = has(2) ? in[2] : (c.vs ? c.vs->voct() : 0.f);
        out[0] = tr + semis / 12.f;
        bool on = this->c(8 + step) == 1;
        out[1] = (gateOn && on && (c.vs == nullptr || c.vs->gate)) ? 1.f : 0.f;
        out[2] = trigLeft > 0 && on ? 1.f : 0.f;
        if (trigLeft > 0) trigLeft--;
        out[3] = steps() > 1 ? (float)step / (steps() - 1) : 0.f;
    }
};

static const std::vector<std::vector<int>> kScales = {
    {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11}, {0, 2, 4, 5, 7, 9, 11}, {0, 2, 3, 5, 7, 8, 10}, {0, 2, 3, 5, 7, 9, 10},
    {0, 2, 4, 5, 7, 9, 10}, {0, 2, 4, 7, 9}, {0, 3, 5, 7, 10}, {0, 3, 5, 6, 7, 10}, {0, 2, 4, 6, 8, 10}, {0, 7}, {0}};

struct MQuant : Module {
    float last = -1000;
    int trig = 0;
    void process(const Ctx &) override {
        const auto &sc = kScales[std::max(0, std::min((int)kScales.size() - 1, c(0)))];
        int root = std::max(0, std::min(11, c(1)));
        float semis = in[0] * 12.f - root;
        float oct = std::floor(semis / 12.f);
        float w = semis - oct * 12.f;
        float best = 0, bd = 1e9f;
        for (int d : sc) { float dd = std::fabs(w - d); if (dd < bd) { bd = dd; best = (float)d; } }
        if (std::fabs(w - 12.f) < bd) best = 12.f;
        float o = (oct * 12.f + best + root) / 12.f;
        if (o != last) { if (last > -999.f) trig = (int)(0.002f * sr) + 1; last = o; }
        out[0] = o;
        out[1] = trig > 0 ? 1.f : 0.f;
        if (trig > 0) trig--;
    }
};

struct MMath : Module {
    void process(const Ctx &) override {
        float a = in[0], b = in[1];
        float s = a * p(0) + b * p(1) + p(2);
        out[0] = s;
        out[1] = a * b;
        out[2] = std::min(a, b);
        out[3] = std::max(a, b);
        out[4] = std::fabs(s);
        out[5] = -s;
    }
};

// ================================================================== processors
struct MVcf : Module {
    SVF f;
    float cf = -1, cq = -1;
    void reset() override { Module::reset(); f.reset(); }
    void process(const Ctx &c) override {
        float fc = p(0) * fexp2(pv[3] * pitchIn(*this, 3, c));
        fc = clampf(fc, 15.f, sr * 0.45f);
        float r = n(1);
        float q = 0.5f + r * r * 30.f;
        if (std::fabs(fc - cf) > 0.01f || q != cq) { cf = fc; cq = q; f.setFast(fc, q, sr); }
        float x = in[0];
        float dr = pv[2];
        if (dr > 0.001f) x = softclip(x * (1.f + dr * 8.f)) * (1.f + dr);
        float lp, bp, hp;
        f.proc(x, lp, bp, hp);
        f.sanitize();
        out[0] = lp; out[1] = bp; out[2] = hp; out[3] = lp + hp;
    }
};

struct MLpg : Module {
    SVF f;
    float vac = 0, cf = -1;
    Memo upC, downC;
    void reset() override { Module::reset(); f.reset(); vac = 0; }
    void process(const Ctx &c) override {
        float cv = has(1) ? in[1] : (c.vs ? c.vs->gateOut() * (0.4f + 0.6f * c.vs->vel) : 0.f);
        float t = clamp01(cv + p(3));
        float dec = 0.03f + pv[0] * pv[0] * 2.5f;
        auto coef = [&](float s) { return smoothCoef(s, sr); };
        vac += (t - vac) * (t > vac ? upC(0.003f, coef) : downC(dec, coef));
        int mode = c_mode();
        float x = in[0];
        if (mode != 2) {
            float fc = 30.f * fexp2(vac * 9.5f);
            if (std::fabs(fc - cf) > 0.5f) { cf = fc; f.setFast(fc, 0.5f + pv[2] * 4.f, sr); }
            float lp, bp, hp;
            f.proc(x, lp, bp, hp);
            f.sanitize();
            x = lp;
        }
        if (mode != 1) x *= vac * std::sqrt(vac);
        out[0] = x;
    }
    int c_mode() const { return std::max(0, std::min(2, c(1))); }
};

struct MVca : Module {
    float lvl = 0;
    void process(const Ctx &) override {
        float cv = has(1) ? std::max(0.f, in[1]) : 1.f;
        if (c(1) == 1) cv = cv * cv * cv;
        lvl += (p(0) - lvl) * 0.002f;
        out[0] = in[0] * cv * lvl;
    }
};

struct MMix : Module {
    float g[5] = {0, 0, 0, 0, 0};
    void process(const Ctx &) override {
        float s = 0;
        for (int i = 0; i < 4; i++) { g[i] += (p(i) - g[i]) * 0.002f; s += in[i] * g[i]; }
        g[4] += (p(4) - g[4]) * 0.002f;
        out[0] = s * g[4];
        out[1] = -out[0];
    }
};

struct MFold : Module {
    void process(const Ctx &) override {
        float f = n(0);
        float g = 1.f + f * f * 14.f;
        float y = fsin2pi((in[0] * g + p(1)) * 0.25f);
        out[0] = lerpf(in[0], y, pv[2]);
    }
};

struct MRing : Module {
    float ph = 0;
    void process(const Ctx &) override {
        float m = has(1) ? in[1] : fsin2pi(ph);
        ph = wrap1(ph + p(0) * isr);
        out[0] = lerpf(in[0], in[0] * m, pv[1]);
    }
};

struct MDrive : Module {
    float hold = 0, lp = 0;
    Memo toneC;
    int cnt = 0;
    void process(const Ctx &) override {
        float d = n(0);
        float x = softclip(in[0] * (1.f + d * d * 20.f));
        int ds = (int)mapValue(D->params[2], pv[2]);
        if (++cnt >= ds) { cnt = 0; hold = x; }
        x = hold;
        float bits = mapValue(D->params[1], pv[1]);
        if (bits < 15.5f) { float q = fexp2(bits - 1.f); x = std::floor(x * q + 0.5f) / q; }
        lp += (x - lp) * toneC(p(3), [&](float f) { return 1.f - std::exp(-kTwoPi * f * isr); });
        out[0] = lp;
    }
};

struct MComb : Module {
    static constexpr int N = 4096;
    float buf[N];
    int w = 0;
    float damp = 0;
    MComb() { std::memset(buf, 0, sizeof buf); }
    void reset() override { Module::reset(); std::memset(buf, 0, sizeof buf); damp = 0; }
    void process(const Ctx &c) override {
        float f = hz(pitchIn(*this, 1, c) + p(0) / 12.f);
        float d = clampf(sr / f, 2.f, N - 4.f);
        float rp = (float)w - d;
        if (rp < 0) rp += N;
        int i = (int)rp;
        float fr = rp - i;
        float y = buf[i & (N - 1)] + (buf[(i + 1) & (N - 1)] - buf[i & (N - 1)]) * fr;
        damp += (y - damp) * (1.f - pv[2] * 0.95f);
        float fb = p(1) * 0.98f;
        buf[w] = clampf(in[0] + damp * fb, -4.f, 4.f);
        w = (w + 1) & (N - 1);
        out[0] = lerpf(in[0], y, pv[3]);
    }
};

struct MXFade : Module {
    void process(const Ctx &) override { float t = n(0); out[0] = in[0] * (1.f - t) + in[1] * t; }
};

struct MPan : Module {
    float sm = 0.5f;
    Memo gL, gR;
    void process(const Ctx &c) override {
        float pan = n(0) * 2.f - 1.f;
        if (c.vs) pan += c.vs->spread * pv[1];
        pan = clampf(pan, -1.f, 1.f) * 0.5f + 0.5f;
        sm += (pan - sm) * 0.002f;
        out[0] = in[0] * gL(sm, [](float s) { return std::cos(s * kPi * 0.5f); });
        out[1] = in[0] * gR(sm, [](float s) { return std::sin(s * kPi * 0.5f); });
    }
};

// An Airwindows effect as a module. Effects work in blocks, so this one runs 16 samples behind its input.
// After SLEEP seconds of silence in and out it stops working until sound arrives or a knob moves. That is far longer
// than any effect's longest delay, so nothing is left inside; effects that make their own sound never go quiet.
struct MAir : Module {
    int fx = 0;
    std::unique_ptr<AirwinConsolidatedBase> e;
    static constexpr int B = 16;
    float qL[B] = {0}, qR[B] = {0}, pL[B] = {0}, pR[B] = {0}, last[awfx::MAX_PARAMS];
    int qi = 0, quiet = 0;
    static constexpr float SLEEP = 20.f, SILENT = 1e-6f;   // -120 dB
    explicit MAir(int f) : fx(f) {}
    void init(float s) override {
        Module::init(s);
        e.reset(awfx::create(fx, s));
        for (float &x : last) x = -1.f;
    }
    void reset() override { Module::reset(); std::memset(qL, 0, sizeof qL); std::memset(qR, 0, sizeof qR); std::memset(pL, 0, sizeof pL); std::memset(pR, 0, sizeof pR); }
    void process(const Ctx &) override {
        qL[qi] = in[0]; qR[qi] = has(1) ? in[1] : in[0];
        out[0] = pL[qi]; out[1] = pR[qi];
        if (++qi < B) return;
        qi = 0;
        if (!e) { std::memcpy(pL, qL, sizeof qL); std::memcpy(pR, qR, sizeof qR); return; }
        int np = awfx::numParams(fx);
        for (int i = 0; i < np; i++) { float v = n(i); if (v != last[i]) { last[i] = v; e->setParameter(i, v); quiet = 0; } }
        float pkIn = 0, pkOut = 0;
        for (int i = 0; i < B; i++) pkIn = std::max(pkIn, std::max(std::fabs(qL[i]), std::fabs(qR[i])));
        if (pkIn > SILENT) quiet = 0;
        if (quiet > (int)(SLEEP * sr)) { std::memset(pL, 0, sizeof pL); std::memset(pR, 0, sizeof pR); return; }
        float *ins[2] = {qL, qR}, *outs[2] = {pL, pR};
        e->processReplacing(ins, outs, B);
        for (int i = 0; i < B; i++) {
            if (!std::isfinite(pL[i]) || !std::isfinite(pR[i])) { pL[i] = pR[i] = 0.f; }
            pL[i] = clampf(pL[i], -8.f, 8.f); pR[i] = clampf(pR[i], -8.f, 8.f);
            pkOut = std::max(pkOut, std::max(std::fabs(pL[i]), std::fabs(pR[i])));
        }
        if (pkOut > SILENT) quiet = 0; else quiet += B;
    }
};

struct MAudioIn : Module {
    void process(const Ctx &c) override {
        float g = p(0);
        out[0] = c.audioIn ? c.audioIn[0] * g : 0.f;
        out[1] = c.audioIn ? c.audioIn[1] * g : 0.f;
    }
};

struct MTapeOut : Module {
    void process(const Ctx &c) override {
        int s = std::max(0, std::min(TAPE_SLOTS - 1, this->c(0)));
        float g = p(1);
        out[0] = c.tapeOut ? c.tapeOut[s * 2] * g : 0.f;
        out[1] = c.tapeOut ? c.tapeOut[s * 2 + 1] * g : 0.f;
        out[2] = c.tapePhase ? c.tapePhase[s] : 0.f;
        out[3] = c.tapeOn ? c.tapeOn[s] : 0.f;
    }
};

struct MOutput : Module {
    float lvl = 0;
    void process(const Ctx &) override {
        lvl += (p(0) - lvl) * 0.002f;
        out[0] = in[0] * lvl;
        out[1] = (has(1) ? in[1] : in[0]) * lvl;
    }
};

// ================================================================== drums
// one synthesized drum voice, triggered by Trig
struct MDrum : Module {
    Edge trig;
    Rng rng{nextSeed()};
    float amp = 0, penv = 0, ph1 = 0, ph2 = 0, acc = 1;
    float mph[6] = {0, 0, 0, 0, 0, 0};
    float t = 1e9f;                 // seconds since the hit
    SVF bp, hp;
    Memo decA, decB;                // the (at most two) decay times in use
    bool decNext = false;
    float hpS = 0, lpS = 0, cfB = -1, cfH = -1;
    void reset() override { Module::reset(); amp = 0; t = 1e9f; }
    void process(const Ctx &c) override {
        int type = std::max(0, std::min(7, this->c(0)));
        bool hit = false;
        if (has(0)) hit = trig.rise(in[0]);
        else if (c.vs) hit = trig.rise(c.vs->gateOut());
        if (hit) {
            t = 0; amp = 1; penv = 1;
            acc = 1.f + (has(1) ? clamp01(in[1]) : 0.f) * 0.6f;
            if (type == 0 || type == 5) { ph1 = 0.25f; }   // start sines at the top for punch
        }
        if (t > 30.f) { out[0] = 0; return; }
        float tune = fexp2(p(1) / 12.f);
        float dec = n(2), tone = n(3), snap = n(4);
        float o = 0;
        auto decay = [&](float sec) { return (sec == decA.x ? decA : sec == decB.x ? decB : (decNext = !decNext) ? decA : decB)(sec, [&](float s) { return std::exp(-isr / std::max(0.001f, s)); }); };
        switch (type) {
        case 0: {   // kick
            penv *= decay(0.012f + snap * 0.05f);
            float f = 46.f * tune * (1.f + penv * (3.f + snap * 6.f));
            ph1 = wrap1(ph1 + f * isr);
            amp *= decay(0.08f + dec * dec * 1.6f);
            o = fsin2pi(ph1) * amp;
            o = softclip(o * (1.f + tone * 4.f)) * (1.f - tone * 0.3f);
            if (t < 0.004f) o += rng.next() * (1.f - t / 0.004f) * snap * 0.6f;
            break;
        }
        case 1: {   // snare
            ph1 = wrap1(ph1 + 185.f * tune * isr); ph2 = wrap1(ph2 + 330.f * tune * isr);
            penv *= decay(0.03f + dec * 0.08f);
            amp *= decay(0.06f + dec * dec * 0.5f);
            float body = (fsin2pi(ph1) + fsin2pi(ph2) * 0.6f) * penv * (1.f - snap * 0.5f);
            float fc = 1500.f + tone * 6000.f;
            if (std::fabs(fc - cfB) > 1.f) { cfB = fc; bp.setFast(fc, 0.9f, sr); }
            float lp_, b_, h_;
            bp.proc(rng.next(), lp_, b_, h_);
            o = body * 0.7f + (b_ + h_ * 0.5f) * amp * (0.4f + snap * 0.9f);
            break;
        }
        case 2: case 3: {   // hats: six detuned squares through a high-pass
            static const float fr[6] = {205.3f, 304.4f, 369.6f, 522.7f, 540.f, 800.f};
            float s = 0;
            for (int i = 0; i < 6; i++) { mph[i] = wrap1(mph[i] + fr[i] * 1.6f * tune * isr); s += mph[i] < 0.5f ? 1.f : -1.f; }
            s = s * 0.16f + rng.next() * snap * 0.5f;
            float fc = 5000.f + tone * 6000.f;
            if (std::fabs(fc - cfH) > 1.f) { cfH = fc; hp.setFast(fc, 0.8f, sr); }
            float lp_, b_, h_;
            hp.proc(s, lp_, b_, h_);
            amp *= decay(type == 2 ? 0.015f + dec * 0.12f : 0.12f + dec * dec * 1.2f);
            o = (h_ + b_ * 0.4f) * amp * 1.3f;
            break;
        }
        case 4: {   // clap: three quick bursts and a tail
            float env = 0;
            for (int k = 0; k < 3; k++) { float tk = t - k * 0.011f; if (tk >= 0 && tk < 0.011f) env = std::max(env, std::exp(-tk / 0.003f)); }
            amp *= decay(0.05f + dec * dec * 0.6f);
            float tail = t > 0.033f ? amp : 0.f;
            float fc = 900.f + tone * 1800.f;
            if (std::fabs(fc - cfB) > 1.f) { cfB = fc; bp.setFast(fc, 1.8f, sr); }
            float lp_, b_, h_;
            bp.proc(rng.next(), lp_, b_, h_);
            o = b_ * (env + tail * 0.6f) * (1.4f + snap * 0.6f);
            break;
        }
        case 5: {   // tom
            penv *= decay(0.03f + snap * 0.05f);
            ph1 = wrap1(ph1 + 110.f * tune * (1.f + penv * 0.6f) * isr);
            amp *= decay(0.1f + dec * dec * 1.0f);
            o = (fsin2pi(ph1) + rng.next() * penv * snap * 0.15f) * amp;
            o = softclip(o * (1.f + tone * 2.f));
            break;
        }
        case 6: {   // rim
            ph1 = wrap1(ph1 + 500.f * tune * isr);
            amp *= decay(0.01f + dec * 0.05f);
            float fc = 1700.f * tune + tone * 1500.f;
            if (std::fabs(fc - cfB) > 1.f) { cfB = fc; bp.setFast(fc, 6.f, sr); }
            float lp_, b_, h_;
            bp.proc(t < 0.001f ? 1.f : 0.f, lp_, b_, h_);
            o = (b_ * 3.f + fsin2pi(ph1) * 0.5f) * amp;
            break;
        }
        default: {   // cowbell
            ph1 = wrap1(ph1 + 540.f * tune * isr); ph2 = wrap1(ph2 + 800.f * tune * isr);
            float s = (ph1 < 0.5f ? 1.f : -1.f) + (ph2 < 0.5f ? 1.f : -1.f);
            float fc = 2000.f + tone * 1500.f;
            if (std::fabs(fc - cfB) > 1.f) { cfB = fc; bp.setFast(fc, 2.5f, sr); }
            float lp_, b_, h_;
            bp.proc(s * 0.4f, lp_, b_, h_);
            amp *= t < 0.01f ? 1.f : decay(0.05f + dec * dec * 0.6f);
            o = b_ * amp * 1.2f;
            break;
        }
        }
        bp.sanitize(); hp.sanitize();
        t += isr;
        if (amp < 1e-5f && t > 0.1f) t = 1e9f;
        out[0] = o * acc * pv[5];
    }
};

static const float kDrumDiv[] = {0.25f, 0.5f, 1.f, 1.f / 6.f, 0.125f};

// four trigger tracks and an accent row, 16 steps, on the tape's tempo grid
struct MDrumSeq : Module {
    long long lastFired = -1, extStep = -1;
    int gateLeft[5] = {0, 0, 0, 0, 0};
    Edge clk, rst;
    Rng rng{nextSeed()};
    int curStep = 0;
    void reset() override { Module::reset(); lastFired = -1; for (int &g : gateLeft) g = 0; }
    int steps() const { return std::max(1, std::min(16, (int)mapValue(D->params[5], pv[5]))); }
    void fire(int step) {
        curStep = step;
        double stepSec = 0;
        (void)stepSec;
        int len = std::max((int)(0.002f * sr), (int)(gateLen * pv[12]));
        for (int k = 0; k < 4; k++) {
            int bits = (int)pv[k];
            if (((bits >> step) & 1) && rng.uni() < pv[8 + k] + 1e-6f) gateLeft[k] = len;
        }
        int acc = (int)pv[4];
        gateLeft[4] = ((acc >> step) & 1) ? len : 0;
    }
    float gateLen = 4800;
    void process(const Ctx &c) override {
        int n = steps();
        if (has(1) && rst.rise(in[1])) { extStep = -1; lastFired = -1; }
        if (has(0)) {
            if (clk.rise(in[0])) { extStep = (extStep + 1) % n; gateLen = 0.05f * sr; fire((int)extStep); }
        } else {
            double b = c.tr->playing ? c.tr->beat : c.tr->freeBeat;
            float div = kDrumDiv[std::max(0, std::min(4, this->c(6)))];
            double pos = b / div;
            long long idx = (long long)std::floor(pos);
            float frac = (float)(pos - idx);
            float swing = (idx & 1) ? pv[7] * 0.5f : 0.f;   // odd steps late
            gateLen = div * 60.f / std::max(20.f, c.tr->bpm) * sr;
            if (idx != lastFired && frac >= swing) { lastFired = idx; fire((int)(((idx % n) + n) % n)); }
        }
        for (int k = 0; k < 5; k++) { out[k] = gateLeft[k] > 0 ? 1.f : 0.f; if (gateLeft[k] > 0) gateLeft[k]--; }
        out[5] = (float)curStep / n;
    }
};

Module *makePlaits();   // plaits_module.cpp

// ================================================================== registry
template <class T> static std::function<Module *()> mk() { return []() -> Module * { return new T(); }; }

static std::vector<ModuleDef> build() {
    std::vector<ModuleDef> v;
    auto add = [&](const char *key, const char *name, const char *cat, int zone, std::vector<ParamDef> ps, std::vector<InDef> ins,
                   std::vector<std::string> outs, const char *help, std::function<Module *()> make) {
        ModuleDef d;
        d.key = key; d.name = name; d.cat = cat; d.zone = zone; d.params = std::move(ps); d.ins = std::move(ins);
        d.outs = std::move(outs); d.help = help; d.make = std::move(make);
        v.push_back(std::move(d));
    };
    const std::vector<std::string> off_on = {"Off", "On"};

    // ---- sources
    add("touch", "Touch", "Source", Z_VOICE_ONLY, {}, {},
        {"Pitch", "Gate", "Trig", "Vel", "X", "Y", "Press", "Slide", "Rand", "Spread"},
        "One copy per finger. Pitch is 1/oct (0 = C4). X, Y and Press come from the finger inside its grid square. "
        "Rand is a new random value per note, Spread is fixed per voice (-1..1).", mk<MTouch>());
    add("macros", "Macros", "Source", Z_GLOBAL_ONLY, {pLin("M1", 0.5f), pLin("M2", 0.5f), pLin("M3", 0.5f), pLin("M4", 0.5f)}, {},
        {"Tilt X", "Tilt Y", "M1", "M2", "M3", "M4"},
        "Four knobs to put on the Play page, plus tablet tilt (turn Tilt on in the Play page).", mk<MMacros>());
    add("vco", "VCO", "Source", Z_VOICE,
        {pSemi("Tune", 24), pBip("Fine", 0.5f, -100, 100, "ct"), pLin("PW", 0.5f, 0.02f, 0.98f), pLin("FM", 0.f)},
        {in("V/Oct"), in("FM"), in("PW", 2), in("Sync"), in("FM amt", 3)},
        {"Sine", "Tri", "Saw", "Square"},
        "Analogue-style oscillator. V/Oct follows the note when unpatched. FM is linear through-zero; Sync resets the phase.", mk<MVco>());
    add("core", "Terra Core", "Source", Z_VOICE,
        {pChoice("Type", {"FM", "Folder", "Wavetable", "String", "Formant", "Chaos", "Additive", "Particles"}),
         pSemi("Tune", 24), pBip("Fine", 0.5f, -100, 100, "ct"), pLin("Timbre", 0.3f), pLin("Colour", 0.5f), pLin("Shape", 0.3f), pLin("PM amt", 0.3f)},
        {in("V/Oct"), in("Timbre", 3), in("Colour", 4), in("Shape", 5), in("PM"), in("Strike")},
        {"Out"},
        "The eight TinyTerra cores. Timbre/Colour/Shape change meaning per type. PM is audio-rate phase modulation. "
        "String is plucked on each note, or by Strike.", mk<MCore>());
    add("sampler", "Sampler", "Source", Z_VOICE,
        {pSemi("Tune", 24), pBip("Fine", 0.5f, -100, 100, "ct"), pLin("Start", 0.f), pLin("End", 1.f),
         pChoice("Mode", {"One-shot", "Gated", "Loop"}), pChoice("Direction", {"Forward", "Reverse"})},
        {in("V/Oct"), in("Gate"), in("Start", 2)},
        {"L", "R", "EOC"},
        "Plays a WAV file or a tape loop. Tap the waveform to load. C4 plays at the original speed; V/Oct and Gate "
        "follow the note when unpatched. One-shot plays to the end, Gated stops on release, Loop repeats the Start-End region.",
        mk<MSampler>());
    add("plaits", "Macro Osc", "Source", Z_VOICE,
        {pChoice("Model", {"Virtual analog", "Waveshaper", "2-op FM", "Granular formant", "Harmonic", "Wavetable", "Chords", "Speech",
                           "Swarm", "Noise", "Particles", "String", "Modal", "Bass drum", "Snare drum", "Hi-hat",
                           "VA + filter", "Phase distortion", "6-op FM 1", "6-op FM 2", "6-op FM 3", "Wave terrain", "String machine", "Chiptune"}),
         pSemi("Tune", 24), pBip("Fine", 0.5f, -100, 100, "ct"), pLin("Harmonics", 0.5f), pLin("Timbre", 0.5f), pLin("Morph", 0.5f),
         pBip("FM amt", 0.5f), pLin("Decay", 0.5f), pLin("LPG colour", 0.5f), pChoice("Envelope", {"Plucked", "Drone"})},
        {in("V/Oct"), in("FM"), in("Harmonics", 3), in("Timbre", 4), in("Morph", 5), in("Trig"), in("Level")},
        {"Out", "Aux"},
        "Mutable Instruments Plaits: 24 synthesis models from analogue and FM to speech, physical models and drums. "
        "Harmonics, Timbre and Morph change meaning per model. Plucked: each note strikes Plaits' low pass gate (Decay, LPG colour); "
        "Drone: it plays continuously, so put an Env + VCA after it. Aux is each model's alternate output.",
        []() { return makePlaits(); });
    add("noise", "Noise", "Source", Z_VOICE, {pExp("Density", expN(40, 1, 3000), 1, 3000, "Hz")}, {},
        {"White", "Pink", "Brown", "Crackle"}, "Noise colours plus random clicks (Crackle) at Density per second.", mk<MNoise>());

    // ---- modulation
    add("env", "Env + VCA", "Mod", Z_VOICE,
        {pExp("Attack", expN(0.005f, 0.0005f, 10), 0.0005f, 10, "s"), pExp("Decay", expN(0.3f, 0.001f, 10), 0.001f, 10, "s"),
         pLin("Sustain", 0.7f), pExp("Release", expN(0.5f, 0.001f, 20), 0.001f, 20, "s"), pBip("Curve", 0.65f), pLin("Level", 1.f)},
        {in("Gate"), in("Retrig"), in("Audio"), in("Atk", 0), in("Dec", 1), in("Sus", 2), in("Rel", 3)},
        {"Env", "Inv", "VCA"},
        "ADSR with a built-in VCA: Audio in, VCA out. Gate follows the note when unpatched. Every stage has its own CV input.", mk<MEnv>());
    add("func", "Function", "Mod", Z_VOICE,
        {pExp("Rise", expN(0.01f, 1e-4f, 30), 1e-4f, 30, "s"), pExp("Fall", expN(0.5f, 1e-4f, 30), 1e-4f, 30, "s"), pLin("Sustain", 0.6f),
         pBip("Curve", 0.5f), pChoice("Loop", {"Off", "Gated", "Free"}), pLin("Key trk", 0.f)},
        {in("Gate"), in("V/Oct"), in("Rise", 0), in("Fall", 1), in("Sus", 2)},
        {"Out", "Bip", "Inv", "EOC"},
        "Envelope or looping LFO from 0.1 ms to 30 s, so it reaches audio rate. Key trk makes looping times follow the note.", mk<MFunc>());
    add("lfo", "LFO", "Mod", Z_GLOBAL,
        {pExp("Rate", expN(1, 0.02f, 200), 0.02f, 200, "Hz"),
         pChoice("Sync", {"Free", "4 bars", "2 bars", "1 bar", "1/2", "1/4", "1/8", "1/16", "1/8T", "1/16T"}),
         pLin("Phase", 0.f), pChoice("Retrig", {"Off", "Note"}), pLin("Level", 1.f)},
        {in("Rate", 0), in("Reset"), in("Level", 4)},
        {"Sine", "Tri", "Saw", "Square", "Rand", "Smooth"},
        "Bipolar LFO with its own Level (and Level CV), so no VCA is needed to set the amount. "
        "Sync locks it to the tempo. In the voice zone, Retrig: Note restarts it on every note.", mk<MLfo>());
    add("chaos", "Chaos", "Mod", Z_GLOBAL,
        {pChoice("Type", {"S&H", "Smooth", "Lorenz", "Logistic"}, 1), pExp("Rate", 0.3f, 0.01f, 5243, "Hz"), pLin("Character", 0.5f)},
        {in("Rate", 1), in("Char", 2)},
        {"Out", "Uni"}, "Random and chaotic modulation: stepped, smooth, Lorenz attractor, logistic map.", mk<MChaos>());
    add("hold", "Sample+Hold", "Mod", Z_VOICE,
        {pExp("Slew", 0.f, 0.0005f, 5, "s"), pChoice("Mode", {"Sample", "Track"})},
        {in("In"), in("Trig"), in("Slew", 0)},
        {"Held", "Slewed", "Noise"},
        "Samples In (or noise) on Trig. Unpatched in the voice zone it samples once per note. Slewed glides between values.", mk<MHold>());
    add("clock", "Clock", "Mod", Z_GLOBAL_ONLY, {pChoice("Run", {"Always", "Transport"}), pLin("Width", 0.5f)}, {},
        {"1/16", "1/8", "1/4", "Bar", "Reset", "Bar ramp"},
        "Gates at the tape tempo. Run: Always keeps going while the tape is stopped.", mk<MClock>());
    {
        std::vector<ParamDef> ps;
        const char *sn[8] = {"Step 1", "Step 2", "Step 3", "Step 4", "Step 5", "Step 6", "Step 7", "Step 8"};
        const char *gn[8] = {"Gate 1", "Gate 2", "Gate 3", "Gate 4", "Gate 5", "Gate 6", "Gate 7", "Gate 8"};
        for (int i = 0; i < 8; i++) ps.push_back(pSemi(sn[i], 24));
        for (int i = 0; i < 8; i++) ps.push_back(pChoice(gn[i], off_on, 1));
        ps.push_back(pInt("Steps", 1.f, 1, 8));
        ps.push_back(pLin("Length", 0.5f));
        ps.push_back(pChoice("Rate", {"1/16", "1/8", "1/4", "1/2", "1 bar"}));
        ps.push_back(pChoice("Direction", {"Forward", "Back", "Ping-pong", "Random"}));
        add("seq", "Sequencer", "Mod", Z_GLOBAL, ps, {in("Clock"), in("Reset"), in("Transpose")},
            {"Pitch", "Gate", "Trig", "Step"},
            "8-step pitch sequencer. Runs at Rate from the tape tempo unless Clock is patched. "
            "In the voice zone it restarts on each note and is transposed by the note: an arpeggiator per finger.", mk<MSeq>());
    }
    add("quant", "Quantizer", "Mod", Z_VOICE,
        {pChoice("Scale", {"Chromatic", "Major", "Minor", "Dorian", "Mixolydian", "Maj pent", "Min pent", "Blues", "Whole tone", "Fifths", "Octaves"}, 1),
         pChoice("Root", {"C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B"})},
        {in("In")}, {"Out", "Trig"}, "Snaps a 1/oct pitch to a scale. Trig fires when the note changes.", mk<MQuant>());
    add("math", "Math", "Mod", Z_VOICE,
        {pBip("A gain", 0.75f, -2, 2, "x"), pBip("B gain", 0.75f, -2, 2, "x"), pBip("Offset", 0.5f)},
        {in("A"), in("B")}, {"A+B", "A×B", "Min", "Max", "Abs", "Inv"},
        "A×gain + B×gain + offset, plus product, min, max, rectified and inverted.", mk<MMath>());

    // ---- processors
    add("vcf", "Filter", "Process", Z_VOICE,
        {pExp("Cutoff", 0.6f, 20, 20000, "Hz"), pLin("Res", 0.2f), pLin("Drive", 0.f), pLin("Key trk", 0.f)},
        {in("In"), in("Cutoff", 0), in("Res", 1), in("V/Oct")},
        {"LP", "BP", "HP", "Notch"}, "State-variable filter with all four outputs. Key trk follows V/Oct (the note when unpatched).", mk<MVcf>());
    add("lpg", "Low Pass Gate", "Process", Z_VOICE,
        {pLin("Response", 0.4f), pChoice("Mode", {"Both", "LP", "VCA"}), pLin("Res", 0.1f), pLin("Offset", 0.f)},
        {in("In"), in("CV")}, {"Out"},
        "Vactrol-style gate: opens on CV with a natural decay. Unpatched CV follows the note gate and velocity.", mk<MLpg>());
    add("vca", "VCA", "Process", Z_VOICE, {pGain("Level", 0.7071f, 2.f), pChoice("Response", {"Linear", "Exp"})},
        {in("In"), in("CV")}, {"Out"}, "Multiplies In by CV (or just Level when CV is unpatched).", mk<MVca>());
    add("mix", "Mixer", "Process", Z_VOICE,
        {pGain("Level 1", 0.7071f, 2.f), pGain("Level 2", 0.7071f, 2.f), pGain("Level 3", 0.7071f, 2.f), pGain("Level 4", 0.7071f, 2.f), pGain("Master", 0.7071f, 2.f)},
        {in("In 1"), in("In 2"), in("In 3"), in("In 4"), in("Lvl 1", 0), in("Lvl 2", 1), in("Lvl 3", 2), in("Lvl 4", 3)},
        {"Out", "Inv"}, "Four-channel mixer for audio or CV.", mk<MMix>());
    add("fold", "Wavefolder", "Process", Z_VOICE, {pLin("Fold", 0.3f), pBip("Symmetry", 0.5f), pLin("Mix", 1.f)},
        {in("In"), in("Fold", 0), in("Sym", 1)}, {"Out"}, "Sine wavefolder, Serge style.", mk<MFold>());
    add("ring", "Ring Mod", "Process", Z_VOICE, {pExp("Freq", 0.5f, 1, 5000, "Hz"), pLin("Mix", 1.f)},
        {in("In"), in("Mod"), in("Freq", 0)}, {"Out"}, "Multiplies In by Mod, or by its own sine at Freq when Mod is unpatched.", mk<MRing>());
    add("drive", "Drive + Crush", "Process", Z_VOICE,
        {pLin("Drive", 0.3f), pInt("Bits", 0.f, 16, 1, " bit"), pInt("Downsample", 0.f, 1, 32, "x"), pExp("Tone", 1.f, 500, 20000, "Hz")},
        {in("In"), in("Drive", 0)}, {"Out"}, "Saturation, bit reduction and sample-rate reduction.", mk<MDrive>());
    add("comb", "Comb", "Process", Z_VOICE, {pSemi("Tune", 24), pBip("Feedback", 0.8f), pLin("Damp", 0.3f), pLin("Mix", 0.5f)},
        {in("In"), in("V/Oct"), in("Fb", 1)}, {"Out"}, "Tuned comb filter / resonator. Follows the note when V/Oct is unpatched.", mk<MComb>());
    add("xfade", "Crossfade", "Process", Z_VOICE, {pLin("Fade", 0.5f)}, {in("A"), in("B"), in("Fade", 0)}, {"Out"},
        "Fades from A to B.", mk<MXFade>());
    add("pan", "Pan", "Process", Z_VOICE, {pBip("Pan", 0.5f), pLin("Spread", 0.5f)}, {in("In"), in("Pan", 0)}, {"L", "R"},
        "Mono to stereo. Spread pans each voice to its own spot.", mk<MPan>());

    // ---- drums
    add("drum", "Drum", "Drums", Z_GLOBAL,
        {pChoice("Type", {"Kick", "Snare", "Closed hat", "Open hat", "Clap", "Tom", "Rim", "Cowbell"}),
         pSemi("Tune", 24), pLin("Decay", 0.4f), pLin("Tone", 0.4f), pLin("Snap", 0.5f), pLin("Level", 0.8f)},
        {in("Trig"), in("Accent"), in("Tune", 1), in("Decay", 2)}, {"Out"},
        "Synthesized drum voice. Patch a Drum Seq output into Trig, and its Acc output into Accent. "
        "In the voice zone it plays on every note when Trig is unpatched.", mk<MDrum>());
    add("drumseq", "Drum Seq", "Drums", Z_GLOBAL_ONLY,
        {pPattern("A", 0x1111), pPattern("B", 0x1010), pPattern("C", 0x5555), pPattern("D", 0x0000), pPattern("Acc", 0x0101),
         pInt("Steps", 1.f, 1, 16), pChoice("Rate", {"1/16", "1/8", "1/4", "1/16T", "1/32"}), pLin("Swing", 0.f),
         pLin("Prob A", 1.f), pLin("Prob B", 1.f), pLin("Prob C", 1.f), pLin("Prob D", 1.f), pLin("Length", 0.3f)},
        {in("Clock"), in("Reset")},
        {"A", "B", "C", "D", "Acc", "Step"},
        "Four trigger tracks plus an accent row, up to 16 steps. Tap the steps to toggle them. Runs on the tape's "
        "tempo and grid, so it lines up with your loops; patch Clock to drive it from elsewhere. Prob sets how often each track's steps fire.",
        mk<MDrumSeq>());

    // ---- effects
    // Airwindows (MIT): every effect is its own module, every parameter has a CV input.
    // help = "<Airwindows category> · <description>" (the module browser groups them by that category)
    for (int f = 1; f <= awfx::count(); f++) {
        std::vector<ParamDef> ps;
        std::vector<InDef> ins = {in("L"), in("R")};
        for (int k = 0; k < awfx::numParams(f); k++) {
            ParamDef d = pLin(awfx::paramName(f, k).c_str(), awfx::paramDefault(f, k, true), 0, 1, "");
            d.awFx = f; d.awP = k;
            ps.push_back(d);
            ins.push_back(in(d.name.c_str(), k));
        }
        std::string help = std::string(awfx::category(f)) + " · " + awfx::description(f) +
                           (awfx::heavy(f) ? " Heavy on CPU: best kept global." : "");
        std::string key = std::string("aw.") + awfx::name(f);
        add(key.c_str(), awfx::name(f), "Airwindows", Z_GLOBAL, ps, ins, {"L", "R"}, help.c_str(), [f]() -> Module * { return new MAir(f); });
    }

    // ---- I/O
    add("audioin", "Audio In", "I/O", Z_GLOBAL_ONLY, {pGain("Gain", 0.5f, 4.f)}, {}, {"L", "R"},
        "The tablet's input (or a USB interface). Turn the input on in the Tape page.", mk<MAudioIn>());
    add("tapeout", "Tape Out", "I/O", Z_GLOBAL_ONLY,
        {pChoice("Slot", {"1", "2", "3", "4", "5", "6", "7", "8"}), pGain("Level", 0.7071f, 2.f)}, {},
        {"L", "R", "Phase", "Playing"}, "Plays a tape loop into the patch. Phase is the loop position (0..1).", mk<MTapeOut>());
    add("output", "Output", "I/O", Z_GLOBAL_ONLY, {pGain("Level", 0.5f, 2.f)}, {in("L"), in("R")}, {},
        "Main output. Voice-zone cables into it are summed over all voices.", mk<MOutput>());

    // finalize: attenuverters, mapping caches
    for (auto &d : v) {
        d.nUser = (int)d.params.size();
        for (int i = 0; i < MAX_PARAM; i++) { d.modIn[i] = -1; d.modAtt[i] = -1; }
        for (int k = 0; k < (int)d.ins.size(); k++) {
            int m = d.ins[k].mod;
            if (m < 0) continue;
            ParamDef a = pBip((d.params[m].name + " CV").c_str(), 0.75f);
            d.modIn[m] = k;
            d.modAtt[m] = (int)d.params.size();
            d.params.push_back(a);
        }
        for (auto &p : d.params)
            if (p.type == M_EXP) { p.l2lo = std::log2(p.lo); p.l2r = std::log2(p.hi / p.lo); }
        if (d.key == "output") d.unique = true;
    }
    return v;
}

const std::vector<ModuleDef> &moduleDefs() {
    static std::vector<ModuleDef> defs = build();
    return defs;
}

int moduleIndex(const std::string &key) {
    const auto &d = moduleDefs();
    for (int i = 0; i < (int)d.size(); i++) if (d[i].key == key) return i;
    return -1;
}
