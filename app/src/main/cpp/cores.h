// TinyWorkshop - voice cores. Every core takes a frequency, three macros (Timbre, Colour, Shape)
// and a phase-modulation input (in cycles) so another core can drive it at audio rate.
#pragma once
#include "dsp.h"
#include <atomic>
#include <vector>

enum CoreType { CT_FM = 0, CT_FOLD, CT_WAVE, CT_STRING, CT_FORMANT, CT_CHAOS, CT_ADD, CT_PART, CT_COUNT };

// ------------------------------------------------------------------ band-limited wavetables
struct WaveBank {
    static constexpr int N = 2048, MIPS = 10, FRAMES = 8, MAXH = 512;
    std::vector<float> data;
    std::atomic<bool> ready{false};
    const float *tab(int f, int m) const { return &data[((size_t)f * MIPS + m) * (N + 1)]; }

    void build() {
        if (ready.load()) return;
        std::vector<float> d((size_t)FRAMES * MIPS * (N + 1), 0.f);
        std::vector<float> sinTab(N);
        for (int i = 0; i < N; i++) sinTab[i] = std::sin(kTwoPi * i / N);
        std::vector<float> amp(MAXH + 1), acc(N);
        for (int fr = 0; fr < FRAMES; fr++) {
            std::fill(amp.begin(), amp.end(), 0.f);
            for (int k = 1; k <= MAXH; k++) {
                float a = 0.f;
                switch (fr) {
                case 0: a = k == 1 ? 1.f : 0.f; break;                                            // sine
                case 1: a = (k & 1) ? ((((k - 1) / 2) & 1) ? -1.f : 1.f) / (float)(k * k) : 0.f; break; // triangle
                case 2: a = 1.f / k; break;                                                         // saw
                case 3: a = (k & 1) ? 1.f / k : 0.f; break;                                         // square
                case 4: a = std::sin(kPi * k * 0.2f) / k; break;                                    // 20% pulse
                case 5: a = std::exp(-(k - 6.f) * (k - 6.f) / 8.f) + 0.35f * std::exp(-(k - 15.f) * (k - 15.f) / 18.f); break; // formant
                case 6: a = (k == 1 || k == 2 || k == 3 || k == 4 || k == 6 || k == 8 || k == 10 || k == 12 || k == 16) ? 1.f / std::sqrt((float)k) : 0.f; break; // organ
                case 7: {                                                                           // sparse / bell (primes)
                    bool prime = k > 1;
                    for (int q = 2; q * q <= k; q++) if (k % q == 0) { prime = false; break; }
                    if (k == 1 || prime) a = ((k / 2) & 1 ? -1.f : 1.f) / std::pow((float)k, 0.7f);
                    break;
                }
                }
                amp[k] = a;
            }
            float norm = 1.f;
            for (int m = 0; m < MIPS; m++) {
                int H = MAXH >> m;
                std::fill(acc.begin(), acc.end(), 0.f);
                for (int k = 1; k <= H; k++) {
                    float a = amp[k];
                    if (a == 0.f) continue;
                    for (int i = 0; i < N; i++) acc[i] += a * sinTab[(k * i) & (N - 1)];
                }
                if (m == 0) {
                    float pk = 1e-6f;
                    for (float v : acc) pk = std::max(pk, std::fabs(v));
                    norm = 0.95f / pk;
                }
                float *t = &d[((size_t)fr * MIPS + m) * (N + 1)];
                for (int i = 0; i < N; i++) t[i] = acc[i] * norm;
                t[N] = t[0];
            }
        }
        data.swap(d);
        ready.store(true);
    }
};
inline WaveBank &waves() { static WaveBank w; return w; }

// ------------------------------------------------------------------ the core
struct Core {
    static constexpr int KS = 4096;
    int type = -1;
    float p1 = 0, p2 = 0, p3 = 0, y1 = 0, y2 = 0, o3 = 0;
    // string
    float ks[KS];
    int w = 0;
    float lp = 0, exLeft = 0, exAmp = 0, exLp = 0, pendingStrike = 0;
    // formant / particles
    SVF bp[3];
    float fcache[3] = {-1, -1, -1};
    float pcF = -1, pcQ = -1;
    // additive
    float pp[12] = {0};
    float aT = -1, aC = -1, amps[12] = {0}, ampNorm = 1;
    // wavetable mip cache
    float mipF = -1; int mip = 0;
    Rng rng;

