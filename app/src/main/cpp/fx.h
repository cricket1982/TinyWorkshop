// TinyWorkshop - master effects: ring mod -> tape delay -> reverb
#pragma once
#include "dsp.h"
#include <vector>

struct RingMod {
    float ph = 0;
    inline void tick(float &l, float &r, float hz, float mix, float sr) {
        if (mix <= 0.f) return;
        float c = fsin2pi(ph);
        ph = wrap1(ph + hz / sr);
        l = lerpf(l, l * c, mix);
        r = lerpf(r, r * c, mix);
    }
};

struct TapeDelay {
    std::vector<float> bl, br;
    int size = 1, w = 0;
    float sr = 48000, tSm = 0.3f, lfo1 = 0, lfo2 = 0, lpL = 0, lpR = 0, drift = 0, driftT = 0;
    Rng rng{777};
    void init(float s) {
        sr = s;
        size = (int)(sr * 2.6f) + 4;
        bl.assign(size, 0.f); br.assign(size, 0.f);
        w = 0;
    }
    inline float read(const std::vector<float> &b, float d) const {
        float rp = (float)w - d;
        while (rp < 0.f) rp += size;
        int i = (int)rp;
        float fr = rp - i;
        int j = i + 1 >= size ? 0 : i + 1;
        return b[i] + (b[j] - b[i]) * fr;
    }
    inline void tick(float &l, float &r, float timeS, float fb, float wow, float toneHz, float mix) {
        tSm += (timeS - tSm) * 0.00012f;   // slow slew: changing time bends pitch like tape
        lfo1 = wrap1(lfo1 + 0.55f / sr);
        lfo2 = wrap1(lfo2 + 6.3f / sr);
        if (rng.uni() < 2.f / sr) driftT = rng.next();
        drift += (driftT - drift) * 0.0002f;
        float m = 1.f + wow * (0.006f * fsin2pi(lfo1) + 0.0015f * fsin2pi(lfo2) + 0.003f * drift);
        float dL = clampf(tSm * sr * m, 4.f, (float)size - 4.f);
        float dR = clampf(tSm * sr * m * 1.03f, 4.f, (float)size - 4.f);
        float yl = read(bl, dL), yr = read(br, dR);
        float a = 1.f - std::exp(-kTwoPi * toneHz / sr);
        lpL += (yl - lpL) * a;
        lpR += (yr - lpR) * a;
        // cross feedback (gentle ping-pong) with tape saturation in the loop
        bl[w] = softclip(l + lpR * fb * 0.6f + lpL * fb * 0.4f);
        br[w] = softclip(r + lpL * fb * 0.6f + lpR * fb * 0.4f);
        w = w + 1 >= size ? 0 : w + 1;
        if (mix > 0.f) { l = lerpf(l, yl, mix); r = lerpf(r, yr, mix); }
    }
};

struct Reverb {   // 8-line feedback delay network with Hadamard mixing
    static constexpr int L = 8;
    std::vector<float> buf[L];
    int len[L] = {0}, maxLen = 1, w[L] = {0};
    float damp[L] = {0}, sr = 48000, cSize = -1, cDamp = -1, g[L] = {0}, dc = 0, aDamp = 0.5f;
    void init(float s) {
        sr = s;
        maxLen = (int)(2903 * 2.1f * sr / 48000.f) + 8;
        for (int i = 0; i < L; i++) { buf[i].assign(maxLen, 0.f); w[i] = 0; damp[i] = 0; }
        cSize = -1;
    }
    inline void tick(float &l, float &r, float size, float dmp, float mix) {
        static const int base[L] = {1031, 1327, 1523, 1871, 2053, 2311, 2617, 2903};
        if (size != cSize || dmp != cDamp) {
            cSize = size; cDamp = dmp;
            float rt = 0.4f + size * size * 14.f;
            for (int i = 0; i < L; i++) {
                len[i] = std::min(maxLen - 2, std::max(8, (int)(base[i] * (0.35f + size * 1.7f) * sr / 48000.f)));
                g[i] = std::pow(10.f, -3.f * len[i] / (sr * rt));
            }
            aDamp = 1.f - clampf(dmp, 0.f, 0.98f);
        }
        if (mix <= 0.f) return;
        float o[L];
        for (int i = 0; i < L; i++) {
            int rp = w[i] - len[i];
            if (rp < 0) rp += maxLen;
            float y = buf[i][rp];
            damp[i] += (y - damp[i]) * aDamp;
            o[i] = damp[i] * g[i];
        }
        // fast Walsh-Hadamard (normalized)
        for (int h = 1; h < L; h <<= 1)
            for (int i = 0; i < L; i += h << 1)
                for (int j = i; j < i + h; j++) { float a = o[j], b = o[j + h]; o[j] = a + b; o[j + h] = a - b; }
        const float n = 0.35355339f;
        float outL = 0, outR = 0;
        for (int i = 0; i < L; i++) {
            float in = (i & 1) ? r : l;
            buf[i][w[i]] = o[i] * n + in * 0.5f;
            w[i] = w[i] + 1 >= maxLen ? 0 : w[i] + 1;
            if (i & 1) outR += o[i]; else outL += o[i];
        }
        l = lerpf(l, outL * 0.5f, mix);
        r = lerpf(r, outR * 0.5f, mix);
    }
};
