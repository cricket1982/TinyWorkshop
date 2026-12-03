// TinyWorkshop - small DSP helpers
#pragma once
#include <cmath>
#include <cstdint>
#include <cstring>
#include <algorithm>

constexpr float kPi = 3.14159265358979f;
constexpr float kTwoPi = 6.28318530717959f;

struct Rng {
    uint32_t s = 22222;
    explicit Rng(uint32_t seed = 22222) : s(seed ? seed : 1) {}
    inline float next() { s = s * 1664525u + 1013904223u; return (int32_t)s * (1.0f / 2147483648.0f); } // -1..1
    inline float uni() { return (next() + 1.f) * 0.5f; }                                                 // 0..1
};

inline float clampf(float x, float a, float b) { return x < a ? a : (x > b ? b : x); }
inline float clamp01(float x) { return x < 0.f ? 0.f : (x > 1.f ? 1.f : x); }
inline float lerpf(float a, float b, float t) { return a + (b - a) * t; }

// cheap tanh-ish soft clipper
inline float softclip(float x) {
    if (x > 3.f) return 1.f;
    if (x < -3.f) return -1.f;
    float x2 = x * x;
    return x * (27.f + x2) / (27.f + 9.f * x2);
}

// fast 2^x (rel. error ~1e-4), fine for pitch and times
inline float fexp2(float x) {
    x = clampf(x, -126.f, 126.f);
    float xi = std::floor(x);
    float f = x - xi;
    float p = 1.f + f * (0.69606564f + f * (0.22449433f + f * 0.07944023f));
    int32_t e = ((int32_t)xi + 127) << 23;
    float s; std::memcpy(&s, &e, 4);
    return s * p;
}
inline float mtof(float m) { return 440.f * fexp2((m - 69.f) * (1.f / 12.f)); }

// Pade tan, good enough up to ~1.4 rad (fc = 0.45 * sr)
inline float tanPade(float x) { float x2 = x * x; return x * (15.f - x2) / (15.f - 6.f * x2); }

// rational curve: a > 0 bends fast-start (log-like), -1 < a < 0 slow-start (exp-like)
inline float bend(float p, float a) { return p * (1.f + a) / (1.f + a * p); }

// Cytomic / Simper state variable filter
struct SVF {
    float ic1 = 0, ic2 = 0, k = 1, a1 = 0, a2 = 0, a3 = 0;
    void setG(float g, float q) {
        k = 1.f / std::max(q, 0.05f);
        a1 = 1.f / (1.f + g * (g + k));
        a2 = g * a1;
        a3 = g * a2;
    }
    void set(float fc, float q, float sr) { setG(std::tan(kPi * clampf(fc, 10.f, sr * 0.45f) / sr), q); }
    void setFast(float fc, float q, float sr) { setG(tanPade(kPi * clampf(fc, 10.f, sr * 0.45f) / sr), q); }
    inline void proc(float v0, float &lp, float &bp, float &hp) {
        float v3 = v0 - ic2;
        float v1 = a1 * ic1 + a2 * v3;
        float v2 = ic2 + a2 * ic1 + a3 * v3;
        ic1 = 2.f * v1 - ic1;
        ic2 = 2.f * v2 - ic2;
        lp = v2; bp = v1; hp = v0 - k * v1 - v2;
    }
    void reset() { ic1 = ic2 = 0; }
    void sanitize() { if (!std::isfinite(ic1) || !std::isfinite(ic2) || std::fabs(ic1) > 1e4f || std::fabs(ic2) > 1e4f) reset(); }
};

// polyBLEP residual for band-limited saw / pulse
inline float polyblep(float t, float dt) {
    if (t < dt) { t /= dt; return t + t - t * t - 1.f; }
    if (t > 1.f - dt) { t = (t - 1.f) / dt; return t * t + t + t + 1.f; }
    return 0.f;
}

// fast sin(2*pi*t) for any t (parabolic approximation + one refinement, max error ~0.001)
inline float fsin2pi(float t) {
    t -= std::floor(t);
    float x = 2.f * t - 1.f;
    float y = 4.f * x * (1.f - std::fabs(x));
    y = 0.225f * (y * std::fabs(y) - y) + y;
    return -y;
}

inline float wrap1(float p) { return p - std::floor(p); }

// one-pole smoothing coefficient for a time constant in seconds
inline float smoothCoef(float t, float sr) { return t <= 0.f ? 1.f : 1.f - std::exp(-1.f / (t * sr)); }
