// TinyWorkshop - modulation sources: function generators (envelope / looping LFO up to audio rate) and chaos
#pragma once
#include "dsp.h"

struct FuncGen {
    enum { IDLE = 0, RISE, FALL, SUS, REL };
    int st = IDLE;
    float out = 0, start = 0, target = 0, p = 0;
    // cached time -> per-sample increment
    float cRise = -1, cFall = -1, cTrk = -1e9f, dRise = 0, dFall = 0;

    void trigger() { st = RISE; start = out; p = 0; }
    void release(int loop) {
        if (loop == 2) return;   // free running ignores the gate
        if (st != IDLE) { st = REL; start = out; p = 0; }
    }
    void reset() { st = IDLE; out = start = target = p = 0; }

    // riseN/fallN/sus/curveN/trackN are normalized 0..1; trackOct = (note - C4) in octaves
    inline float tick(float riseN, float fallN, float sus, float curveN, int loop, float trackN, float trackOct, float sr, bool gate) {
        float trk = trackN * trackOct;
        if (riseN != cRise || trk != cTrk) {
            cRise = riseN;
            dRise = std::min(1.f, 1.f / (1e-4f * fexp2(riseN * 18.2f - trk) * sr));
        }
        if (fallN != cFall || trk != cTrk) {
            cFall = fallN;
            dFall = std::min(1.f, 1.f / (1e-4f * fexp2(fallN * 18.2f - trk) * sr));
        }
        cTrk = trk;
        float c = (curveN - 0.5f) * 2.f;
        float a = c >= 0.f ? c * 12.f : c * 0.92f;
        bool looping = loop == 2 || (loop == 1 && gate);
        switch (st) {
        case RISE:
            p += dRise;
            if (p >= 1.f) {
                out = 1.f; st = FALL; start = 1.f; p = 0.f;
                target = (loop != 0) ? 0.f : sus;
            } else out = start + (1.f - start) * bend(p, a);
            break;
        case FALL:
            if (loop == 0) target = sus;
            p += dFall;
            if (p >= 1.f) {
                out = target;
                if (looping) { st = RISE; start = out; p = 0.f; }
                else if (loop == 0 && gate) st = SUS;
                else { st = IDLE; out = 0.f; }
            } else out = start + (target - start) * bend(p, a);
            break;
        case SUS:
            out += (sus - out) * 0.01f;
            break;
        case REL:
            p += dFall;
            if (p >= 1.f) { out = 0.f; st = IDLE; }
            else out = start * (1.f - bend(p, a));
            break;
        default:
            out = 0.f;
            break;
        }
        return out;
    }
};

struct Chaos {
    float ph = 0, v = 0, prev = 0, nxt = 0, out = 0;
    float lx = 0.1f, ly = 0.f, lz = 0.f, lg = 0.37f;
    float cRate = -1, dt = 0;
    Rng rng;

    void reset(uint32_t seed) {
        rng = Rng(seed);
        ph = 0; v = prev = nxt = out = 0;
        lx = 0.1f + rng.next() * 0.05f; ly = 0; lz = 0; lg = 0.2f + rng.uni() * 0.6f;
    }

    inline float tick(int type, float rateN, float charN, float sr) {
        if (rateN != cRate) { cRate = rateN; dt = 0.01f * fexp2(rateN * 19.f) / sr; }
        switch (type) {
        case 0: { // sample & hold, Character = slew
            ph += dt;
            if (ph >= 1.f) { ph -= std::floor(ph); v = rng.next(); }
            out += (v - out) * fexp2(-charN * 14.f);
            break;
        }
        case 1: { // smooth random, Character = how far each step can wander
            ph += dt;
            if (ph >= 1.f) {
                ph -= std::floor(ph);
                prev = nxt;
                nxt = clampf(nxt + rng.next() * (0.1f + 1.9f * charN), -1.f, 1.f);
            }
            float t = ph;
            out = prev + (nxt - prev) * t * t * (3.f - 2.f * t);
            break;
        }
        case 2: { // Lorenz attractor, Character = rho
            float rho = 20.f + charN * 30.f;
            float h = dt * 1.5f;
            int n = std::min(16, std::max(1, (int)std::ceil(h / 0.01f)));
            h /= n;
            for (int i = 0; i < n; i++) {
                float dx = 10.f * (ly - lx), dy = lx * (rho - lz) - ly, dz = lx * ly - 2.6667f * lz;
                lx += dx * h; ly += dy * h; lz += dz * h;
            }
            if (!std::isfinite(lx) || std::fabs(lx) > 200.f) { lx = 0.1f; ly = 0.f; lz = 0.f; }
            out = clampf(lx * 0.05f, -1.f, 1.f);
            break;
        }
        default: { // logistic map, Character = r (orderly -> chaotic)
            ph += dt;
            if (ph >= 1.f) {
                ph -= std::floor(ph);
                float r = 3.5f + 0.5f * charN;
                lg = r * lg * (1.f - lg);
                if (lg <= 0.001f || lg >= 0.999f) lg = 0.2f + rng.uni() * 0.6f;
            }
            out = lg * 2.f - 1.f;
            break;
        }
        }
        return out;
    }
};