    void reset(int t, uint32_t seed) {
        type = t;
        rng = Rng(seed);
        p1 = rng.uni(); p2 = rng.uni(); p3 = rng.uni();
        y1 = y2 = o3 = lp = exLeft = exAmp = exLp = 0;
        std::memset(ks, 0, sizeof(ks));
        w = 0;
        for (auto &b : bp) b.reset();
        fcache[0] = fcache[1] = fcache[2] = -1;
        pcF = pcQ = -1;
        for (float &p : pp) p = rng.uni();
        aT = aC = -1; mipF = -1;
    }
    void strike(float vel) { pendingStrike = std::max(vel, 0.05f); }

    static float fmRatio(float c) {
        static const float r[16] = {0.25f, 0.5f, 1, 1.5f, 2, 2.5f, 3, 3.5f, 4, 5, 6, 7, 8, 9, 11, 13};
        float pos = clamp01(c) * 15.f;
        int i = std::min((int)pos, 14);
        return lerpf(r[i], r[i + 1], pos - i);
    }

    inline float tick(float f, float sr, float tim, float col, float shp, float pm) {
        float dt = f / sr;
        float out = 0.f;
        switch (type) {
        case CT_FM: {
            // 3 operators in series: op3 (feedback) -> op2 (ratio) -> op1 (carrier)
            float r = fmRatio(col);
            float lim = clampf(6000.f / (f * std::max(r, 1.f) + 1.f), 0.f, 1.f);
            float idx = tim * tim * 2.f * lim;
            float i3 = shp * 0.8f * lim, fb3 = std::max(0.f, shp - 0.5f) * 0.6f;
            o3 = fsin2pi(p3 + fb3 * o3);
            float o2 = fsin2pi(p2 + i3 * o3);
            out = fsin2pi(p1 + idx * o2 + pm);
            p1 = wrap1(p1 + dt); p2 = wrap1(p2 + dt * r); p3 = wrap1(p3 + dt);
            break;
        }
        case CT_FOLD: {
            // Serge-style: sine cross-modulated by a sub octave, then a sine wavefolder
            float o2 = fsin2pi(p2);
            float x = fsin2pi(p1 + pm + shp * 0.6f * o2);
            float lim = clampf(5000.f / (f + 1.f), 0.15f, 1.f);
            float g = 1.f + tim * tim * 14.f * lim;
            float off = (col - 0.5f) * 2.f;
            out = fsin2pi((x * g + off) * 0.25f);
            p1 = wrap1(p1 + dt); p2 = wrap1(p2 + dt * 0.5f);
            break;
        }
        case CT_WAVE: {
            WaveBank &wb = waves();
            if (!wb.ready.load(std::memory_order_acquire)) break;
            float wv = (col - 0.5f) * 2.f;
            float a = wv >= 0.f ? wv * 6.f : wv * 0.85f;   // phase bend
            float ratio = 1.f + shp * 7.f;                  // window sync
            float effF = f * ratio * (1.f + std::max(a, 0.f) * 0.4f);
            if (effF != mipF) {
                mipF = effF;
                float l = std::log2(std::max(1.f, (float)WaveBank::MAXH * effF / (0.45f * sr)));
                mip = std::min(WaveBank::MIPS - 1, (int)std::ceil(l));
            }
            float ph = wrap1(p1 + pm);
            float ps = wrap1(ph * ratio);
            float pb = bend(ps, a);
            float pos = clamp01(tim) * 7.f;
            int i0 = std::min((int)pos, 6);
            float fr = pos - i0;
            float x = pb * WaveBank::N;
            int i = std::min((int)x, WaveBank::N - 1);
            float xf = x - i;
            const float *t0 = wb.tab(i0, mip), *t1 = wb.tab(i0 + 1, mip);
            float r0 = t0[i] + (t0[i + 1] - t0[i]) * xf;
            float r1 = t1[i] + (t1[i + 1] - t1[i]) * xf;
            out = lerpf(r0, r1, fr);
            p1 = wrap1(p1 + dt);
            break;
        }
        case CT_STRING: {
            // Karplus-Strong: Timbre = brightness, Colour = strike hardness (upper half adds bowing), Shape = decay
            float bright = 0.05f + 0.95f * tim;
            float N = clampf(sr / f - (1.f - bright) / bright, 2.f, (float)KS - 8.f);
            if (pendingStrike > 0.f) { exLeft = N; exAmp = pendingStrike; pendingStrike = 0.f; }
            float hard = std::min(col * 2.f, 1.f);
            exLp += (rng.next() - exLp) * (0.04f + 0.96f * hard * hard);
            float ex = 0.f;
            if (exLeft > 0.f) { ex = exLp * exAmp * 2.f; exLeft -= 1.f; }
            float bow = std::max(0.f, col - 0.5f) * 2.f;
            ex += exLp * bow * bow * 0.12f + pm * 0.3f;
            float rp = (float)w - N;
            if (rp < 0.f) rp += KS;
            int i = (int)rp;
            float fr = rp - i;
            float d = ks[i & (KS - 1)] + (ks[(i + 1) & (KS - 1)] - ks[i & (KS - 1)]) * fr;
            lp += (d - lp) * bright;
            float fb = 1.f - 0.03f * fexp2(-shp * 9.f);   // ~0.5 s .. very long
            float y = clampf(lp * fb + ex, -2.f, 2.f);
            ks[w] = y;
            w = (w + 1) & (KS - 1);
            out = d * 2.6f;
            break;
        }
        case CT_FORMANT: {
            static const float V[5][3] = {{730, 1090, 2440}, {530, 1840, 2480}, {270, 2290, 3010}, {570, 840, 2410}, {300, 870, 2240}};
            static const float Q[3] = {8.f, 11.f, 14.f}, G[3] = {1.f, 0.6f, 0.35f};
            float t = wrap1(p1 + pm);
            float saw = 2.f * t - 1.f - polyblep(t, dt);
            float src = saw * (1.f - shp) + rng.next() * shp * 1.5f;
            float pos = clamp01(tim) * 4.f;
            int i0 = std::min((int)pos, 3);
            float fr = pos - i0;
            float shift = fexp2((col - 0.5f) * 2.f);
            for (int j = 0; j < 3; j++) {
                float fq = lerpf(V[i0][j], V[i0 + 1][j], fr) * shift;
                if (fq != fcache[j]) { fcache[j] = fq; bp[j].setFast(fq, Q[j], sr); }
                float l, b, h;
                bp[j].proc(src, l, b, h);
                out += b * bp[j].k * G[j];
            }
            out *= 2.2f;
            p1 = wrap1(p1 + dt);
            break;
        }
        case CT_CHAOS: {
            // two sines frequency-modulating each other; tonal at Timbre 0, chaotic towards 1
            float k = tim * tim * 1.2f;
            float r = 0.5f + col * 2.5f;
            float a = fsin2pi(p1 + pm + k * y2 + shp * 0.7f * y1);
            float b = fsin2pi(p2 + k * a);
            y1 = a; y2 = b;
            out = a * 0.7f + b * 0.3f * tim;
            p1 = wrap1(p1 + dt); p2 = wrap1(p2 + dt * r);
            break;
        }
        case CT_ADD: {
            if (tim != aT || col != aC) {
                aT = tim; aC = col;
                float tilt = 3.f * (1.f - tim) + 0.25f;
                float oddW = col < 0.5f ? 1.f : 2.f - 2.f * col;
                float evenW = col < 0.5f ? 2.f * col : 1.f;
                float sum = 0.f;
                for (int k = 1; k <= 12; k++) {
                    float a = fexp2(-tilt * std::log2((float)k));
                    if (k > 1) a *= (k & 1) ? oddW : evenW;
                    amps[k - 1] = a;
                    sum += a;
                }
                ampNorm = 1.f / std::max(sum, 0.2f) * 1.6f;
            }
            float st = (shp - 0.5f) * 2.f;
            for (int k = 1; k <= 12; k++) {
                float km = k + st * 0.35f * (k - 1) * std::sqrt((float)(k - 1));
                float fk = dt * std::max(km, 0.1f);
                if (fk > 0.45f) continue;
                out += amps[k - 1] * fsin2pi(pp[k - 1] + pm * k);
                pp[k - 1] = wrap1(pp[k - 1] + fk);
            }
            out *= ampNorm;
            break;
        }
        case CT_PART: {
            // dust + noise through a resonant band-pass at the note: Timbre = density, Colour = resonance, Shape = noise
            float rate = 4.f * fexp2(tim * 12.f);
            float dust = rng.uni() < rate / sr ? rng.next() * 4.f : 0.f;
            float src = dust * (1.f - shp) + rng.next() * shp * 0.5f + pm * 0.2f;
            float q = 1.f + col * col * 300.f;
            if (f != pcF || q != pcQ) { pcF = f; pcQ = q; bp[0].setFast(f, q, sr); }
            float l, b, h;
            bp[0].proc(src, l, b, h);
            out = b * 7.f * fexp2(0.3f * std::log2(bp[0].k));
            break;
        }
        }
        return out;
    }
};
